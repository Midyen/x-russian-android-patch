package app.xrussian.translator;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Private, excluded-from-backup source/cache/history files. One serial disk writer, no credentials. */
public final class TranslationStore {
    public static final int CACHE_ENTRIES = 100000, CACHE_BYTES = 50 * 1024 * 1024, HISTORY_LIMIT = 25;
    private static final int MAX_LINE = 2500000;
    private final File directory;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "xrt-store"); thread.setDaemon(true); return thread;
    });
    private final EnumMap<TranslationEngine.Provider, LinkedHashMap<String, Cached>> cache = new EnumMap<>(TranslationEngine.Provider.class);
    private final EnumMap<TranslationEngine.Provider, Integer> bytes = new EnumMap<>(TranslationEngine.Provider.class);
    private final EnumMap<TranslationEngine.Provider, Boolean> cacheLoaded = new EnumMap<>(TranslationEngine.Provider.class);
    private final EnumMap<TranslationEngine.Provider, Long> cacheRevision = new EnumMap<>(TranslationEngine.Provider.class);
    private final EnumMap<TranslationEngine.Provider, Long> cacheSavedRevision = new EnumMap<>(TranslationEngine.Provider.class);
    private final List<Entry> entries = new ArrayList<>();
    private final EnumMap<TranslationEngine.Provider, Entry> lastRequests = new EnumMap<>(TranslationEngine.Provider.class);
    private final EnumMap<TranslationEngine.Provider, RequestDiagnostic> lastFailures = new EnumMap<>(TranslationEngine.Provider.class);
    private final CompletableFuture<Settings> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> historyReady = new CompletableFuture<>();
    private boolean historyLoaded, saveQueued, cacheSaveQueued, storageError;
    private long sequence;

    public static final class Settings {
        public final TranslationEngine.Provider provider; public final boolean enabled;
        Settings(TranslationEngine.Provider provider, boolean enabled) { this.provider = provider; this.enabled = enabled; }
    }
    public static final class Entry {
        public final String id, original, translation, provider;
        public final boolean fromCache;
        public final long observedAt;
        public final TranslationEngine.Evidence evidence;
        Entry(String id, String original, TranslationEngine.Result result, long observedAt) {
            this.id = id; this.original = original; translation = result.text; provider = result.provider;
            fromCache = result.fromCache; this.observedAt = observedAt; evidence = result.evidence;
        }
        public JSONObject toJson() {
            JSONObject value = new JSONObject();
            try { value.put("id", id).put("original", original).put("translation", translation).put("provider", provider)
                .put("fromCache", fromCache).put("observedAt", observedAt).put("evidence", evidence == null ? JSONObject.NULL : evidence.toJson()); }
            catch (Exception ignored) {} return value;
        }
    }
    private static final class Cached {
        final TranslationEngine.Result result; final int bytes;
        Cached(String original, TranslationEngine.Result result) {
            this.result = result; bytes = cacheRow(original, result).toString().getBytes(StandardCharsets.UTF_8).length + 1;
        }
    }
    // Keep the installed translator's app-private history and settings on in-place updates.
    public TranslationStore(Context context) { this(new File(context.getApplicationContext().getNoBackupFilesDir(), "piko-xrt-v1")); }
    /** File-based entry point is also used by isolated JVM tests; never points at an app/user profile. */
    public TranslationStore(File directory) {
        this.directory = directory;
        for (TranslationEngine.Provider provider : TranslationEngine.Provider.values()) {
            cache.put(provider, new LinkedHashMap<String, Cached>(16, .75f, true)); bytes.put(provider, 32); cacheLoaded.put(provider, false);
            cacheRevision.put(provider, 0L); cacheSavedRevision.put(provider, 0L);
        }
        io.execute(() -> {
            try {
                if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Private storage unavailable");
                Settings settings = new Settings(TranslationEngine.Provider.GOOGLE, true);
                File file = new File(directory, "settings.jsonl");
                if (file.exists()) {
                    List<String> lines = readLines(file, 1024, 1);
                    if (lines.isEmpty()) throw new IOException("Settings unavailable");
                    JSONObject value = new JSONObject(lines.get(0));
                    String provider = value.optString("provider", "");
                    TranslationEngine.Provider selected = TranslationEngine.Provider.fromWire(provider);
                    if (selected == null) throw new IOException("Settings unavailable");
                    settings = new Settings(selected, value.optBoolean("enabled", true));
                }
                ready.complete(settings);
            } catch (Exception failure) { synchronized (this) { storageError = true; } ready.completeExceptionally(new IOException("Settings unavailable")); }
            for (TranslationEngine.Provider provider : TranslationEngine.Provider.values()) loadCache(provider);
            loadLastRequests();
            loadLastFailures();
            loadHistory();
        });
    }
    public CompletableFuture<Settings> ready() { return ready; }
    public synchronized boolean hasStorageError() { return storageError; }
    public CompletableFuture<Boolean> saveSettings(TranslationEngine.Provider provider, boolean enabled) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        io.execute(() -> {
            try {
                JSONObject value = new JSONObject().put("v", 1).put("provider", provider.wireName).put("enabled", enabled);
                writeLines(new File(directory, "settings.jsonl"), java.util.Collections.singletonList(value.toString())); result.complete(true);
            } catch (Exception failure) { synchronized (this) { storageError = true; } result.complete(false); }
        }); return result;
    }
    public synchronized TranslationEngine.Result cached(TranslationEngine.Provider provider, String text) {
        Cached value = cache.get(provider).get(text); if (value == null) return null;
        return value.result.asCache();
    }
    public synchronized void put(TranslationEngine.Provider provider, String original, TranslationEngine.Result result) {
        LinkedHashMap<String, Cached> values = cache.get(provider);
        Cached previous = values.remove(original); if (previous != null) bytes.put(provider, bytes.get(provider) - previous.bytes);
        Cached fresh = new Cached(original, result);
        if (fresh.bytes <= CACHE_BYTES - 32) { values.put(original, fresh); bytes.put(provider, bytes.get(provider) + fresh.bytes); }
        trim(provider); cacheRevision.put(provider, cacheRevision.get(provider) + 1); scheduleCacheSave();
    }
    private void trim(TranslationEngine.Provider provider) {
        LinkedHashMap<String, Cached> values = cache.get(provider);
        while (values.size() > CACHE_ENTRIES || bytes.get(provider) > CACHE_BYTES) {
            String first = values.keySet().iterator().next(); bytes.put(provider, bytes.get(provider) - values.remove(first).bytes);
        }
    }
    public synchronized void record(String original, TranslationEngine.Result result) {
        if (!result.fromCache && result.evidence != null && result.evidence.verified) {
            TranslationEngine.Provider chosen = TranslationEngine.Provider.fromWire(result.provider);
            lastRequests.put(chosen, new Entry("request-" + result.evidence.completedAt, original, result, System.currentTimeMillis()));
            scheduleSave();
        }
        if (result.skipped || result.text == null || result.text.trim().isEmpty()) return;
        String id = null;
        for (int index = entries.size() - 1; index >= 0; index--) {
            Entry previous = entries.get(index);
            if (previous.provider.equals(result.provider) && previous.original.equals(original)) { id = previous.id; entries.remove(index); }
        }
        long now = System.currentTimeMillis();
        if (id == null) {
            do { id = now + "-" + (++sequence); } while (hasId(id));
        }
        entries.add(0, new Entry(id, original, result, now));
        while (entries.size() > HISTORY_LIMIT) entries.remove(entries.size() - 1);
        scheduleSave();
    }
    private boolean hasId(String id) { for (Entry entry : entries) if (id.equals(entry.id)) return true; return false; }
    public CompletableFuture<List<Entry>> history() {
        return historyReady.handle((ignored, failure) -> { synchronized (this) { return new ArrayList<>(entries); } });
    }
    public CompletableFuture<Boolean> clearHistory() {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        io.execute(() -> {
            List<Entry> removed;
            synchronized (this) { removed = new ArrayList<>(entries); }
            try {
                writeLines(new File(directory, "history.jsonl"), java.util.Collections.singletonList("{\"v\":1}"));
                synchronized (this) { entries.removeAll(removed); historyLoaded = true; scheduleSave(); }
                result.complete(true);
            }
            catch (Exception failure) { synchronized (this) { storageError = true; } result.complete(false); }
        }); return result;
    }
    public synchronized Entry lastRequest(TranslationEngine.Provider provider) { return lastRequests.get(provider); }
    public synchronized RequestDiagnostic lastFailure(TranslationEngine.Provider provider) { return lastFailures.get(provider); }
    public synchronized void recordFailure(RequestDiagnostic diagnostic) {
        if (diagnostic == null) return;
        TranslationEngine.Provider chosen = TranslationEngine.Provider.fromWire(diagnostic.provider);
        if (chosen == null) return;
        RequestDiagnostic previous = lastFailures.get(chosen);
        if (previous == null || previous.observedAt <= diagnostic.observedAt) {
            lastFailures.put(chosen, diagnostic); scheduleSave();
        }
    }
    private void loadLastFailures() {
        File file = new File(directory, "last-errors.jsonl");
        try {
            List<String> lines = readLines(file, 16 * 1024, 4); validateHeader(file, lines);
            for (int index = 1; index < lines.size(); index++) recordFailure(RequestDiagnostic.read(new JSONObject(lines.get(index))));
        } catch (Exception failure) { preserveBroken(file); synchronized (this) { storageError = true; } }
    }
    private void loadLastRequests() {
        try {
            List<String> lines = readLines(new File(directory, "last-requests.jsonl"), 4L * 1024 * 1024, 4);
            validateHeader(new File(directory, "last-requests.jsonl"), lines);
            for (int index = 1; index < lines.size(); index++) {
                JSONObject row = new JSONObject(lines.get(index)); String provider = row.optString("provider");
                TranslationEngine.Evidence evidence = TranslationEngine.Evidence.read(row.optJSONObject("evidence"), provider);
                String original = row.optString("original", ""), translation = row.optString("translation", "");
                if (evidence == null || row.optBoolean("fromCache") || original.length() > TranslationSource.MAX_TEXT || translation.length() > 300000) continue;
                TranslationEngine.Provider chosen = TranslationEngine.Provider.fromWire(provider);
                Entry stored = new Entry(row.optString("id"), original, new TranslationEngine.Result(translation, "", false, provider, false, evidence), row.optLong("observedAt"));
                synchronized (this) {
                    Entry fresh = lastRequests.get(chosen);
                    if (fresh == null || fresh.evidence.completedAt < evidence.completedAt) lastRequests.put(chosen, stored);
                }
            }
        } catch (Exception failure) { preserveBroken(new File(directory, "last-requests.jsonl")); synchronized (this) { storageError = true; } }
    }
    private synchronized void scheduleSave() {
        if (saveQueued) return; saveQueued = true;
        io.schedule(() -> { synchronized (this) { saveQueued = false; } saveAll(false); }, 500, TimeUnit.MILLISECONDS);
    }
    private synchronized void scheduleCacheSave() {
        if (cacheSaveQueued) return; cacheSaveQueued = true;
        // Large snapshots are coalesced independently of the tiny history/status files.
        io.schedule(() -> { synchronized (this) { cacheSaveQueued = false; } saveAll(true); }, 10, TimeUnit.SECONDS);
    }
    /** Serial barrier used for explicit persistence and focused restart tests. */
    public CompletableFuture<Boolean> flush() {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        io.execute(() -> result.complete(saveAll(true))); return result;
    }
    private boolean saveAll(boolean includeCache) {
        boolean success = true;
        if (includeCache)
        for (TranslationEngine.Provider provider : TranslationEngine.Provider.values()) {
            LinkedHashMap<String, Cached> snapshot;
            long snapshotRevision;
            synchronized (this) {
                snapshotRevision = cacheRevision.get(provider);
                if (!cacheLoaded.get(provider) || snapshotRevision == cacheSavedRevision.get(provider)) continue;
                // Copy references only. Serializing a 50 MiB snapshot while holding the
                // store monitor would block every translation completion/cache lookup.
                snapshot = new LinkedHashMap<>(cache.get(provider));
            }
            try {
                writeCache(cacheFile(provider), snapshot);
                synchronized (this) { cacheSavedRevision.put(provider, snapshotRevision); }
            } catch (Exception failure) { success = false; }
        }
        List<Entry> history;
        synchronized (this) { history = historyLoaded ? new ArrayList<>(entries) : null; }
        if (history != null) {
            // Serialize one full entry at a time.
            List<String> rows = new ArrayList<>(); rows.add("{\"v\":1}");
            for (Entry entry : history) rows.add(entry.toJson().toString());
            try { writeLines(new File(directory, "history.jsonl"), rows); } catch (Exception failure) { success = false; }
        }
        List<String> lastRows = new ArrayList<>(); lastRows.add("{\"v\":1}");
        synchronized (this) { for (Entry entry : lastRequests.values()) lastRows.add(entry.toJson().toString()); }
        try { writeLines(new File(directory, "last-requests.jsonl"), lastRows); } catch (Exception failure) { success = false; }
        List<String> failureRows = new ArrayList<>(); failureRows.add("{\"v\":1}");
        synchronized (this) { for (RequestDiagnostic failure : lastFailures.values()) failureRows.add(failure.toJson().toString()); }
        try { writeLines(new File(directory, "last-errors.jsonl"), failureRows); } catch (Exception failure) { success = false; }
        synchronized (this) { storageError = !success; } return success;
    }
    private File cacheFile(TranslationEngine.Provider provider) {
        String profile = provider == TranslationEngine.Provider.CHATGPT ? "chatgpt-luna-low-standard-v1"
            : provider == TranslationEngine.Provider.CHATGPT_SPEED ? "chatgpt-luna-low-priority-v1" : provider.wireName;
        return new File(directory, "cache-" + profile + ".jsonl");
    }
    private void loadCache(TranslationEngine.Provider provider) {
        File file = cacheFile(provider);
        if (!file.exists() && provider == TranslationEngine.Provider.CHATGPT) {
            File legacy = new File(directory, "cache-chatgpt.jsonl");
            if (legacy.exists()) file = legacy;
        }
        try {
            LinkedHashMap<String, Cached> stored = new LinkedHashMap<>();
            if (file.exists()) {
              if (file.length() > CACHE_BYTES * 2L) throw new IOException("Private snapshot exceeds its bounds");
              try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file.toPath()), StandardCharsets.UTF_8))) {
                String header = reader.readLine();
                if (header == null || header.length() > MAX_LINE || new JSONObject(header).optInt("v", -1) != 1) throw new IOException("Private snapshot header is invalid");
                String line; int rows = 0;
                while ((line = reader.readLine()) != null) {
                if (line.length() > MAX_LINE || ++rows > CACHE_ENTRIES) throw new IOException("Private snapshot exceeds its bounds");
                JSONArray row = new JSONArray(line); String original = row.optString(0, null), translated = row.optString(1, null);
                if (original == null || original.length() > TranslationSource.MAX_TEXT || translated == null || translated.length() > 300000 || translated.trim().isEmpty()) continue;
                boolean skipped = row.optBoolean(3); if (skipped && !original.equals(translated)) continue;
                TranslationEngine.Evidence evidence = TranslationEngine.Evidence.read(row.optJSONObject(4), provider.wireName);
                if (!skipped && evidence == null) continue;
                if (!skipped && provider == TranslationEngine.Provider.CHATGPT && evidence.requestedServiceTier != null) continue;
                TranslationEngine.Result result = new TranslationEngine.Result(translated, row.optString(2, ""), skipped, provider.wireName, false, evidence);
                stored.put(original, new Cached(original, result));
                }
              }
            }
            synchronized (this) {
                LinkedHashMap<String, Cached> fresh = new LinkedHashMap<>(cache.get(provider)); cache.get(provider).clear(); bytes.put(provider, 32);
                for (Map.Entry<String, Cached> entry : stored.entrySet()) {
                    Cached value = entry.getValue(); if (value.bytes > CACHE_BYTES - 32) continue;
                    cache.get(provider).put(entry.getKey(), value); bytes.put(provider, bytes.get(provider) + value.bytes);
                }
                for (Map.Entry<String, Cached> entry : fresh.entrySet()) {
                    Cached previous = cache.get(provider).put(entry.getKey(), entry.getValue());
                    bytes.put(provider, bytes.get(provider) + entry.getValue().bytes - (previous == null ? 0 : previous.bytes));
                }
                trim(provider);
                cacheLoaded.put(provider, true);
            }
        } catch (Exception failure) {
            preserveBroken(file);
            synchronized (this) { storageError = true; cacheLoaded.put(provider, true); }
        }
    }
    private void loadHistory() {
        try {
            // The previous release saved 50 rows; migrate its newest 25 without
            // declaring a valid older snapshot corrupted.
            List<String> lines = readLines(new File(directory, "history.jsonl"), 128L * 1024 * 1024, 51);
            validateHeader(new File(directory, "history.jsonl"), lines);
            List<Entry> stored = new ArrayList<>();
            for (int index = 1; index < lines.size(); index++) {
                JSONObject row = new JSONObject(lines.get(index)); String provider = row.optString("provider");
                String original = row.optString("original", null), translated = row.optString("translation", null);
                if (TranslationEngine.Provider.fromWire(provider) == null || original == null || original.length() > TranslationSource.MAX_TEXT || translated == null || translated.length() > 300000 || translated.trim().isEmpty()) continue;
                TranslationEngine.Result result = new TranslationEngine.Result(translated, "", false, provider, row.optBoolean("fromCache"), TranslationEngine.Evidence.read(row.optJSONObject("evidence"), provider));
                stored.add(new Entry(row.optString("id", "saved-" + index), original, result, row.optLong("observedAt", 0)));
            }
            synchronized (this) {
                for (Entry old : stored) {
                    boolean exists = false;
                    for (Entry fresh : entries) if (fresh.provider.equals(old.provider) && fresh.original.equals(old.original)) { exists = true; break; }
                    if (!exists && entries.size() < HISTORY_LIMIT) entries.add(old);
                }
                historyLoaded = true;
            }
            historyReady.complete(null);
        } catch (Exception failure) {
            preserveBroken(new File(directory, "history.jsonl"));
            synchronized (this) { storageError = true; historyLoaded = true; }
            historyReady.completeExceptionally(new IOException("History unavailable"));
        }
    }
    private static void preserveBroken(File file) {
        try {
            File saved = new File(file.getParentFile(), file.getName() + ".broken");
            if (file.isFile() && !saved.exists()) Files.copy(file.toPath(), saved.toPath());
        } catch (Exception ignored) { }
    }
    private static JSONArray cacheRow(String original, TranslationEngine.Result result) {
        return new JSONArray().put(original).put(result.text).put(result.sourceLanguage).put(result.skipped).put(result.evidence == null ? JSONObject.NULL : result.evidence.toJson());
    }
    private static void validateHeader(File file, List<String> lines) throws Exception {
        if (file.exists() && (lines.isEmpty() || new JSONObject(lines.get(0)).optInt("v", -1) != 1))
            throw new IOException("Private snapshot header is invalid");
    }
    private static List<String> readLines(File file, long maxBytes, int maxRows) throws IOException {
        List<String> lines = new ArrayList<>(); if (!file.exists()) return lines;
        if (file.length() > maxBytes) throw new IOException("Private snapshot exceeds its bounds");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file.toPath()), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() > MAX_LINE || lines.size() >= maxRows) throw new IOException("Private snapshot exceeds its bounds");
                lines.add(line);
            }
        }
        return lines;
    }
    private static void writeLines(File file, List<String> lines) throws IOException {
        File temporary = new File(file.getParentFile(), file.getName() + ".pending");
        try {
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(temporary.toPath()), StandardCharsets.UTF_8))) {
                for (String line : lines) { writer.write(line); writer.newLine(); }
            }
            try { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        } finally { if (temporary.exists()) temporary.delete(); }
    }
    private static void writeCache(File file, LinkedHashMap<String, Cached> snapshot) throws IOException {
        File temporary = new File(file.getParentFile(), file.getName() + ".pending");
        try {
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(temporary.toPath()), StandardCharsets.UTF_8))) {
                writer.write("{\"v\":1}"); writer.newLine();
                for (Map.Entry<String, Cached> entry : snapshot.entrySet()) {
                    writer.write(cacheRow(entry.getKey(), entry.getValue().result).toString()); writer.newLine();
                }
            }
            try { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        } finally { if (temporary.exists()) temporary.delete(); }
    }
}
