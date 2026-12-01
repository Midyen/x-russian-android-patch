package app.xrussian.translator;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Post-only bridges. Obfuscated app types are resolved and injected at patch time. */
public final class TranslationHooks {
    private TranslationHooks() { }
    private static final Object LOCK = new Object();
    private static volatile Context applicationContext;
    private static final LinkedHashMap<String, Entry> byId = new LinkedHashMap<>();
    private static final LinkedHashMap<String, List<Entry>> byText = new LinkedHashMap<>();
    private static final IdentityHashMap<Object, List<Entry>> byNote = new IdentityHashMap<>();
    private static final class MainHandler { static final Handler INSTANCE = new Handler(Looper.getMainLooper()); }
    private static Handler main() { return MainHandler.INSTANCE; }
    private static boolean listening, updateQueued;
    private static long lastRevision = -1;
    private static String openedPostId;
    private static Object openedController;
    private static long openedPreparationToken;
    private static final LinkedHashSet<String> timelineOrder = new LinkedHashSet<>();
    private static final LinkedHashMap<String, Entry> orderedPending = new LinkedHashMap<>();
    private static boolean drainingOrdered, orderedDrainScheduled, orderedDirty;
    public static final class SourceFields {
        public String id, raw, legacy, language, alias;
        public Object entities, note;
        public int start, end;
        public boolean isLong, full;
        public List<?> urls;
    }
    /** One canonical identity can have several native timeline/detail representations. */
    static final class SourceBinding {
        SourceFields fields;
        final List<NativeAlias> aliases = new ArrayList<>();
        final List<Object> notes = new ArrayList<>();
        private final IdentityHashMap<Object, Boolean> expansions = new IdentityHashMap<>();
        SourceBinding(SourceFields fields) { update(fields); }
        void update(SourceFields incoming) {
            if (fields != null && !java.util.Objects.equals(fields.id, incoming.id)) throw new IllegalArgumentException("Canonical identity changed");
            boolean retainFull = fields != null && fields.full && fields.isLong && !(incoming.full && incoming.isLong);
            if (!retainFull) {
                if (fields != null && fields.full && incoming.full && fields.isLong == incoming.isLong && !java.util.Objects.equals(fields.raw, incoming.raw)) {
                    aliases.clear(); notes.clear();
                }
                if (fields == null || !java.util.Objects.equals(fields.raw, incoming.raw) || fields.entities != incoming.entities || fields.note != incoming.note) expansions.clear();
                fields = incoming;
            }
            addAlias(incoming.raw, incoming.entities); addAlias(incoming.legacy, incoming.entities); addAlias(incoming.alias, incoming.entities);
            if (incoming.note != null && !containsIdentity(notes, incoming.note)) {
                notes.add(incoming.note); if (notes.size() > 8) notes.remove(0);
            }
        }
        void addAlias(String text, Object entities) {
            if (text == null || text.isEmpty()) return;
            for (NativeAlias alias : aliases) if (alias.text.equals(text) && alias.entities == entities) return;
            aliases.add(new NativeAlias(text, entities)); if (aliases.size() > 12) aliases.remove(0);
        }
        boolean matches(String text, Object entities) {
            if (fields.entities == entities && (java.util.Objects.equals(fields.raw, text) || java.util.Objects.equals(fields.legacy, text) || java.util.Objects.equals(fields.alias, text))) return true;
            for (NativeAlias alias : aliases) if (alias.text.equals(text) && alias.entities == entities) return true;
            return false;
        }
        boolean requestExpansion(Object callback) {
            if (fields.full || callback == null || expansions.containsKey(callback) || expansions.size() >= 4) return false;
            expansions.put(callback, Boolean.TRUE); return true;
        }
    }
    static final class NativeAlias {
        final String text; final Object entities;
        NativeAlias(String text, Object entities) { this.text = text; this.entities = entities; }
    }
    private static boolean containsIdentity(List<?> values, Object value) { for (Object row : values) if (row == value) return true; return false; }
    public static final class DisplayPlan {
        public final String original, translation;
        public final Object range, entities;
        DisplayPlan(SourceFields fields, String translation) {
            original = fields.raw; entities = fields.entities;
            range = makeRange(fields.start, fields.end);
            this.translation = translation;
        }
    }
    private static final class Entry {
        final SourceBinding source;
        TranslationSource.Post post;
        final Object state = createState();
        long requestedRevision = -1, observedAt, sourceDeadline;
        boolean timelineKnown, sourceExpired;
        long signal;
        String published = "";
        final LinkedHashSet<String> indexedTexts = new LinkedHashSet<>();
        final List<Object> indexedNotes = new ArrayList<>();
        Entry(SourceFields fields, TranslationSource.Post post) { this.source = new SourceBinding(fields); this.post = post; }
    }

    /** Captures the host application context without starting translation work. */
    public static void initialize(Context context) {
        if (context == null || applicationContext != null) return;
        Context application = context.getApplicationContext();
        if (application != null) applicationContext = application;
    }

    private static TranslationEngine engine() {
        Context context = applicationContext;
        if (context == null) return null;
        TranslationEngine engine = TranslationEngine.init(context);
        synchronized (LOCK) {
            if (!listening) {
                listening = true;
                engine.addListener(state -> {
                    synchronized (LOCK) { if (updateQueued) return; updateQueued = true; }
                    main().postDelayed(() -> publish(state.revision), 100);
                });
            }
        }
        return engine;
    }
    private static void publish(long ignored) {
        TranslationEngine engine = engine();
        if (engine == null) return;
        List<Entry> snapshot;
        synchronized (LOCK) { updateQueued = false; snapshot = new ArrayList<>(byId.values()); }
        long revision = engine.getRevision(); boolean changed = revision != lastRevision;
        lastRevision = revision;
        for (Entry entry : snapshot) {
            if (changed) {
                entry.requestedRevision = -1; entry.published = ""; signal(entry);
                if (entry.source.fields.full && isOpened(entry) && engine.isEnabled()) request(entry, engine);
            }
            // A mounted post can stay unchanged through a long rate-limit/login delay.
            // The bounded index, rather than its last render time, controls lifetime.
            TranslationEngine.Result cached = engine.cached(entry.post.text);
            String value = cached != null && !cached.skipped ? cached.text : "";
            if (!value.equals(entry.published)) { entry.published = value; signal(entry); }
        }
        if (changed) synchronized (LOCK) {
            orderedPending.clear();
            for (String id : timelineOrder) { Entry entry = byId.get(id); if (entry != null) stageOrdered(entry); }
        }
        drainOrdered();
    }
    private static boolean isOpened(Entry entry) { synchronized (LOCK) { return entry.source.fields.id.equals(openedPostId); } }
    /** The real native ready snapshot supplies row order before its LazyList consumes it. */
    public static void onTimelinePublished(Object snapshot) {
        try {
            List<?> items = timelineItems(snapshot); if (items == null) return;
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            collectTimeline(items, ids, new IdentityHashMap<>(), 0);
            synchronized (LOCK) {
                LinkedHashSet<String> latestOrder = new LinkedHashSet<>(ids);
                latestOrder.addAll(timelineOrder); timelineOrder.clear(); timelineOrder.addAll(latestOrder);
                for (String id : ids) {
                    Entry entry = byId.get(id); if (entry == null) continue;
                    entry.timelineKnown = true; stageOrdered(entry);
                }
                LinkedHashMap<String, Entry> pendingOrder = new LinkedHashMap<>();
                for (String id : timelineOrder) { Entry entry = orderedPending.get(id); if (entry != null) pendingOrder.put(id, entry); }
                pendingOrder.putAll(orderedPending); orderedPending.clear(); orderedPending.putAll(pendingOrder);
            }
            drainOrdered();
        } catch (RuntimeException | LinkageError ignored) { }
    }
    private static void collectTimeline(List<?> items, LinkedHashSet<String> ids, IdentityHashMap<Object, Boolean> visited, int depth) {
        if (depth >= 16) return;
        for (Object row : items) {
            if (ids.size() >= 2500 || visited.size() >= 10000) return;
            if (row == null || visited.put(row, Boolean.TRUE) != null) continue;
            Object item = timelineItem(row);
            List<?> children = timelineChildren(item);
            if (children != null) { collectTimeline(children, ids, visited, depth + 1); continue; }
            Object result = timelinePostResult(item);
            for (int quote = 0; result != null && quote < 8; quote++) {
                String id = postResultId(result); if (id != null) ids.add(id);
                if (visited.put(result, Boolean.TRUE) != null) break;
                result = quotedPostResult(result);
            }
        }
    }
    /** All following bridges are resolved from stable native model labels, without reflection. */
    public static List<?> timelineItems(Object snapshot) { return null; }
    public static Object timelineItem(Object row) { return row; }
    public static List<?> timelineChildren(Object row) { return null; }
    public static Object timelinePostResult(Object row) { return null; }
    public static String postResultId(Object result) { return null; }
    public static Object quotedPostResult(Object result) { return null; }
    private static void stageOrdered(Entry entry) {
        if (entry.requestedRevision >= 0 || orderedPending.containsKey(entry.source.fields.id) || (!entry.source.fields.full && entry.sourceExpired)) return;
        entry.sourceDeadline = System.nanoTime() + 15_000_000_000L;
        orderedPending.put(entry.source.fields.id, entry); orderedDirty = true;
    }
    private static void drainOrdered() {
        TranslationEngine engine = engine();
        if (engine == null || !ensureOpenedPreparation(engine) || !engine.isEnabled()) return;
        List<Entry> ready = new ArrayList<>(); List<TranslationSource.Post> sources = new ArrayList<>(); List<String> nativeOrder = new ArrayList<>();
        long revision = engine.getRevision();
        synchronized (LOCK) {
            if (drainingOrdered) return; drainingOrdered = true; orderedDirty = false;
            for (String id : timelineOrder) { Entry entry = byId.get(id); if (entry != null) nativeOrder.add(entry.post.text); }
            while (!orderedPending.isEmpty()) {
                Entry entry = orderedPending.values().iterator().next();
                if (entry.requestedRevision == revision) { orderedPending.remove(entry.source.fields.id); continue; }
                if (!entry.source.fields.full) {
                    long remaining = entry.sourceDeadline - System.nanoTime();
                    if (remaining > 0) {
                        if (!orderedDrainScheduled) {
                            orderedDrainScheduled = true;
                            main().postDelayed(() -> { synchronized (LOCK) { orderedDrainScheduled = false; } drainOrdered(); }, Math.max(1, remaining / 1_000_000L + 1));
                        }
                        break;
                    }
                    // X has not supplied a full note. Keep the original intact and allow later
                    // loaded posts through; its subsequent full-source event stages it again.
                    entry.sourceExpired = true; orderedPending.remove(entry.source.fields.id); continue;
                }
                orderedPending.remove(entry.source.fields.id); entry.requestedRevision = revision;
                ready.add(entry); sources.add(entry.post);
            }
        }
        try {
            List<CompletableFuture<TranslationEngine.Result>> futures = engine.translateBatch(sources, nativeOrder);
            for (int i = 0; i < futures.size(); i++) watchRequest(ready.get(i), engine, revision, sources.get(i).text, futures.get(i));
        } finally { synchronized (LOCK) { drainingOrdered = false; if (orderedDirty) main().post(TranslationHooks::drainOrdered); } }
    }
    /** Keep an incomplete opened post's bounded reservation across provider/auth revisions. */
    private static boolean ensureOpenedPreparation(TranslationEngine engine) {
        String id; Object controller; Entry selected; long previousToken; boolean complete;
        synchronized (LOCK) { id = openedPostId; controller = openedController; selected = byId.get(id); previousToken = openedPreparationToken; complete = selected != null && selected.source.fields.full; }
        if (id == null) return true;
        if (!engine.isConfiguredEnabled() || complete) {
            engine.finishDetailPreparation(previousToken); return true;
        }
        long token = engine.ensureDetailPreparation(previousToken);
        boolean matches, closed, full;
        synchronized (LOCK) {
            matches = id.equals(openedPostId) && controller == openedController;
            closed = openedPostId == null;
            selected = byId.get(openedPostId); full = selected != null && selected.source.fields.full;
            if (matches && token >= openedPreparationToken) openedPreparationToken = token;
        }
        if (closed || (matches && full)) engine.finishDetailPreparation(token);
        if (!matches && !closed) { main().post(TranslationHooks::drainOrdered); return false; }
        return true;
    }
    /** Called after native receiver initialization, before its conversation prefetch. */
    public static void onOpenedPost(Object controller, Object route) { onOpenedPostId(controller, openedPostId(route)); }
    /** Bound to the resolved native PostDetailArgs identifier accessor at patch time. */
    public static long openedPostId(Object route) { return 0; }
    public static void onOpenedPostId(long id) { onOpenedPostId(null, id); }
    public static void onOpenedPostId(Object controller, long id) {
        if (id <= 0) return;
        try {
            TranslationEngine engine = engine();
            if (engine == null) return;
            Entry previous, selected; long token = engine.beginDetailPreparation();
            synchronized (LOCK) {
                previous = byId.get(openedPostId); openedPostId = Long.toString(id); openedController = controller;
                selected = byId.get(openedPostId);
                openedPreparationToken = token;
            }
            if (previous != null && previous != selected) engine.setPostPriority(previous.post.text, false);
            if (selected != null) {
                engine.setPostPriority(selected.post.text, true);
                if (selected.source.fields.full) { request(selected, engine); engine.finishDetailPreparation(token); }
            }
            if (!engine.isConfiguredEnabled()) engine.finishDetailPreparation(token);
        } catch (RuntimeException | LinkageError ignored) { }
    }
    /** The verified native destroy callback releases only its own controller's reservation. */
    public static void onClosedPost(Object controller) {
        try {
            TranslationEngine engine = engine();
            if (engine == null) return;
            Entry previous; long token;
            synchronized (LOCK) {
                if (controller != openedController) return;
                previous = byId.get(openedPostId); token = openedPreparationToken;
                openedPostId = null; openedController = null;
            }
            if (previous != null) engine.setPostPriority(previous.post.text, false);
            engine.finishDetailPreparation(token); drainOrdered();
        } catch (RuntimeException | LinkageError ignored) { }
    }
    /** Called only after a canonical-post constructor has initialized all fields. */
    public static void onCanonical(Object model) {
        try {
            if (applicationContext == null) return;
            SourceFields fields = project(model);
            if (fields == null || fields.id == null || fields.raw == null || fields.entities == null || fields.raw.length() > TranslationSource.MAX_TEXT) return;
            int count = fields.raw.codePointCount(0, fields.raw.length());
            if (fields.start < 0 || fields.end < fields.start || fields.end > count) { fields.start = 0; fields.end = count; }
            List<String> media = new ArrayList<>();
            if (fields.urls != null) for (Object url : fields.urls) {
                if (media.size() >= 128) break;
                String raw = urlValue(url), expanded = urlExpanded(url);
                try {
                    URI destination = new URI(expanded);
                    if (destination.getHost() != null && destination.getHost().matches("(?i)(?:(?:www|mobile|m)\\.)?(?:x|twitter)\\.com")
                        && destination.getPath().matches("/[^/]+/status/" + java.util.regex.Pattern.quote(fields.id) + "/(?:photo|video)/\\d+/?")) media.add(raw);
                } catch (Exception ignored) { }
            }
            Entry entry;
            synchronized (LOCK) {
                entry = byId.get(fields.id);
                if (entry != null) entry.source.update(fields);
                SourceFields effective = entry == null ? fields : entry.source.fields;
                TranslationSource.Post post = TranslationSource.fromFields(effective.id, effective.raw, effective.language, effective.full && effective.isLong,
                    new int[]{effective.start, effective.end}, media);
                if (post == null) return;
                if (entry == null) { entry = new Entry(fields, post); byId.put(fields.id, entry); }
                else {
                    unindex(entry);
                    if (!entry.post.text.equals(post.text) || !java.util.Objects.equals(entry.post.language, post.language)) entry.requestedRevision = -1;
                    entry.post = post;
                }
                indexAll(entry);
                while (byId.size() > 2500) {
                    String firstId = byId.keySet().iterator().next(); Entry first = byId.remove(firstId); unindex(first);
                    timelineOrder.remove(firstId); orderedPending.remove(firstId);
                }
            }
            TranslationEngine engine = engine();
            if (entry.source.fields.full) {
                entry.sourceExpired = false;
                if (isOpened(entry)) request(entry, engine);
                else synchronized (LOCK) { if (entry.timelineKnown) stageOrdered(entry); }
                long token; synchronized (LOCK) { token = entry.source.fields.id.equals(openedPostId) ? openedPreparationToken : -1; }
                if (token >= 0) engine.finishDetailPreparation(token);
            }
            drainOrdered();
            Entry changed = entry; main().post(() -> signal(changed));
        } catch (RuntimeException | LinkageError ignored) {
            // An unexpected runtime model leaves X's original display intact; no guessed translation is sent.
        }
    }
    private static void index(String text, Entry entry) {
        if (text == null || text.isEmpty()) return;
        List<Entry> rows = byText.computeIfAbsent(text, key -> new ArrayList<>());
        if (!rows.contains(entry)) rows.add(entry);
        entry.indexedTexts.add(text);
    }
    private static void indexAll(Entry entry) {
        SourceFields fields = entry.source.fields;
        index(fields.raw, entry); index(fields.legacy, entry); index(fields.alias, entry);
        for (NativeAlias alias : entry.source.aliases) index(alias.text, entry);
        indexNote(fields.note, entry);
        for (Object note : entry.source.notes) indexNote(note, entry);
    }
    private static void indexNote(Object note, Entry entry) {
        if (note == null || containsIdentity(entry.indexedNotes, note)) return;
        List<Entry> rows = byNote.computeIfAbsent(note, key -> new ArrayList<>());
        if (!rows.contains(entry)) rows.add(entry);
        entry.indexedNotes.add(note);
    }
    private static void unindex(Entry entry) {
        for (String text : entry.indexedTexts) {
            List<Entry> rows = byText.get(text); if (rows != null) { rows.remove(entry); if (rows.isEmpty()) byText.remove(text); }
        }
        entry.indexedTexts.clear();
        for (Object note : entry.indexedNotes) {
            List<Entry> rows = byNote.get(note); if (rows != null) { rows.remove(entry); if (rows.isEmpty()) byNote.remove(note); }
        }
        entry.indexedNotes.clear();
    }
    /** Called from the native post-text composable, inside its caller's composition scope. */
    public static DisplayPlan beforeDisplay(String text, Object entities, Object expand) {
        try { return displayPlan(text, entities, expand); }
        catch (RuntimeException | LinkageError ignored) { return null; }
    }

    private static DisplayPlan displayPlan(String text, Object entities, Object expand) {
        TranslationEngine engine = engine();
        if (engine == null || !engine.isEnabled()) return null;
        Entry selected = null;
        synchronized (LOCK) {
            List<Entry> rows = byText.get(text); if (rows == null) return null;
            for (Entry row : rows) if (row.source.matches(text, entities)) { if (selected != null && selected != row) return null; selected = row; }
            if (selected == null && rows.size() == 1) selected = rows.get(0);
            if (selected == null && !rows.isEmpty()) {
                Entry first = rows.get(0); boolean same = true;
                for (Entry row : rows) if (!row.post.text.equals(first.post.text) || !java.util.Objects.equals(row.post.language, first.post.language)) { same = false; break; }
                if (same) selected = first;
            }
        }
        if (selected == null) return null;
        selected.observedAt = System.currentTimeMillis();
        readState(selected.state); // Snapshot observation makes a completed background translation recompose this post.
        SourceFields fields;
        synchronized (LOCK) { fields = selected.source.fields; }
        if (!fields.full) {
            boolean expandOnce; synchronized (LOCK) { expandOnce = selected.source.requestExpansion(expand); }
            if (expandOnce) {
                Entry pending = selected; Object action = expand;
                main().post(() -> {
                    if (!engine.isEnabled()) return;
                    synchronized (LOCK) { if (pending.source.fields != fields || pending.source.fields.full) return; }
                    try { invokeExpand(action); } catch (RuntimeException | LinkageError ignored) { }
                });
            }
            return null;
        }
        if (isOpened(selected)) request(selected, engine);
        else {
            // Non-timeline surfaces still translate deterministically when actually rendered.
            synchronized (LOCK) { selected.timelineKnown = true; timelineOrder.add(selected.source.fields.id); stageOrdered(selected); }
            drainOrdered();
        }
        TranslationEngine.Result result = engine.cached(selected.post.text);
        String translated = result == null || result.skipped ? "" : result.text;
        return new DisplayPlan(fields, translated);
    }
    /** The shared native note capability is observed in the parent composition too. */
    public static boolean nativeExpandable(Object note, boolean nativeValue) {
        try { return shouldExpandNatively(note, nativeValue); }
        catch (RuntimeException | LinkageError ignored) { return nativeValue; }
    }

    private static boolean shouldExpandNatively(Object note, boolean nativeValue) {
        if (!nativeValue) return false;
        Entry selected;
        synchronized (LOCK) {
            List<Entry> rows = byNote.get(note);
            if (rows == null || rows.size() != 1) return nativeValue;
            selected = rows.get(0);
        }
        readState(selected.state);
        TranslationEngine engine = engine();
        if (engine == null || !engine.isEnabled()) return nativeValue;
        synchronized (LOCK) { return !selected.source.fields.full; }
    }
    private static void request(Entry entry, TranslationEngine engine) {
        long revision = engine.getRevision();
        final String requestedText, requestedLanguage;
        final int priority; final boolean alreadyRequested;
        synchronized (LOCK) {
            priority = entry.source.fields.id.equals(openedPostId) ? 1 : 0;
            alreadyRequested = entry.requestedRevision == revision;
            if (alreadyRequested && priority == 0) return;
            entry.requestedRevision = revision;
            requestedText = entry.post.text; requestedLanguage = entry.post.language;
        }
        if (alreadyRequested) { engine.setPostPriority(requestedText, true); return; }
        watchRequest(entry, engine, revision, requestedText, engine.translate(requestedText, requestedLanguage, priority));
    }
    private static void watchRequest(Entry entry, TranslationEngine engine, long revision, String requestedText, CompletableFuture<TranslationEngine.Result> future) {
        future.whenComplete((result, failure) -> {
            synchronized (LOCK) {
                if (entry.requestedRevision != revision || !entry.post.text.equals(requestedText)) return;
            }
            if (failure != null) return;
            main().post(() -> {
                if (engine.getRevision() != revision || !engine.isEnabled()) return;
                synchronized (LOCK) {
                    if (entry.requestedRevision != revision || !entry.post.text.equals(requestedText)) return;
                    entry.published = result.skipped ? "" : result.text;
                    signal(entry);
                }
            });
        });
    }
    private static void signal(Entry entry) { writeState(entry.state, Long.toString(++entry.signal)); }
    public static int explicitExpansionDefaults(int defaults, int cleared) { return defaults & ~cleared; }
    /** Merge loaded full-note text without guessing reply-prefix offsets. */
    public static void fullNote(SourceFields fields, String text, Object entities, List<?> urls) {
        if (text == null || text.isEmpty() || text.length() > TranslationSource.MAX_TEXT) return;
        int start = 0;
        if (fields.raw != null && fields.start > 0 && fields.start <= fields.raw.codePointCount(0, fields.raw.length())) {
            String prefix = fields.raw.substring(0, fields.raw.offsetByCodePoints(0, fields.start));
            if (text.startsWith(prefix)) start = fields.start;
        }
        fields.raw = text; fields.entities = entities; fields.urls = urls; fields.start = start;
        fields.end = text.codePointCount(0, text.length()); fields.full = true; fields.isLong = true;
    }
    /** Its interface and method name are bound to the target Compose contract at patch time. */
    public static final class EqualityPolicy {
        public boolean equivalent(Object left, Object right) { return java.util.Objects.equals(left, right); }
    }
    public static void indexAdjusted(String id, String text, Object entities) {
        if (id == null || text == null || text.length() > TranslationSource.MAX_TEXT) return;
        synchronized (LOCK) {
            Entry entry = byId.get(id); if (entry == null) return;
            unindex(entry); entry.source.addAlias(text, entities); indexAll(entry);
        }
    }
    // Required, directly typed bridges. The patch replaces every body, or fails before writing an APK.
    private static SourceFields project(Object canonical) { throw new IllegalStateException("Post projection was not installed"); }
    public static void bindAdjusted(Object contextual, Object adjusted) { throw new IllegalStateException("Adjusted-post bridge was not installed"); }
    private static String urlValue(Object entity) { throw new IllegalStateException("URL projection was not installed"); }
    private static String urlExpanded(Object entity) { throw new IllegalStateException("URL projection was not installed"); }
    private static Object createState() { throw new IllegalStateException("Compose state bridge was not installed"); }
    private static Object readState(Object state) { throw new IllegalStateException("Compose state bridge was not installed"); }
    private static void writeState(Object state, String text) { throw new IllegalStateException("Compose state bridge was not installed"); }
    private static Object makeRange(int start, int end) { throw new IllegalStateException("Text range bridge was not installed"); }
    public static Object fullRange(String text) { return makeRange(0, text.codePointCount(0, text.length())); }
    public static Object emptyEntities() { throw new IllegalStateException("Entity-list bridge was not installed"); }
    private static void invokeExpand(Object callback) { throw new IllegalStateException("Show More bridge was not installed"); }
}
