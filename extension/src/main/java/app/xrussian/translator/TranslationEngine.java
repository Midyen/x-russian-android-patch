package app.xrussian.translator;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Bounded, deduplicated background translation of already-loaded originals. */
public final class TranslationEngine {
    public static final String GOOGLE_ENDPOINT = "https://translate.googleapis.com/translate_a/single";
    // Google's web translator challenges Android's default Dalvik agent even for valid GTX requests.
    static final String GOOGLE_USER_AGENT = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 "
        + "(KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36";
    private static final int MAX_PENDING = 2500;
    private static volatile TranslationEngine instance;
    public enum Provider {
        GOOGLE("google"), CHATGPT("chatgpt"), CHATGPT_SPEED("chatgpt-speed");
        public final String wireName;
        Provider(String wireName) { this.wireName = wireName; }
        public boolean isChatGpt() { return this != GOOGLE; }
        public static Provider fromWire(String value) { for (Provider item : values()) if (item.wireName.equals(value)) return item; return null; }
    }
    public interface CloudProvider {
        Result translate(String text, String languageHint, Cancellation cancellation) throws Exception;
    }
    public interface Listener { void onChanged(State state); }
    public static final class Cancellation {
        private boolean cancelled;
        private DispatchGate dispatchGate;
        private final List<Runnable> actions = new ArrayList<>();
        // Only the current job's worker reads or advances this checkpoint.
        private GoogleProgress googleProgress;
        public synchronized void check() throws TranslationException {
            if (cancelled || Thread.currentThread().isInterrupted()) throw failure("Перевод отменён.", "CANCELLED");
        }
        public void onCancel(Runnable action) {
            boolean run;
            synchronized (this) { run = cancelled; if (!run) actions.add(action); }
            if (run) action.run();
        }
        private synchronized void removeCancelAction(Runnable action) { actions.remove(action); }
        public void cancel() {
            List<Runnable> snapshot;
            synchronized (this) { if (cancelled) return; cancelled = true; snapshot = new ArrayList<>(actions); actions.clear(); }
            requestStarted();
            for (Runnable action : snapshot) try { action.run(); } catch (RuntimeException ignored) { }
        }
        /** First translation request only; OAuth preparation does not consume a wire slot. */
        public void beforeRequest() throws TranslationException {
            DispatchGate gate = dispatchGate;
            if (gate != null) gate.await(this);
            check();
        }
        /** Release after sending the first HTTP request, or after its setup failed. */
        public void requestStarted() { DispatchGate gate = dispatchGate; if (gate != null) gate.release(this); }
    }
    private static final class DispatchGate {
        final LinkedHashSet<Cancellation> pending = new LinkedHashSet<>();
        synchronized void add(Cancellation cancellation) { cancellation.dispatchGate = this; pending.add(cancellation); }
        synchronized void await(Cancellation cancellation) throws TranslationException {
            while (pending.contains(cancellation) && pending.iterator().next() != cancellation) {
                cancellation.check();
                try { wait(100); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); throw failure("Перевод отменён.", "CANCELLED");
                }
            }
        }
        synchronized void release(Cancellation cancellation) { if (pending.remove(cancellation)) notifyAll(); }
    }
    public static final class Result {
        public final String text, sourceLanguage, provider;
        public final boolean skipped, fromCache;
        public final Evidence evidence;
        public final long revision;
        public Result(String text, String sourceLanguage, boolean skipped, String provider, boolean fromCache, Evidence evidence) {
            this(text, sourceLanguage, skipped, provider, fromCache, evidence, -1);
        }
        private Result(String text, String sourceLanguage, boolean skipped, String provider, boolean fromCache, Evidence evidence, long revision) {
            this.text = text; this.sourceLanguage = sourceLanguage; this.skipped = skipped;
            this.provider = provider; this.fromCache = fromCache; this.evidence = evidence; this.revision = revision;
        }
        public Result asCache() { return new Result(text, sourceLanguage, skipped, provider, true, evidence, revision); }
        Result atRevision(long value) { return new Result(text, sourceLanguage, skipped, provider, fromCache, evidence, value); }
    }
    public static final class Evidence {
        public final String provider, endpoint, method, requestedModel, responseModel, requestedEffort, responseEffort, responseId;
        public final String requestedServiceTier, responseServiceTier;
        public final int httpStatus, chunks;
        public final long completedAt, durationMs;
        public final boolean verified;
        public Evidence(String provider, String endpoint, String method, int httpStatus, String requestedModel,
                        String responseModel, String requestedEffort, String responseEffort, String responseId,
                        long completedAt, long durationMs, int chunks, boolean verified) {
            this(provider, endpoint, method, httpStatus, requestedModel, responseModel, requestedEffort,
                responseEffort, responseId, completedAt, durationMs, chunks, verified, null, null);
        }
        public Evidence(String provider, String endpoint, String method, int httpStatus, String requestedModel,
                        String responseModel, String requestedEffort, String responseEffort, String responseId,
                        long completedAt, long durationMs, int chunks, boolean verified,
                        String requestedServiceTier, String responseServiceTier) {
            this.provider = provider; this.endpoint = endpoint; this.method = method; this.httpStatus = httpStatus;
            this.requestedModel = requestedModel; this.responseModel = responseModel; this.requestedEffort = requestedEffort;
            this.responseEffort = responseEffort; this.responseId = responseId; this.completedAt = completedAt;
            this.durationMs = durationMs; this.chunks = chunks; this.verified = verified;
            this.requestedServiceTier = requestedServiceTier; this.responseServiceTier = responseServiceTier;
        }
        public JSONObject toJson() {
            JSONObject value = new JSONObject();
            try { value.put("provider", provider).put("endpoint", endpoint).put("method", method).put("httpStatus", httpStatus)
                .put("requestedModel", requestedModel).put("responseModel", responseModel).put("requestedEffort", requestedEffort)
                .put("responseEffort", responseEffort).put("responseId", responseId).put("completedAt", completedAt)
                .put("durationMs", durationMs).put("chunks", chunks).put("verified", verified)
                .put("requestedServiceTier", requestedServiceTier).put("responseServiceTier", responseServiceTier); } catch (Exception ignored) { }
            return value;
        }
        public static Evidence read(JSONObject value, String provider) {
            if (value == null || !provider.equals(value.optString("provider")) || !value.optBoolean("verified")) return null;
            String endpoint = value.optString("endpoint"), method = value.optString("method");
            int status = value.optInt("httpStatus"), chunks = value.optInt("chunks");
            if (status < 200 || status >= 300 || chunks < 1 || chunks > 1000 || value.optLong("completedAt") <= 0) return null;
            if ("google".equals(provider)) {
                if (!GOOGLE_ENDPOINT.equals(endpoint) || !"GET".equals(method)) return null;
            } else if ("chatgpt".equals(provider) || "chatgpt-speed".equals(provider)) {
                for (String field : java.util.Arrays.asList("responseEffort", "requestedServiceTier", "responseServiceTier")) {
                    Object raw = value.opt(field);
                    if (raw != null && raw != JSONObject.NULL && !(raw instanceof String)) return null;
                }
                if (!"https://api.openai.com/v1/responses".equals(endpoint) || !"POST".equals(method)
                    || !ChatGptProvider.MODEL.equals(value.optString("requestedModel"))
                    || !(ChatGptProvider.MODEL.equals(value.optString("responseModel"))
                        || value.optString("responseModel").matches(Pattern.quote(ChatGptProvider.MODEL) + "-\\d{4}-\\d{2}-\\d{2}"))
                    || !"low".equals(value.optString("requestedEffort")) || value.optString("responseId").isEmpty()) return null;
                String effort = nullable(value, "responseEffort");
                if (effort != null && !"low".equals(effort)) return null;
                String requestedTier = nullable(value, "requestedServiceTier"), responseTier = nullable(value, "responseServiceTier");
                // Ordinary requests do not invent a requested tier. Historical Fast proofs
                // remain readable, but are isolated from the ordinary profile's cache.
                if (requestedTier != null && (!("fast".equals(requestedTier) || "priority".equals(requestedTier))
                    || !("fast".equals(responseTier) || "priority".equals(responseTier)))) return null;
                if (responseTier != null && !responseTier.matches("[a-z]{1,32}")) return null;
                if ("chatgpt-speed".equals(provider) && (!"priority".equals(requestedTier) || !("priority".equals(responseTier) || "fast".equals(responseTier)))) return null;
            } else return null;
            return new Evidence(provider, endpoint, method, status, nullable(value, "requestedModel"), nullable(value, "responseModel"),
                nullable(value, "requestedEffort"), nullable(value, "responseEffort"), nullable(value, "responseId"),
                value.optLong("completedAt"), Math.max(0, value.optLong("durationMs")), chunks, true,
                nullable(value, "requestedServiceTier"), nullable(value, "responseServiceTier"));
        }
        private static String nullable(JSONObject object, String key) {
            Object value = object.opt(key); return value instanceof String ? (String) value : null;
        }
    }
    public static final class State {
        public final Provider provider;
        public final boolean enabled, ready, storageError, recovering;
        public final long revision;
        public final int translated, pending, errors, skipped, active;
        public final String error;
        State(TranslationEngine engine) {
            provider = engine.provider; enabled = engine.enabled; ready = engine.ready;
            revision = engine.revision; translated = engine.translated;
            int waiting = 0;
            for (Job failed : engine.failed.values()) if (recoverable(failed.lastFailure)) waiting++;
            pending = engine.jobs.size() + waiting; errors = engine.failed.size() - waiting;
            skipped = engine.skipped; active = engine.active; recovering = engine.recovering;
            storageError = engine.store.hasStorageError();
            error = recovering ? "Соединение или сервис временно недоступны. Перевод продолжится автоматически." : engine.lastError;
        }
    }
    private static final class Job implements Comparable<Job> {
        final String text, hint; final Provider provider; final long revision, sequence;
        final Cancellation cancellation = new Cancellation();
        final CompletableFuture<Result> future = new CompletableFuture<>();
        long dispatchOrder, retryGeneration; int priority, attempts; boolean slotHeld, recoveryProbe;
        Exception lastFailure;
        ScheduledFuture<?> retryTimer; java.util.concurrent.Future<?> task;
        Job(String text, String hint, Provider provider, long revision, long sequence, int priority) {
            this.text = text; this.hint = hint; this.provider = provider; this.revision = revision; this.sequence = sequence;
            this.dispatchOrder = sequence;
            this.priority = priority > 0 ? 1 : 0;
        }
        @Override public int compareTo(Job other) { int urgent = Integer.compare(other.priority, priority); return urgent != 0 ? urgent : Long.compare(dispatchOrder, other.dispatchOrder); }
    }
    private static final class Admission {
        final String text, hint; int priority;
        final CompletableFuture<Result> future = new CompletableFuture<>();
        Admission(String text, String hint, int priority) { this.text = text; this.hint = hint; this.priority = priority > 0 ? 1 : 0; }
    }
    private final Object guard = new Object();
    private final TranslationStore store;
    private final ChatGptProvider chatGpt;
    private final ExecutorService workers = Executors.newCachedThreadPool( action -> { Thread thread = new Thread(action, "xrt-translate"); thread.setDaemon(true); return thread; });
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(action -> { Thread thread = new Thread(action, "xrt-retry"); thread.setDaemon(true); return thread; });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final PriorityQueue<Job> queue = new PriorityQueue<>();
    private final Map<String, Job> jobs = new LinkedHashMap<>(), failed = new LinkedHashMap<>();
    private final EnumMap<Provider, Long> providerCooldowns = new EnumMap<>(Provider.class);
    private final long retryDelayMs, recoveryDelayMs;
    static final int MAX_ATTEMPTS = 6;
    private final DispatchGate dispatchGate = new DispatchGate();
    private final Map<String, Admission> beforeReady = new LinkedHashMap<>();
    private List<String> lastNativeOrder = Collections.emptyList();
    private final Map<String, Integer> nativeRanks = new LinkedHashMap<>();
    private final EnumMap<Provider, CloudProvider> providers = new EnumMap<>(Provider.class);
    private Throwable loadFailure;
    private Provider provider = Provider.GOOGLE;
    private boolean enabled = true, ready, admittingStartup, recovering;
    private boolean detailPreparationPending;
    private long revision, sequence, dispatchSequence, detailPreparationToken;
    private ScheduledFuture<?> cooldownTimer;
    private ScheduledFuture<?> recoveryTimer;
    private Job recoveryJob;
    private int recoveryFailures;
    private long recoveryEpoch;
    private int active, translated, skipped;
    private String lastError;
    public static TranslationEngine init(Context context) {
        TranslationEngine current = instance;
        if (current == null) synchronized (TranslationEngine.class) {
            if (instance == null) instance = new TranslationEngine(new TranslationStore(context), ChatGptProvider.shared(context));
            current = instance;
        }
        return current;
    }
    public static TranslationEngine shared() {
        TranslationEngine current = instance;
        if (current == null) throw new IllegalStateException("Translation engine has not been initialized");
        return current;
    }
    TranslationEngine(TranslationStore store, ChatGptProvider chatGpt) {
        this(store, chatGpt, 3000);
    }
    TranslationEngine(TranslationStore store, ChatGptProvider chatGpt, long retryDelayMs) {
        this.store = store; this.chatGpt = chatGpt; this.retryDelayMs = Math.max(1, retryDelayMs);
        this.recoveryDelayMs = Math.min(15_000, this.retryDelayMs * 5);
        providers.put(Provider.GOOGLE, this::googleTranslate);
        if (chatGpt != null) { providers.put(Provider.CHATGPT, chatGpt); providers.put(Provider.CHATGPT_SPEED, (text, hint, cancellation) -> chatGpt.translate(text, hint, cancellation, true)); }
        store.ready().whenComplete((settings, error) -> {
            synchronized (guard) {
                if (error != null) {
                    enabled = false; loadFailure = error; lastError = "Не удалось прочитать настройки. Перевод остановлен.";
                    for (Admission pending : beforeReady.values()) pending.future.completeExceptionally(error);
                } else {
                    provider = settings.provider; enabled = settings.enabled; ready = true; admittingStartup = true;
                    // CompletableFuture dependent callbacks are not a FIFO admission queue.
                    while (!beforeReady.isEmpty()) {
                        Admission pending = beforeReady.remove(beforeReady.keySet().iterator().next());
                        if (pending.future.isCancelled()) continue;
                        CompletableFuture<Result> admitted = enqueueLocked(pending.text, pending.hint, 0, pending.priority);
                        pending.future.whenComplete((result, failure) -> { if (pending.future.isCancelled()) admitted.cancel(false); });
                        admitted.whenComplete((result, failure) -> {
                            if (failure == null) pending.future.complete(result); else pending.future.completeExceptionally(failure);
                        });
                    }
                    admittingStartup = false; pumpLocked();
                }
                beforeReady.clear();
            }
            changed();
        });
    }
    public ChatGptProvider chatGpt() { return chatGpt; }
    public void setChatGptProvider(CloudProvider translator) { synchronized (guard) { providers.put(Provider.CHATGPT, translator); } }
    public Provider getProvider() { synchronized (guard) { return provider; } }
    public long getRevision() { synchronized (guard) { return revision; } }
    public boolean isEnabled() { synchronized (guard) { return enabled && ready; } }
    /** A not-yet-loaded store must not be mistaken for the user disabling translation. */
    public boolean isConfiguredEnabled() { synchronized (guard) { return enabled; } }
    public State getState() { synchronized (guard) { return new State(this); } }
    public void addListener(Listener listener) { listeners.addIfAbsent(listener); }
    public void removeListener(Listener listener) { listeners.remove(listener); }
    private void changed() { State state = getState(); for (Listener listener : listeners) try { listener.onChanged(state); } catch (RuntimeException ignored) { } }
    public void setProvider(Provider value) {
        if (value == null) return;
        synchronized (guard) { if (!ready || provider == value) return; provider = value; cancelLocked(); }
        persist(); changed();
    }
    public void setEnabled(boolean value) {
        synchronized (guard) { if (!ready || enabled == value) return; enabled = value; cancelLocked(); }
        persist(); changed();
    }
    private void persist() {
        Provider chosen; boolean on;
        synchronized (guard) { chosen = provider; on = enabled; }
        store.saveSettings(chosen, on).thenAccept(success -> { if (!success) { synchronized (guard) { lastError = "Не удалось сохранить настройки."; } changed(); } });
    }
    public void cancelPending() { synchronized (guard) { cancelLocked(); } changed(); }
    public void authInvalidated() { synchronized (guard) { if (provider.isChatGpt()) cancelLocked(); } changed(); }
    /** Reserve the next send for the opened post while X obtains its complete source. */
    public long beginDetailPreparation() {
        final long token;
        synchronized (guard) { token = ++detailPreparationToken; detailPreparationPending = true; }
        timers.schedule(() -> finishDetailPreparation(token), 15, TimeUnit.SECONDS);
        return token;
    }
    /** Restore a revision-invalidated reservation without extending an existing/expired one. */
    public long ensureDetailPreparation(long previousToken) {
        final long token;
        synchronized (guard) {
            if (previousToken == detailPreparationToken || detailPreparationPending) return detailPreparationToken;
            token = ++detailPreparationToken; detailPreparationPending = true;
        }
        timers.schedule(() -> finishDetailPreparation(token), 15, TimeUnit.SECONDS);
        return token;
    }
    public void finishDetailPreparation(long token) {
        synchronized (guard) { if (token != detailPreparationToken || !detailPreparationPending) return; detailPreparationPending = false; pumpLocked(); }
        changed();
    }
    public void setPostPriority(String text, boolean primary) {
        synchronized (guard) {
            int priority = primary ? 1 : 0;
            Admission waiting = beforeReady.get(text); if (waiting != null) waiting.priority = priority;
            Job pending = jobs.get(text);
            if (pending != null) { boolean queued = queue.remove(pending); pending.priority = priority; if (queued) queue.add(pending); }
            Job error = failed.get(text); if (error != null) error.priority = priority;
            pumpLocked();
        }
    }
    private void cancelLocked() {
        revision++; queue.clear(); failed.clear();
        lastError = null;
        if (cooldownTimer != null) { cooldownTimer.cancel(false); cooldownTimer = null; }
        stopRecoveryLocked();
        detailPreparationPending = false; detailPreparationToken++;
        List<Job> cancelled = new ArrayList<>(jobs.values()); jobs.clear();
        List<Admission> deferred = new ArrayList<>(beforeReady.values()); beforeReady.clear();
        for (Admission pending : deferred) pending.future.completeExceptionally(failure("Перевод отменён.", "CANCELLED"));
        for (Job job : cancelled) { cancelAttemptLocked(job); job.future.completeExceptionally(failure("Перевод отменён.", "CANCELLED")); }
    }
    public Result cached(String text) { synchronized (guard) { if (!ready || !enabled) return null; Result value = store.cached(provider, text); return value == null ? null : value.atRevision(revision); } }
    public CompletableFuture<Result> translate(String text, String languageHint, int priority) {
        if (text == null || text.length() > TranslationSource.MAX_TEXT || !validUnicode(text)) return failedFuture(failure("Некорректный текст поста.", "INVALID_TEXT"));
        CompletableFuture<Result> response;
        synchronized (guard) {
            String hint = languageHint == null ? "" : languageHint;
            if (!ready || admittingStartup) {
                if (loadFailure != null) { CompletableFuture<Result> failure = new CompletableFuture<>(); failure.completeExceptionally(loadFailure); return failure; }
                Admission existing = beforeReady.get(text);
                if (existing != null) { existing.priority = Math.max(existing.priority, priority > 0 ? 1 : 0); return existing.future; }
                if (beforeReady.size() >= MAX_PENDING) return failedFuture(failure("Очередь перевода заполнена.", "QUEUE_FULL"));
                Admission pending = new Admission(text, hint, priority); beforeReady.put(text, pending); return pending.future;
            }
            response = enqueueLocked(text, hint, 0, priority); pumpLocked();
        }
        changed(); return response;
    }
    private CompletableFuture<Result> enqueueLocked(String text, String hint, long firstSeenSequence, int priority) {
        if (!enabled) return failedFuture(failure("Перевод выключен.", "DISABLED"));
        Result previous = store.cached(provider, text);
        if (previous != null) { previous = previous.atRevision(revision); store.record(text, previous); return CompletableFuture.completedFuture(previous); }
        // Already-visible cached text and local no-ops never wait behind remote work.
        if (alreadyRussian(text, hint)) { Result skip = new Result(text, "ru", true, provider.wireName, false, null).atRevision(revision); store.put(provider, text, skip); skipped++; return CompletableFuture.completedFuture(skip); }
        Job existing = jobs.get(text);
        if (existing != null) {
            if (priority > 0 && existing.priority == 0) { boolean queued = queue.remove(existing); existing.priority = 1; if (queued) queue.add(existing); }
            return existing.future;
        }
        Job previousFailure = failed.get(text);
        if (previousFailure != null && previousFailure.revision == revision) return previousFailure.future;
        if (jobs.size() >= MAX_PENDING) return failedFuture(failure("Очередь перевода заполнена.", "QUEUE_FULL"));
        Job job = new Job(text, hint, provider, revision, firstSeenSequence == 0 ? ++sequence : firstSeenSequence, priority);
        job.dispatchOrder = ++dispatchSequence;
        jobs.put(text, job); queue.add(job);
        job.future.whenComplete((result, error) -> { if (job.future.isCancelled()) cancelJob(job); });
        return job.future;
    }
    /** Native ready timeline snapshots reserve the whole top-to-bottom batch before dispatch. */
    public List<CompletableFuture<Result>> translateBatch(List<TranslationSource.Post> posts) {
        return translateBatch(posts, null);
    }
    /** A newer native snapshot may prepend/reorder rows that have not started yet. */
    public List<CompletableFuture<Result>> translateBatch(List<TranslationSource.Post> posts, List<String> nativeOrder) {
        List<CompletableFuture<Result>> futures = new ArrayList<>();
        synchronized (guard) {
            for (TranslationSource.Post post : posts) {
                if (post == null || post.text == null || post.text.length() > TranslationSource.MAX_TEXT || !validUnicode(post.text)) {
                    futures.add(failedFuture(failure("Некорректный текст поста.", "INVALID_TEXT"))); continue;
                }
                if (!ready || admittingStartup) {
                    if (loadFailure != null) { CompletableFuture<Result> failure = new CompletableFuture<>(); failure.completeExceptionally(loadFailure); futures.add(failure); continue; }
                    Admission pending = beforeReady.get(post.text);
                    if (pending == null) {
                        if (beforeReady.size() >= MAX_PENDING) { futures.add(failedFuture(failure("Очередь перевода заполнена.", "QUEUE_FULL"))); continue; }
                        pending = new Admission(post.text, post.language == null ? "" : post.language, 0); beforeReady.put(post.text, pending);
                    }
                    futures.add(pending.future);
                } else futures.add(enqueueLocked(post.text, post.language == null ? "" : post.language, 0, 0));
            }
            if (nativeOrder != null) {
                lastNativeOrder = new ArrayList<>(nativeOrder); nativeRanks.clear();
                for (String text : nativeOrder) if (!nativeRanks.containsKey(text)) nativeRanks.put(text, nativeRanks.size());
                orderQueuedLocked(lastNativeOrder);
            }
            pumpLocked();
        }
        if (!posts.isEmpty()) changed(); return futures;
    }
    private void orderQueuedLocked(List<String> nativeOrder) {
        LinkedHashMap<String, Admission> orderedAdmissions = new LinkedHashMap<>();
        for (String text : nativeOrder) { Admission item = beforeReady.get(text); if (item != null) orderedAdmissions.put(text, item); }
        for (Map.Entry<String, Admission> item : beforeReady.entrySet()) orderedAdmissions.putIfAbsent(item.getKey(), item.getValue());
        beforeReady.clear(); beforeReady.putAll(orderedAdmissions);
        List<Job> remaining = new ArrayList<>(queue); Collections.sort(remaining); LinkedHashSet<Job> queued = new LinkedHashSet<>(remaining);
        LinkedHashMap<String, Job> ordered = new LinkedHashMap<>();
        for (String text : nativeOrder) { Job item = jobs.get(text); if (item != null && queued.contains(item)) ordered.put(text, item); }
        for (Job item : remaining) ordered.putIfAbsent(item.text, item);
        queue.clear();
        for (Job item : ordered.values()) { item.dispatchOrder = ++dispatchSequence; queue.add(item); }
    }
    private int compareRetryOrder(Job first, Job second) {
        int priority = Integer.compare(second.priority, first.priority);
        if (priority != 0) return priority;
        int rank = Integer.compare(nativeRanks.getOrDefault(first.text, Integer.MAX_VALUE), nativeRanks.getOrDefault(second.text, Integer.MAX_VALUE));
        return rank != 0 ? rank : first.compareTo(second);
    }
    private void cancelJob(Job job) {
        synchronized (guard) {
            if (job.revision != revision || jobs.get(job.text) != job) return;
            job.cancellation.cancel(); queue.remove(job); jobs.remove(job.text);
            cancelAttemptLocked(job);
            if (job == recoveryJob) {
                recoveryJob = null;
                if (hasRecoverableFailuresLocked()) scheduleRecoveryLocked(); else stopRecoveryLocked();
            }
            pumpLocked();
        }
        changed();
    }
    public void prewarm(TranslationSource.Post post) { if (post != null) translate(post.text, post.language, 0).exceptionally(error -> null); }
    private void cancelAttemptLocked(Job job) {
        job.retryGeneration++;
        if (job.retryTimer != null) { job.retryTimer.cancel(false); job.retryTimer = null; }
        job.cancellation.cancel();
        if (job.task != null) job.task.cancel(true);
        if (job.slotHeld) { job.slotHeld = false; active--; }
    }
    private void pumpLocked() {
        long now = System.currentTimeMillis(), until = providerCooldowns.getOrDefault(provider, 0L);
        if (until > now) {
            final long expected = revision;
            if (cooldownTimer == null) cooldownTimer = timers.schedule(() -> {
                synchronized (guard) { cooldownTimer = null; if (revision == expected) pumpLocked(); } changed();
            }, Math.max(1, until - now), TimeUnit.MILLISECONDS);
            return;
        }
        int limit = provider == Provider.GOOGLE ? 5 : 6;
        while (enabled && ready && active < limit && !queue.isEmpty()) {
            Job job;
            if (recovering) {
                // One failed real post tests access. Park all other work while the
                // service is unreachable, including newly loaded timeline rows.
                if (recoveryJob == null || !queue.remove(recoveryJob)) return;
                job = recoveryJob;
            } else {
                if (detailPreparationPending && queue.peek().priority == 0) return;
                job = queue.poll();
            }
            if (job.future.isDone() || job.slotHeld || jobs.get(job.text) != job) continue;
            dispatchGate.add(job.cancellation); job.attempts++; job.slotHeld = true; active++;
            job.task = workers.submit(() -> execute(job));
        }
    }
    private void execute(Job job) {
        Result result = null; Exception problem = null;
        try {
            job.cancellation.check(); CloudProvider translator;
            synchronized (guard) { translator = providers.get(job.provider); }
            if (translator == null) throw failure("Переводчик недоступен.", "PROVIDER_UNAVAILABLE");
            if (job.attempts > 1 && job.provider.isChatGpt() && chatGpt != null)
                chatGpt.resetAdmissionForRetry(job.provider == Provider.CHATGPT_SPEED);
            result = translator.translate(job.text, job.hint, job.cancellation); job.cancellation.check();
            if (result == null || !job.provider.wireName.equals(result.provider) || result.text == null || result.text.trim().isEmpty()
                || result.text.length() > 300000 || !validUnicode(result.text) || (!result.skipped && (result.evidence == null || !result.evidence.verified)))
                throw failure("Переводчик вернул некорректный ответ.", "INVALID_RESPONSE");
        } catch (Exception error) { problem = error; }
        catch (LinkageError | AssertionError incompatible) { problem = failure("Ошибка совместимости переводчика. Обновите патч.", "RUNTIME_COMPATIBILITY"); }
        finally { job.cancellation.requestStarted(); }
        synchronized (guard) {
            if (job.slotHeld) { job.slotHeld = false; active--; }
            boolean current = job.revision == revision && jobs.get(job.text) == job;
            if (current) {
                if (problem == null) {
                    jobs.remove(job.text); result = result.atRevision(revision);
                    store.put(job.provider, job.text, result); store.record(job.text, result); failed.remove(job.text);
                    if (result.skipped) skipped++; else translated++;
                    // Only a verified network result proves that this provider is
                    // reachable again. Local/cache skips never release the outage.
                    if (recovering && job.recoveryProbe) {
                        if (!result.fromCache && result.evidence != null && result.evidence.verified) resumeRecoveredLocked();
                        else {
                            recoveryJob = null;
                            if (hasRecoverableFailuresLocked()) scheduleRecoveryLocked(); else stopRecoveryLocked();
                        }
                    }
                    if (failed.isEmpty()) lastError = null;
                    job.future.complete(result);
                } else {
                    job.lastFailure = problem;
                    boolean cancelled = problem instanceof TranslationException && ("CANCELLED".equals(((TranslationException)problem).code)
                        || "AUTH_CANCELLED".equals(((TranslationException)problem).code));
                    if (!cancelled) {
                        lastError = problem instanceof TranslationException ? ((TranslationException)problem).diagnostic() : "Не удалось выполнить перевод.";
                        if (problem instanceof TranslationException) {
                            TranslationException typed = (TranslationException)problem;
                            if (typed.requestDiagnostic() != null && !"AUTH_CANCELLED".equals(typed.code)) store.recordFailure(typed.requestDiagnostic());
                            // The final attempt can extend a provider reset after
                            // another row already scheduled a recovery probe.
                            // Admission must honor that deadline for every failure.
                            if (typed.retryAt > System.currentTimeMillis()) {
                                providerCooldowns.put(job.provider, Math.max(providerCooldowns.getOrDefault(job.provider, 0L), typed.retryAt));
                            }
                        }
                    }
                    if (!cancelled && job.attempts < MAX_ATTEMPTS && !job.recoveryProbe) {
                        long delay = retryDelayMs;
                        if (problem instanceof TranslationException) {
                            long retryAt = ((TranslationException)problem).retryAt;
                            if (retryAt > System.currentTimeMillis()) {
                                delay = Math.max(delay, retryAt - System.currentTimeMillis());
                            }
                        }
                        // The original job and future own this six-attempt series.
                        // Rendering cannot reset it; only verified access recovery
                        // starts a later series for previously failed network work.
                        final long retryGeneration = ++job.retryGeneration;
                        job.retryTimer = timers.schedule(() -> {
                            synchronized (guard) {
                                if (job.retryGeneration != retryGeneration) return;
                                job.retryTimer = null;
                                if (job.revision != revision || jobs.get(job.text) != job || job.future.isDone() || job.slotHeld) return;
                                if (!queue.contains(job)) queue.add(job);
                                if (!lastNativeOrder.isEmpty()) orderQueuedLocked(lastNativeOrder);
                                pumpLocked();
                            }
                            changed();
                        }, Math.max(1, delay), TimeUnit.MILLISECONDS);
                    } else {
                        jobs.remove(job.text);
                        job.cancellation.googleProgress = null;
                        if (!cancelled) { failed.put(job.text, job); while (failed.size() > MAX_PENDING) failed.remove(failed.keySet().iterator().next()); }
                        if (job == recoveryJob) recoveryJob = null;
                        if (!cancelled && recoverable(problem)) {
                            recovering = true;
                            if (job.recoveryProbe) recoveryFailures = Math.min(2, recoveryFailures + 1);
                            scheduleRecoveryLocked();
                        } else if (recovering && job.recoveryProbe) {
                            if (!cancelled) {
                                // The probe now has a definitive error. Let other
                                // posts seek their own results instead of waiting
                                // for one recovery timer per failed source.
                                resumeRecoveredLocked();
                            } else if (hasRecoverableFailuresLocked()) scheduleRecoveryLocked();
                            else stopRecoveryLocked();
                        }
                        job.future.completeExceptionally(problem);
                    }
                }
            }
            pumpLocked();
        }
        changed();
    }
    public void retryFailed() {
        synchronized (guard) {
            stopRecoveryLocked();
            if (provider.isChatGpt() && chatGpt != null) chatGpt.resetAdmissionForRetry(provider == Provider.CHATGPT_SPEED);
            List<Job> retry = new ArrayList<>(failed.values()); failed.clear(); lastError = null;
            for (Job job : retry) enqueueLocked(job.text, job.hint, job.sequence, job.priority).exceptionally(error -> null);
            if (!lastNativeOrder.isEmpty()) orderQueuedLocked(lastNativeOrder);
            pumpLocked();
        }
        changed();
    }
    /** Transport/access failures can recover without a new Android network event:
     * VPN routing or captive portals can change while the network remains connected. */
    private static boolean recoverable(Exception error) {
        if (!(error instanceof TranslationException)) return false;
        TranslationException failure = (TranslationException)error;
        String code = failure.code;
        if ("CANCELLED".equals(code) || "AUTH_CANCELLED".equals(code) || "SIGN_IN_REQUIRED".equals(code)
            || "SPEED_UNAVAILABLE".equals(code) || "SPEED_UNCONFIRMED".equals(code)
            || "MODEL_UNAVAILABLE".equals(code) || "model_not_found".equals(code)
            || "EFFORT_MISMATCH".equals(code) || "EFFORT_UNCONFIRMED".equals(code)
            || "subscription_sharing_user_not_eligible".equals(code)
            || "subscription_sharing_unsupported_capability".equals(code)) return false;
        if ("GOOGLE_CHALLENGE".equals(code) || "OPENAI_CHALLENGE".equals(code)) return true;
        if (failure.status == 400 || failure.status == 401 || failure.status == 403) return false;
        return failure.status == 408 || failure.status == 429 || failure.status >= 500 && failure.status <= 599
            || "NETWORK".equals(code) || "NETWORK_ERROR".equals(code) || "NETWORK_TIMEOUT".equals(code)
            || "DNS_ERROR".equals(code) || "CONNECT_ERROR".equals(code) || "TLS_ERROR".equals(code)
            || "TIMEOUT".equals(code) || "REQUEST_TIMEOUT".equals(code)
            || "INCOMPLETE_RESPONSE".equals(code) || "server_error".equals(code) || "internal_error".equals(code)
            || "overloaded_error".equals(code) || "rate_limit_exceeded".equals(code)
            || "subscription_sharing_usage_limit_exceeded".equals(code)
            || "subscription_sharing_usage_unavailable".equals(code) || "subscription_sharing_user_unavailable".equals(code);
    }
    private boolean hasRecoverableFailuresLocked() {
        for (Job job : failed.values()) if (recoverable(job.lastFailure)) return true;
        return false;
    }
    private void stopRecoveryLocked() {
        recovering = false; recoveryFailures = 0; recoveryJob = null; recoveryEpoch++;
        if (recoveryTimer != null) { recoveryTimer.cancel(false); recoveryTimer = null; }
    }
    private void scheduleRecoveryLocked() {
        if (!enabled || !ready || !recovering || recoveryTimer != null || recoveryJob != null) return;
        long delay = Math.min(60_000, recoveryDelayMs * (1L << recoveryFailures));
        for (Job job : failed.values()) if (recoverable(job.lastFailure) && job.lastFailure instanceof TranslationException) {
            TranslationException failure = (TranslationException)job.lastFailure;
            // Honor the service's reset deadline, including quota and rate limits.
            if (failure.retryAt > System.currentTimeMillis()) delay = Math.max(delay, failure.retryAt - System.currentTimeMillis());
            else if (failure.status == 429 || "subscription_sharing_usage_limit_exceeded".equals(failure.code)) delay = Math.max(delay, retryDelayMs * 20);
        }
        final long expectedRevision = revision, expectedEpoch = recoveryEpoch;
        recoveryTimer = timers.schedule(() -> {
            synchronized (guard) {
                if (revision != expectedRevision || recoveryEpoch != expectedEpoch) return;
                recoveryTimer = null;
                if (!enabled || !recovering || recoveryJob != null) return;
                Job selected = null;
                for (Job candidate : failed.values()) if (recoverable(candidate.lastFailure)
                    && (selected == null || compareRetryOrder(candidate, selected) < 0)) selected = candidate;
                if (selected == null) { stopRecoveryLocked(); pumpLocked(); return; }
                failed.remove(selected.text);
                Job probe = new Job(selected.text, selected.hint, provider, revision, selected.sequence, selected.priority);
                probe.dispatchOrder = selected.dispatchOrder; probe.recoveryProbe = true; probe.attempts = MAX_ATTEMPTS - 1;
                probe.lastFailure = selected.lastFailure; recoveryJob = probe;
                jobs.put(probe.text, probe); queue.add(probe);
                probe.future.whenComplete((value, error) -> { if (probe.future.isCancelled()) cancelJob(probe); });
                pumpLocked();
            }
            changed();
        }, Math.max(1, delay), TimeUnit.MILLISECONDS);
    }
    private void resumeRecoveredLocked() {
        // A different in-flight request can have received a later Retry-After.
        // Leave its deadline in place; pumpLocked still enforces it.
        stopRecoveryLocked();
        List<Job> retry = new ArrayList<>();
        for (Job job : failed.values()) if (recoverable(job.lastFailure)) retry.add(job);
        Collections.sort(retry, this::compareRetryOrder);
        for (Job job : retry) {
            failed.remove(job.text);
            enqueueLocked(job.text, job.hint, job.sequence, job.priority).exceptionally(error -> null);
        }
        // Work already waiting for a normal retry also receives the recovered
        // connection immediately, without waiting out an obsolete network timer.
        for (Job job : jobs.values()) if (!job.slotHeld && recoverable(job.lastFailure)) {
            job.retryGeneration++;
            if (job.retryTimer != null) { job.retryTimer.cancel(false); job.retryTimer = null; }
            job.attempts = 0; job.recoveryProbe = false;
            if (!queue.contains(job)) queue.add(job);
        }
        if (!lastNativeOrder.isEmpty()) orderQueuedLocked(lastNativeOrder);
    }
    public CompletableFuture<List<TranslationStore.Entry>> history() { return store.history(); }
    public CompletableFuture<Boolean> clearHistory() { return store.clearHistory().thenApply(success -> { changed(); return success; }); }
    public TranslationStore.Entry lastRequest() { return store.lastRequest(getProvider()); }
    public RequestDiagnostic lastFailedRequest() { return store.lastFailure(getProvider()); }
    private static <T> CompletableFuture<T> failedFuture(Exception error) { CompletableFuture<T> future = new CompletableFuture<>(); future.completeExceptionally(error); return future; }
    static TranslationException failure(String text, String code) { return new TranslationException(text, code, 0, 0); }
    static boolean validUnicode(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) { if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) return false; }
            else if (Character.isLowSurrogate(ch)) return false;
        }
        return true;
    }
    private static final Pattern NON_BODY = Pattern.compile("https?://\\S+|www\\.\\S+|(?<![\\p{L}\\p{N}_])[@#][\\p{L}\\p{N}_]+", Pattern.CASE_INSENSITIVE);
    static boolean alreadyRussian(String text, String hint) {
        String body = NON_BODY.matcher(text).replaceAll(" ");
        int cyrillic = 0, latin = 0, other = 0, latinWords = 0; boolean inLatin = false;
        for (int offset = 0; offset < body.length();) {
            int point = body.codePointAt(offset); offset += Character.charCount(point);
            Character.UnicodeScript script = Character.UnicodeScript.of(point);
            if (!Character.isLetter(point)) { inLatin = false; continue; }
            if (script == Character.UnicodeScript.CYRILLIC) { cyrillic++; inLatin = false; }
            else if (script == Character.UnicodeScript.LATIN) { latin++; if (!inLatin) latinWords++; inLatin = true; }
            else { other++; inLatin = false; }
        }
        if (cyrillic + latin + other == 0) return true;
        if (other > 0) return false;
        String language = hint == null ? "" : hint.toLowerCase(java.util.Locale.ROOT).split("[-_]", 2)[0];
        // Cyrillic is also used by Ukrainian, Bulgarian, Serbian and other languages.
        if (!language.isEmpty() && !"und".equals(language) && !"ru".equals(language)) return false;
        if (body.matches("(?s).*[іІїЇєЄґҐўЎјЈњЊљЉћЋђЂџЏ].*")) return false;
        // Metadata alone never masks a clearly foreign sentence. A couple of names in Russian are left alone.
        return "ru".equals(language) && cyrillic > 0 && (latin == 0 || (cyrillic >= latin && latinWords <= 2));
    }
    static List<String> splitGoogle(String text) throws TranslationException {
        List<String> parts = new ArrayList<>(); int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + 1000);
            if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
            while (end > start && encodedLength(text.substring(start, end)) > 6500) {
                end--; if (end > start && Character.isLowSurrogate(text.charAt(end))) end--;
            }
            if (end <= start) throw failure("Не удалось разделить длинный пост.", "INVALID_TEXT");
            if (end < text.length()) {
                int boundary = -1;
                for (int i = end - 1; i >= start + (end - start) / 2; i--) if (Character.isWhitespace(text.charAt(i))) { boundary = i + 1; break; }
                if (boundary > start) end = boundary;
            }
            parts.add(text.substring(start, end)); start = end;
        }
        return parts;
    }
    private static int encodedLength(String text) { return encode(text).length(); }
    private static String encode(String text) { try { return URLEncoder.encode(text, "UTF-8"); } catch (Exception impossible) { throw new IllegalStateException(impossible); } }
    private static final class GoogleProgress {
        final List<String> pieces;
        final StringBuilder text = new StringBuilder();
        final long started = System.currentTimeMillis();
        int next, chunks, status;
        String language = "";
        GoogleProgress(String source) throws TranslationException { pieces = splitGoogle(source); }
    }
    private Result googleTranslate(String text, String hint, Cancellation cancellation) throws Exception {
        GoogleProgress progress = cancellation.googleProgress;
        if (progress == null) {
            progress = new GoogleProgress(text);
            cancellation.googleProgress = progress;
        }
        for (; progress.next < progress.pieces.size(); progress.next++) {
            cancellation.check();
            String piece = progress.pieces.get(progress.next);
            int leading = 0, trailing = piece.length();
            while (leading < trailing && Character.isWhitespace(piece.charAt(leading))) leading++;
            while (trailing > leading && Character.isWhitespace(piece.charAt(trailing - 1))) trailing--;
            if (trailing > leading) {
                GooglePart part = googlePart(piece.substring(leading, trailing), cancellation);
                progress.status = part.status;
                progress.chunks++;
                if (progress.language.isEmpty()) progress.language = part.language;
                progress.text.append(piece, 0, leading).append(part.text);
            } else {
                progress.text.append(piece, 0, leading);
            }
            progress.text.append(piece, trailing, piece.length());
            if (progress.text.length() > 300000) {
                cancellation.googleProgress = null;
                throw failure("Ответ Google слишком большой.", "INVALID_RESPONSE");
            }
        }
        cancellation.googleProgress = null;
        String output = progress.text.toString();
        Evidence proof = new Evidence("google", GOOGLE_ENDPOINT, "GET", progress.status, null, null, null, null, null,
            System.currentTimeMillis(), Math.max(0, System.currentTimeMillis() - progress.started), progress.chunks, true);
        return new Result(output, progress.language, output.equals(text), "google", false, proof);
    }
    static final class GooglePart {
        final String text, language; final int status;
        GooglePart(String text, String language, int status) { this.text = text; this.language = language; this.status = status; }
    }
    private GooglePart googlePart(String text, Cancellation cancellation) throws Exception {
        {
            cancellation.check();
            HttpURLConnection connection = (HttpURLConnection) new URL(GOOGLE_ENDPOINT + "?client=gtx&sl=auto&tl=ru&dt=t&q=" + encode(text)).openConnection();
            connection.setConnectTimeout(12000); connection.setReadTimeout(20000); connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", GOOGLE_USER_AGENT);
            Runnable disconnect = connection::disconnect;
            cancellation.onCancel(disconnect);
            AtomicBoolean deadlineExpired = new AtomicBoolean();
            ScheduledFuture<?> requestDeadline = null;
            try {
                int status;
                cancellation.beforeRequest();
                // readTimeout only bounds the silence between reads. A slow-drip
                // response can otherwise occupy a queue slot for an unlimited time.
                requestDeadline = timers.schedule(() -> { deadlineExpired.set(true); connection.disconnect(); }, 35, TimeUnit.SECONDS);
                try { connection.connect(); } finally { cancellation.requestStarted(); }
                status = connection.getResponseCode();
                cancellation.check();
                if (deadlineExpired.get()) throw failure("Google не ответил вовремя.", "NETWORK_TIMEOUT");
                if (status == 429) {
                    long deadline = ChatGptProvider.retryAt(connection.getHeaderField("Retry-After"), System.currentTimeMillis());
                    throw new TranslationException("Google временно ограничил запросы.", "RATE_LIMIT", 429, deadline);
                }
                if (status >= 300 && status < 400 && googleChallenge(connection.getHeaderField("Location")))
                    throw new TranslationException("Google запросил проверку для текущего соединения. Попробуйте другой сервер VPN и повторите.", "GOOGLE_CHALLENGE", status,
                        ChatGptProvider.retryAt(connection.getHeaderField("Retry-After"), System.currentTimeMillis()));
                if (status < 200 || status >= 300) throw new TranslationException("Google не выполнил перевод.", "GOOGLE_HTTP", status,
                    ChatGptProvider.retryAt(connection.getHeaderField("Retry-After"), System.currentTimeMillis()));
                String contentType = connection.getContentType();
                if (contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("text/html"))
                    throw new TranslationException("Google вернул страницу проверки вместо перевода. Попробуйте другой сервер VPN и повторите.", "GOOGLE_CHALLENGE", status, 0);
                String response;
                try (InputStream input = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192]; int count;
                    while ((count = input.read(buffer)) >= 0) { cancellation.check(); if (deadlineExpired.get()) throw failure("Google не ответил вовремя.", "NETWORK_TIMEOUT"); if (bytes.size() + count > 2 * 1024 * 1024) throw failure("Ответ Google слишком большой.", "INVALID_RESPONSE"); bytes.write(buffer, 0, count); }
                    response = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
                }
                if (deadlineExpired.get()) throw failure("Google не ответил вовремя.", "NETWORK_TIMEOUT");
                return parseGoogle(response, status);
            } catch (java.io.IOException offline) {
                cancellation.check(); if (deadlineExpired.get()) throw failure("Google не ответил вовремя.", "NETWORK_TIMEOUT");
                throw failure("Нет соединения с Google.", "NETWORK");
            } finally {
                cancellation.removeCancelAction(disconnect);
                if (requestDeadline != null) requestDeadline.cancel(false);
                connection.disconnect();
            }
        }
    }
    static boolean googleChallenge(String location) {
        if (location == null) return false;
        try { java.net.URI uri = new java.net.URI(location); return "https".equals(uri.getScheme())
            && ("www.google.com".equals(uri.getHost()) || "google.com".equals(uri.getHost()))
            && uri.getPath() != null && uri.getPath().startsWith("/sorry/"); }
        catch (Exception invalid) { return false; }
    }
    static GooglePart parseGoogle(String response, int status) throws Exception {
        try {
        JSONArray root = new JSONArray(response), sentences = root.optJSONArray(0); StringBuilder translated = new StringBuilder();
        if (sentences == null || sentences.length() == 0) throw failure("Пустой ответ Google.", "INVALID_RESPONSE");
        for (int i = 0; i < sentences.length(); i++) {
            JSONArray sentence = sentences.optJSONArray(i);
            if (sentence == null || !(sentence.opt(0) instanceof String)) throw failure("Некорректный ответ Google.", "INVALID_RESPONSE");
            translated.append(sentence.getString(0));
        }
        if (translated.toString().trim().isEmpty()) throw failure("Пустой ответ Google.", "INVALID_RESPONSE");
        return new GooglePart(translated.toString(), root.optString(2, ""), status);
        } catch (org.json.JSONException malformed) { throw new TranslationException("Некорректный ответ Google.", "INVALID_RESPONSE", status, 0); }
    }
    private static void pause(long ms, Cancellation cancellation) throws Exception {
        long until = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < until) { cancellation.check(); Thread.sleep(Math.min(50, Math.max(1, until - System.currentTimeMillis()))); }
    }
}
