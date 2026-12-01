package app.xrussian.translator;

import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Guards data loss, wrong-provider proofs, partial streams, OAuth forgery and stale results. */
public final class TranslationRegression {
    private static final String RESPONSE_PRIVATE = "private-response-fixture-DO-NOT-DISPLAY";
    private static final String QUOTA = "subscription_sharing_usage_limit_exceeded";
    private static int checks;
    private static void check(boolean condition, String label) { checks++; if (!condition) throw new AssertionError(label); }
    interface Throwing { void run() throws Exception; }
    private static void rejects(Throwing action, String label) throws Exception {
        try { action.run(); } catch (Exception expected) { checks++; return; } throw new AssertionError(label);
    }
    private static TranslationEngine.Evidence proof(String provider) {
        return new TranslationEngine.Evidence(provider, "google".equals(provider) ? TranslationEngine.GOOGLE_ENDPOINT : "https://api.openai.com/v1/responses",
            "google".equals(provider) ? "GET" : "POST", 200, "google".equals(provider) ? null : "gpt-6-luna", "google".equals(provider) ? null : "gpt-6-luna",
            "google".equals(provider) ? null : "low", "google".equals(provider) ? null : "low", "google".equals(provider) ? null : "resp_test", System.currentTimeMillis(), 12, 1, true,
            null, "google".equals(provider) ? null : "default");
    }
    public static void main(String[] args) throws Exception {
        productionClasses();
        hooksBeforeStartup();
        if (Arrays.asList(args).contains("--outage-only")) { networkRecovery(); System.out.println("PASS: " + checks + " recovery checks"); System.exit(0); }
        if (Arrays.asList(args).contains("--chunks-only")) { googleTransport(true); System.out.println("PASS: " + checks + " Google retry checks"); System.exit(0); }
        source(); bindings(); streams(); identity(); vault(); storage(); batchPreparationOrder(); nativePrependOrder(); nativeManualRetryOrder(); orderedQueue(); providerIsolation(); queue(); retryPriority(); googleOutageRecovery(); networkRecovery(); loopback(); googleTransport(false);
        System.out.println("PASS: " + checks + " regression checks"); System.exit(0);
    }
    private static void hooksBeforeStartup() {
        TranslationHooks.initialize(null);
        check(TranslationHooks.beforeDisplay("uninitialized", new Object(), null) == null,
                "A render before application startup uses the unmodified post");
        check(TranslationHooks.nativeExpandable(new Object(), true),
                "Note expansion before startup preserves the native decision");
        check(!TranslationHooks.nativeExpandable(new Object(), false),
                "Note expansion before startup preserves the native rejection");
        TranslationHooks.onCanonical(new Object());
        TranslationHooks.onTimelinePublished(new Object());
        TranslationHooks.onOpenedPostId(123);
        TranslationHooks.onClosedPost(null);
    }
    private static void productionClasses() throws Exception {
        String expected = System.getProperty("xrt.production.classPath");
        if (expected == null) return;
        Path production = Paths.get(expected).toRealPath();
        for (Class<?> actual : Arrays.asList(TranslationHooks.class, TranslationEngine.class, TranslationSource.class,
                TranslationStore.class, ChatGptProvider.class, OpenAiResponseReader.class, RequestDiagnostic.class))
            check(Paths.get(actual.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath().equals(production),
                    "Actual production release class is first: " + actual.getSimpleName());
    }
    private static void source() throws Exception {
        check(TranslationEngine.alreadyRussian("Привет, мир!", "ru"), "Russian skipped");
        check(!TranslationEngine.alreadyRussian("Доброго ранку", "uk"), "Ukrainian not mistaken for Russian");
        check(!TranslationEngine.alreadyRussian("Добро утро", "bg"), "Bulgarian not mistaken for Russian");
        check(!TranslationEngine.alreadyRussian("Something is happening", "ru"), "Wrong ru hint does not hide English");
        check(!TranslationEngine.alreadyRussian("日本語", "und"), "Unknown CJK translated");
        check(!TranslationEngine.alreadyRussian("я бачу її", "ru"), "Ukrainian characters override bad hint");
        check(TranslationEngine.alreadyRussian("Я говорил с John Smith", "ru"), "Authored names in Russian retained");
        check(!TranslationEngine.alreadyRussian("По-русски: this is a very long English phrase", "ru"), "Substantial foreign segment translated");
        check(TranslationEngine.alreadyRussian("🎉 https://example.org/en @alice #tag 123", "en"), "No prose skipped");
        String text = "😀".repeat(2000) + "\nlong final paragraph\n";
        List<String> parts = TranslationEngine.splitGoogle(text); check(String.join("", parts).equals(text), "Chunking loses no source");
        for (String part : parts) check(TranslationEngine.validUnicode(part), "No surrogate split");
        check(!TranslationEngine.validUnicode("bad\ud800"), "Malformed Unicode rejected");
        String media = "https://t.co/picture";
        check(TranslationSource.cleanMediaText("@alice Hello " + media, Arrays.asList(media)).equals("@alice Hello"), "Only proven media removed");
        check(TranslationSource.cleanMediaText("Read https://t.co/article", Arrays.asList(media)).contains("https://t.co/article"), "Article link preserved");
        check(TranslationSource.cleanMediaText("https://example.org?q=" + media, Arrays.asList(media)).contains(media), "Embedded authored URL preserved");
        TranslationSource.Post reply = TranslationSource.fromFields("101", "@hidden 😀hello " + media, "en", false, new int[]{8, 15}, Arrays.asList(media));
        check("😀hello".equals(reply.text), "Codepoint display range removes hidden recipient");
        TranslationSource.Post full = TranslationSource.fromFields("102", "full long body", "en", true, null, Collections.emptyList());
        check(TranslationSource.fromFields("102", "partial", "und", false, null, Collections.emptyList()).text.equals(full.text), "Partial legacy never overwrites full note");
        TranslationEngine.GooglePart parsed = TranslationEngine.parseGoogle("[[[\"Привет\",\"Hello\",null],[\" мир\",\" world\",null]],null,\"en\"]", 200);
        check("Привет мир".equals(parsed.text) && "en".equals(parsed.language), "Google segments parsed in order");
        rejects(() -> TranslationEngine.parseGoogle("[[null],null,\"en\"]", 200), "Malformed Google rejected");
        rejects(() -> TranslationEngine.parseGoogle("[[],null,\"en\"]", 200), "Empty Google rejected");
        check(TranslationEngine.googleChallenge("https://www.google.com/sorry/index?continue=synthetic"), "Google challenge distinguished from translation response");
        check(!TranslationEngine.googleChallenge("https://www.google.com.evil.example/sorry/index"), "Google challenge host is exact");
        check(new TranslationException("Google", "GOOGLE_CHALLENGE", 302, 0).diagnostic().contains("HTTP 302 · GOOGLE_CHALLENGE"), "Reported Google failure retains HTTP/code");
        try { TranslationEngine.parseGoogle("<html>server check</html>", 200); throw new AssertionError("HTML must not be treated as translation"); }
        catch (TranslationException invalid) { check("INVALID_RESPONSE".equals(invalid.code) && invalid.status == 200, "Malformed HTTP 200 response retains a typed diagnostic"); }
    }
    private static String completed(String model, String status) throws Exception {
        return "event: response.completed\ndata: " + completionWrapper(model, status) + "\n\n";
    }
    private static JSONObject completionWrapper(String model, String status) throws Exception {
        JSONObject response = new JSONObject().put("status", status).put("model", model).put("id", "resp_test")
            .put("reasoning", new JSONObject().put("effort", "low")).put("service_tier", "priority").put("output", new JSONArray().put(new JSONObject()
                .put("type", "message").put("role", "assistant").put("status", "completed").put("content", new JSONArray()
                    .put(new JSONObject().put("type", "output_text").put("text", "Привет 😀\nМир")))));
        return new JSONObject().put("type", "response.completed").put("response", response);
    }
    private static TranslationHooks.SourceFields fields(String id, String text, Object entities, Object note, boolean full, boolean isLong) {
        TranslationHooks.SourceFields fields = new TranslationHooks.SourceFields();
        fields.id = id; fields.raw = fields.legacy = text; fields.entities = entities; fields.note = note;
        fields.language = "en"; fields.full = full; fields.isLong = isLong;
        fields.end = text.codePointCount(0, text.length()); fields.urls = Collections.emptyList();
        return fields;
    }
    private static void bindings() throws Exception {
        Object fullEntities = new Object(), fullNote = new Object();
        TranslationHooks.SourceFields full = fields("9001", "@hidden 😀Complete original paragraph\nFinal line", fullEntities, fullNote, true, true);
        full.start = 8; full.legacy = "@hidden 😀Short timeline preview"; full.alias = "Native timeline translation";
        TranslationHooks.SourceBinding binding = new TranslationHooks.SourceBinding(full);
        Object detailEntities = new Object();
        TranslationHooks.SourceFields detail = fields("9001", "@hidden Different short detail preview", detailEntities, null, true, false);
        detail.alias = "Native detail translation";
        binding.update(detail);
        check(binding.fields == full && binding.fields.entities == fullEntities && binding.fields.start == 8
                && binding.fields.end == full.raw.codePointCount(0, full.raw.length()), "Note-less detail never replaces known full body, entities or hidden-recipient range");
        check(binding.matches(full.raw, fullEntities) && binding.matches(detail.raw, detailEntities)
                && binding.matches(detail.alias, detailEntities), "Full and fresh detail representations resolve to the same preserved source");
        Object pendingEntities = new Object(), pendingNote = new Object();
        TranslationHooks.SourceFields loading = fields("9001", "Fresh loading preview", pendingEntities, pendingNote, false, true);
        loading.alias = "Native loading alias";
        binding.update(loading);
        check(binding.fields == full && binding.matches(loading.raw, pendingEntities)
                && binding.matches(loading.alias, pendingEntities), "Incomplete replacement retains full source and records fresh native aliases");
        check(binding.notes.contains(fullNote) && binding.notes.contains(pendingNote), "Both full and loading note controls remain bound to the canonical source");
        Object timelineAdjusted = new Object(), detailAdjusted = new Object();
        binding.addAlias("Timeline adjusted body", timelineAdjusted);
        binding.addAlias("Detail adjusted body", detailAdjusted);
        check(binding.matches("Timeline adjusted body", timelineAdjusted) && binding.matches("Detail adjusted body", detailAdjusted)
                && binding.matches(full.raw, fullEntities), "Timeline and detail adjusted aliases coexist without losing full source binding");
        check(!binding.matches("Detail adjusted body", new Object()), "An unrelated entity identity cannot claim a known adjusted representation");
        check(!binding.requestExpansion(new Object()), "Known full note cannot trigger another native expansion after navigation");
        Object editedEntities = new Object(), editedNote = new Object();
        TranslationHooks.SourceFields edited = fields("9001", "Edited full original body", editedEntities, editedNote, true, true);
        binding.update(edited);
        check(binding.fields == edited && binding.matches(edited.raw, editedEntities), "A genuine full edit becomes the new canonical rendering source");
        check(!binding.matches(full.raw, fullEntities) && !binding.matches(detail.raw, detailEntities)
                && !binding.matches("Timeline adjusted body", timelineAdjusted) && !binding.notes.contains(fullNote), "A genuine edit removes stale representations and note controls");
        rejects(() -> binding.update(fields("different-id", "Another original", new Object(), null, true, false)), "Another post identity cannot mutate the source binding");
        check(binding.fields == edited && binding.matches(edited.raw, editedEntities), "Rejected identity change preserves the current source");

        Object previewEntities = new Object();
        TranslationHooks.SourceFields preview = fields("9002", "Initial truncated preview", previewEntities, new Object(), false, true);
        TranslationHooks.SourceBinding pending = new TranslationHooks.SourceBinding(preview);
        Object first = new Object(), second = new Object(), third = new Object(), fourth = new Object();
        check(pending.requestExpansion(first) && !pending.requestExpansion(first), "One pending native callback runs at most once across recompositions");
        check(pending.requestExpansion(second) && pending.requestExpansion(third) && pending.requestExpansion(fourth), "Distinct pending native callbacks can resolve fresh timeline/detail models");
        check(!pending.requestExpansion(new Object()) && !pending.requestExpansion(null), "Expansion stays bounded and never invokes a missing callback");
        Object replacementEntities = new Object();
        TranslationHooks.SourceFields replacement = fields("9002", preview.raw, replacementEntities, new Object(), false, true);
        pending.update(replacement);
        check(pending.requestExpansion(first) && !pending.requestExpansion(first), "A fresh incomplete native model may retry its callback without a render loop");
        TranslationHooks.SourceFields loaded = fields("9002", "Entire loaded note with its final paragraph", new Object(), new Object(), true, true);
        pending.update(loaded);
        check(pending.fields == loaded && pending.matches(preview.raw, previewEntities)
                && pending.matches(replacement.raw, replacementEntities) && pending.matches(loaded.raw, loaded.entities), "Loading a full note preserves earlier preview aliases until native rendering catches up");
        check(!pending.requestExpansion(first) && !pending.requestExpansion(new Object()), "Full note terminates all expansion callbacks after successful loading");
    }
    private static ChatGptProvider.Completed stream(byte[] bytes) throws Exception {
        return stream(bytes, "text/event-stream");
    }
    private static ChatGptProvider.Completed stream(byte[] bytes, String mime) throws Exception {
        Map<String, String> headers = mime == null ? Collections.emptyMap() : Collections.singletonMap("Content-Type", mime);
        return ChatGptProvider.readCompletedResponse(new ChatGptProvider.HttpResponse(200, headers, new ByteArrayInputStream(bytes), () -> { }), "gpt-6-luna");
    }
    private static TranslationException responseRejected(byte[] bytes, String mime, String label) throws Exception {
        try { stream(bytes, mime); }
        catch (TranslationException failure) {
            check(!failure.diagnostic().contains(RESPONSE_PRIVATE), label + " keeps raw response details private");
            return failure;
        } catch (Exception unexpected) { throw new AssertionError(label + " must be a typed public failure"); }
        throw new AssertionError(label + " must never confirm a translation");
    }
    private static String event(JSONObject value) { return "data: " + value + "\n\n"; }
    private static JSONObject done(int index, String text) throws Exception {
        JSONObject item = completionWrapper("gpt-6-luna", "completed").getJSONObject("response").getJSONArray("output").getJSONObject(0);
        item.getJSONArray("content").getJSONObject(0).put("text", text);
        return new JSONObject().put("type", "response.output_item.done").put("output_index", index).put("item", item);
    }
    private static void completedItems() throws Exception {
        JSONObject empty = completionWrapper("gpt-6-luna", "completed");
        empty.getJSONObject("response").put("output", new JSONArray());
        String first = event(done(0, "Первая строка\n")), second = event(done(1, "Последняя строка")), terminal = event(empty);
        ChatGptProvider.Completed result = stream((second + first + terminal).getBytes(StandardCharsets.UTF_8), null);
        check("Первая строка\nПоследняя строка".equals(result.text) && "gpt-6-luna".equals(result.model) && "resp_test".equals(result.id),
                "Completed done items are ordered by output_index only after actual terminal id/model/status confirmation");
        check(stream((first + first + terminal).getBytes(StandardCharsets.UTF_8), "application/json").text.equals("Первая строка\n"), "A repeated identical completed item is not duplicated");
        check(stream((first + completed("gpt-6-luna", "completed")).getBytes(StandardCharsets.UTF_8), null).text.equals("Привет 😀\nМир"),
                "Nonempty terminal output remains authoritative over earlier completed done items");
        responseRejected(first.getBytes(StandardCharsets.UTF_8), null, "Completed item without actual terminal event");
        responseRejected(terminal.getBytes(StandardCharsets.UTF_8), null, "Empty completed terminal without done items");
        responseRejected((first + event(done(0, "Conflicting completion")) + terminal).getBytes(StandardCharsets.UTF_8), null, "Conflicting duplicate output index");
        JSONObject reasoning = new JSONObject().put("type", "response.output_item.done").put("output_index", 0)
                .put("item", new JSONObject().put("type", "reasoning").put("status", "completed").put("summary", new JSONArray()));
        responseRejected((event(reasoning) + first + terminal).getBytes(StandardCharsets.UTF_8), null, "Reasoning and assistant cannot reuse one completed output index");
        JSONObject wrongModel = new JSONObject(empty.toString()); wrongModel.getJSONObject("response").put("model", "gpt-other");
        check("MODEL_MISMATCH".equals(responseRejected((first + event(wrongModel)).getBytes(StandardCharsets.UTF_8), null, "Done fallback returned another model").code), "Done fallback validates the requested model against the actual terminal model");
        JSONObject missingStatus = done(0, "Text"); missingStatus.getJSONObject("item").remove("status");
        responseRejected((event(missingStatus) + terminal).getBytes(StandardCharsets.UTF_8), null, "Done item without completed status");
        JSONObject refusal = done(0, "Text"); refusal.getJSONObject("item").put("content", new JSONArray().put(new JSONObject().put("type", "refusal").put("refusal", RESPONSE_PRIVATE)));
        responseRejected((event(refusal) + completed("gpt-6-luna", "completed")).getBytes(StandardCharsets.UTF_8), null, "Refused done item before a normal terminal response");
        JSONObject failed = new JSONObject().put("type", "response.failed").put("response", new JSONObject().put("error", new JSONObject().put("code", QUOTA).put("message", RESPONSE_PRIVATE)));
        check(QUOTA.equals(responseRejected((first + event(failed) + terminal).getBytes(StandardCharsets.UTF_8), null, "Quota after completed item").code), "A completed item cannot hide a later terminal quota failure");
        for (Object index : new Object[]{-1, 0.5, 256, "0"}) {
            JSONObject malformed = done(0, "Text"); malformed.put("output_index", index);
            responseRejected((event(malformed) + terminal).getBytes(StandardCharsets.UTF_8), null, "Malformed done index");
        }
        JSONObject wrongContent = done(0, "Text"); wrongContent.getJSONObject("item").getJSONArray("content").getJSONObject(0).put("text", 7);
        responseRejected((event(wrongContent) + terminal).getBytes(StandardCharsets.UTF_8), null, "Done item has a non-string output text");
        JSONObject created = new JSONObject().put("type", "response.created").put("response", new JSONObject().put("id", "resp_other"));
        responseRejected((event(created) + first + terminal).getBytes(StandardCharsets.UTF_8), null, "Terminal identity differs from stream creation");
        responseRejected(completed("gpt-6-luna", "completed").stripTrailing().getBytes(StandardCharsets.UTF_8), null, "EOF before event boundary");
    }
    private static void streams() throws Exception {
        ChatGptProvider.Completed answer = stream(completed("gpt-6-luna", "completed").getBytes(StandardCharsets.UTF_8));
        check("Привет 😀\nМир".equals(answer.text) && "low".equals(answer.effort), "Actual completion/model/effort retained");
        check(stream(completed("gpt-6-luna-2026-10-01", "completed").getBytes(StandardCharsets.UTF_8)).model.endsWith("2026-10-01"), "Pinned model snapshot allowed");
        rejects(() -> stream(completed("gpt-other", "completed").getBytes(StandardCharsets.UTF_8)), "Other model rejected");
        rejects(() -> stream(completed("gpt-6-luna", "incomplete").getBytes(StandardCharsets.UTF_8)), "Partial completion rejected");
        rejects(() -> stream("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8)), "DONE without completed never succeeds");
        rejects(() -> stream("data: {\"type\":\"response.output_text.delta\",\"delta\":\"half\"}\n\n".getBytes(StandardCharsets.UTF_8)), "Delta without terminal response rejected");
        rejects(() -> stream(new byte[]{(byte) 0xc3, 0x28}), "Malformed UTF8 rejected");
        byte[] terminal = completed("gpt-6-luna", "completed").getBytes(StandardCharsets.UTF_8);
        JSONObject nullId = completionWrapper("gpt-6-luna", "completed");
        nullId.getJSONObject("response").put("id", JSONObject.NULL);
        try {
            stream(event(nullId).getBytes(StandardCharsets.UTF_8), null);
            throw new AssertionError("JSON null response identity cannot be coerced into a confirmed request ID");
        } catch (TranslationException failure) {
            check("INVALID_RESPONSE".equals(failure.code), "Terminal proof requires an actual string response identity");
        }
        for (String mime : new String[]{null, "application/json", "application/octet-stream", "text/plain", "text/html"}) {
            ChatGptProvider.Completed confirmed = stream(terminal, mime);
            check("Привет 😀\nМир".equals(confirmed.text) && "resp_test".equals(confirmed.id), "Actual terminal proof survives missing or incorrect response MIME");
        }
        String pretty = completionWrapper("gpt-6-luna", "completed").toString(2);
        StringBuilder multiline = new StringBuilder("\ufeff: heartbeat\r\nid: public-fixture\r\nretry: 123\r\nevent: message\r\n");
        for (String row : pretty.split("\n", -1)) multiline.append("data: ").append(row).append("\r\n");
        multiline.append("\r\n");
        check(stream(multiline.toString().getBytes(StandardCharsets.UTF_8), null).text.equals(answer.text), "BOM, CRLF, comments, generic event and multiline data preserve terminal proof");
        check(stream((": heartbeat\r" + completed("gpt-6-luna", "completed").replace("\n", "\r")).getBytes(StandardCharsets.UTF_8), "text/plain").text.equals(answer.text), "CR-only records retain a verified completion");
        check(stream(completionWrapper("gpt-6-luna", "completed").toString().getBytes(StandardCharsets.UTF_8), "application/json").text.equals(answer.text), "A JSON response.completed event wrapper is explicit terminal proof");
        responseRejected(completionWrapper("gpt-6-luna", "completed").getJSONObject("response").toString().getBytes(StandardCharsets.UTF_8), "application/json", "Bare completed-looking JSON response");
        responseRejected(("<html><script>" + RESPONSE_PRIVATE + "</script><body>Challenge</body></html>").getBytes(StandardCharsets.UTF_8), "text/event-stream", "HTML disguised as a stream");
        responseRejected(("event: response.completed\ndata: {" + RESPONSE_PRIVATE + "}\n\n").getBytes(StandardCharsets.UTF_8), "application/json", "Malformed event JSON");
        responseRejected(new byte[]{(byte) 0xc3, 0x28}, null, "Malformed UTF8 body without MIME");
        responseRejected(("event: response.delta\ndata: " + completionWrapper("gpt-6-luna", "completed") + "\n\n").getBytes(StandardCharsets.UTF_8), null, "Conflicting named event");
        TranslationException delta = responseRejected(("data: {\"type\":\"response.output_text.delta\",\"delta\":\"" + RESPONSE_PRIVATE + "\"}\n\n").getBytes(StandardCharsets.UTF_8), null, "Delta without terminal proof");
        check("INCOMPLETE_RESPONSE".equals(delta.code), "A delta cannot be promoted into a completed response");
        responseRejected(completed("gpt-6-luna", "incomplete").getBytes(StandardCharsets.UTF_8), "text/plain", "Terminal event with incomplete status");
        JSONObject error = new JSONObject().put("code", QUOTA).put("message", RESPONSE_PRIVATE);
        TranslationException jsonError = responseRejected(new JSONObject().put("error", error).toString().getBytes(StandardCharsets.UTF_8), "application/json", "HTTP200 JSON quota error");
        check(QUOTA.equals(jsonError.code) && jsonError.status == 200, "JSON error preserves quota code and actual HTTP200");
        JSONObject failedEvent = new JSONObject().put("type", "response.failed").put("response", new JSONObject().put("status", "failed").put("error", error));
        TranslationException failedStream = responseRejected(("data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\nevent: response.failed\ndata: " + failedEvent + "\n\n").getBytes(StandardCharsets.UTF_8), "text/event-stream", "Nested SSE quota failure after a delta");
        check(QUOTA.equals(failedStream.code) && failedStream.status == 200, "SSE failure preserves quota instead of displaying partial text");
        JSONObject errorEvent = new JSONObject().put("type", "error").put("code", QUOTA).put("message", RESPONSE_PRIVATE);
        TranslationException topError = responseRejected(("event: error\ndata: " + errorEvent + "\n\n").getBytes(StandardCharsets.UTF_8), null, "Top-level SSE error code");
        check(QUOTA.equals(topError.code) && topError.status == 200, "Top-level error retains its actionable quota category");
        String comment = ": " + "😀".repeat(1000) + "\n";
        check(stream((comment.repeat(500) + completed("gpt-6-luna", "completed")).getBytes(StandardCharsets.UTF_8), null).text.equals(answer.text), "Comment-heavy stream below actual UTF8 byte limit remains valid");
        byte[] oversized = (comment.repeat(530) + completed("gpt-6-luna", "completed")).getBytes(StandardCharsets.UTF_8);
        check(oversized.length > 2 * 1024 * 1024 && new String(oversized, StandardCharsets.UTF_8).length() < 2 * 1024 * 1024, "Oversize fixture distinguishes bytes from character count");
        responseRejected(oversized, "text/event-stream", "Actual UTF8 byte bound");
        completedItems();
        JSONObject value = proof("chatgpt").toJson(); check(TranslationEngine.Evidence.read(value, "chatgpt") != null, "Verified proof reloads");
        check(TranslationEngine.Evidence.read(value, "google") == null, "Provider choice cannot relabel proof");
        value.put("endpoint", "https://evil.example"); check(TranslationEngine.Evidence.read(value, "chatgpt") == null, "Untrusted endpoint never shown as proof");
    }
    private static String url64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static byte[] unsigned(java.math.BigInteger value) { byte[] bytes = value.toByteArray(); return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes; }
    private static String jwt(JSONObject claims, KeyPair pair) throws Exception {
        String first = url64(new JSONObject().put("alg", "RS256").put("kid", "test").toString().getBytes(StandardCharsets.UTF_8));
        String signed = first + "." + url64(claims.toString().getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA"); signature.initSign(pair.getPrivate()); signature.update(signed.getBytes(StandardCharsets.US_ASCII));
        return signed + "." + url64(signature.sign());
    }
    private static void identity() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); KeyPair pair = generator.generateKeyPair();
        RSAPublicKey rsa = (RSAPublicKey) pair.getPublic(); JSONObject keys = new JSONObject().put("keys", new JSONArray().put(new JSONObject().put("kid", "test")
            .put("kty", "RSA").put("n", url64(unsigned(rsa.getModulus()))).put("e", url64(unsigned(rsa.getPublicExponent())))));
        long now = System.currentTimeMillis(); JSONObject claims = new JSONObject().put("iss", "https://auth.openai.com").put("aud", "own-client")
            .put("sub", "user").put("nonce", "nonce").put("iat", now / 1000).put("exp", now / 1000 + 3600);
        String token = jwt(claims, pair);
        check("user".equals(ChatGptProvider.validateIdToken(token, keys, "own-client", "nonce", null, now).getString("sub")), "Signed own-registration identity verified");
        rejects(() -> ChatGptProvider.validateIdToken(token, keys, "another-client", "nonce", null, now), "Other client denied");
        rejects(() -> ChatGptProvider.validateIdToken(token, keys, "own-client", "wrong", null, now), "Wrong nonce denied");
        rejects(() -> ChatGptProvider.validateIdToken(token, keys, "own-client", "nonce", "another-user", now), "Refresh subject change denied");
        claims.put("exp", now / 1000 - 120); String expired = jwt(claims, pair);
        rejects(() -> ChatGptProvider.validateIdToken(expired, keys, "own-client", "nonce", null, now), "Expired identity denied");
        rejects(() -> ChatGptProvider.query("state=a&state=b"), "Duplicated callback parameter denied");
        check(ChatGptProvider.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk").equals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"), "RFC7636 PKCE challenge");
    }
    private static void vault() throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance("AES"); generator.init(256); SecretKey key = generator.generateKey();
        final String[] stored = {null}; SecureAuthStore.Backend backend = new SecureAuthStore.Backend() {
            public String read() { return stored[0]; } public boolean write(String value) { stored[0] = value; return true; }
        };
        SecureAuthStore vault = new SecureAuthStore(backend, () -> key);
        JSONObject data = new JSONObject().put("refreshToken", "private-test-token"); vault.save(data);
        check(!stored[0].contains("private-test-token") && vault.load().getString("refreshToken").equals("private-test-token"), "Credentials encrypted and authenticated");
        String previous = stored[0]; byte[] tampered = Base64.getDecoder().decode(previous); tampered[tampered.length - 1] ^= 1; stored[0] = Base64.getEncoder().encodeToString(tampered);
        rejects(vault::load, "Corrupted vault never becomes fresh empty session"); check(stored[0].equals(Base64.getEncoder().encodeToString(tampered)), "Failed read preserves corrupted session for recovery");
    }
    private static void storage() throws Exception {
        JSONObject standardProof = proof("chatgpt").toJson();
        check(TranslationEngine.Evidence.read(standardProof, "chatgpt") != null, "Ordinary Luna proof retains the actual returned default tier without inventing a requested tier");
        JSONObject historicalFast = new JSONObject(standardProof.toString()).put("requestedServiceTier", "priority").put("responseServiceTier", "priority");
        check(TranslationEngine.Evidence.read(historicalFast, "chatgpt") != null, "Historical verified Fast proof stays readable as history");
        JSONObject missingEffort = new JSONObject(standardProof.toString()); missingEffort.remove("responseEffort");
        check(TranslationEngine.Evidence.read(missingEffort, "chatgpt") != null, "An omitted returned effort remains unconfirmed instead of inventing a value");
        JSONObject wrongEffort = new JSONObject(standardProof.toString()).put("responseEffort", "high");
        check(TranslationEngine.Evidence.read(wrongEffort, "chatgpt") == null, "A returned wrong effort cannot enter the ordinary low cache");
        for (String field : Arrays.asList("responseEffort", "requestedServiceTier", "responseServiceTier")) {
            check(TranslationEngine.Evidence.read(new JSONObject(standardProof.toString()).put(field, 42), "chatgpt") == null,
                "Malformed numeric " + field + " cannot masquerade as omitted ordinary profile evidence");
            check(TranslationEngine.Evidence.read(new JSONObject(standardProof.toString()).put(field, new JSONObject()), "chatgpt") == null,
                "Malformed object " + field + " cannot masquerade as omitted ordinary profile evidence");
        }
        File profile = Files.createTempDirectory("standard-profile-cache-").toFile();
        String header = "{\"v\":1}";
        JSONArray oldRow = new JSONArray().put("Old Standard source").put("Старый обычный перевод").put("en").put(false).put(missingEffort);
        File oldFile = new File(profile, "cache-chatgpt.jsonl");
        String oldSnapshot = header + "\n" + oldRow + "\n";
        Files.write(oldFile.toPath(), oldSnapshot.getBytes(StandardCharsets.UTF_8));
        JSONArray fastRow = new JSONArray().put("Old Fast source").put("Старый быстрый перевод").put("en").put(false).put(historicalFast);
        Files.write(new File(profile, "cache-chatgpt-luna-low-fast-v1.jsonl").toPath(), (header + "\n" + fastRow + "\n").getBytes(StandardCharsets.UTF_8));
        TranslationStore ordinary = new TranslationStore(profile); ordinary.ready().get(5, TimeUnit.SECONDS); ordinary.history().get(5, TimeUnit.SECONDS);
        check(ordinary.cached(TranslationEngine.Provider.CHATGPT, "Old Standard source") != null, "Ordinary cache migrates the pre-Fast verified Luna translation");
        check(ordinary.cached(TranslationEngine.Provider.CHATGPT, "Old Fast source") == null, "The old Fast cache cannot masquerade as the ordinary request profile");
        check(Arrays.equals(Files.readAllBytes(oldFile.toPath()), oldSnapshot.getBytes(StandardCharsets.UTF_8)), "Migration preserves the source legacy cache file");
        File migrated = Files.createTempDirectory("history50-migration-").toFile();
        StringBuilder oldHistory = new StringBuilder(header).append('\n');
        for (int index = 0; index < 50; index++) {
            JSONObject row = new JSONObject().put("id", "old-" + index).put("provider", "google").put("original", "Old " + index)
                .put("translation", "Старый " + index).put("observedAt", 50 - index).put("evidence", proof("google").toJson());
            oldHistory.append(row).append('\n');
        }
        Files.write(new File(migrated, "history.jsonl").toPath(), oldHistory.toString().getBytes(StandardCharsets.UTF_8));
        TranslationStore old50 = new TranslationStore(migrated); List<TranslationStore.Entry> newest25 = old50.history().get(5, TimeUnit.SECONDS);
        check(newest25.size() == 25 && "Old 0".equals(newest25.get(0).original) && "Old 24".equals(newest25.get(24).original)
            && !old50.hasStorageError(), "An intact older 50-entry history migrates the newest 25 without being marked corrupted");
                File dir = Files.createTempDirectory("store-").toFile(); TranslationStore store = new TranslationStore(dir);
        store.ready().get(5, TimeUnit.SECONDS); store.history().get(5, TimeUnit.SECONDS);
        for (int i = 0; i < 60; i++) { TranslationEngine.Result result = new TranslationEngine.Result("Перевод " + i, "en", false, "google", false, proof("google")); store.put(TranslationEngine.Provider.GOOGLE, "Original " + i, result); store.record("Original " + i, result); }
        check(store.history().get().size() == 25, "Only last 25 full posts retained");
        TranslationStore.Entry last = store.lastRequest(TranslationEngine.Provider.GOOGLE);
        store.record("Original 20", store.cached(TranslationEngine.Provider.GOOGLE, "Original 20"));
        check(store.lastRequest(TranslationEngine.Provider.GOOGLE) == last, "Cache hit does not pretend new HTTP request");
        check(store.flush().get(5, TimeUnit.SECONDS), "Atomic private snapshots saved");
        TranslationStore reopened = new TranslationStore(dir); reopened.ready().get(5, TimeUnit.SECONDS); reopened.history().get(5, TimeUnit.SECONDS);
        check(reopened.history().get().size() == 25 && reopened.cached(TranslationEngine.Provider.GOOGLE, "Original 20").fromCache, "History/cache survive restart");
        check(reopened.lastRequest(TranslationEngine.Provider.GOOGLE).evidence.httpStatus == 200, "Last actual request survives restart");
        check(reopened.cached(TranslationEngine.Provider.CHATGPT, "Original 20") == null, "Caches never cross provider");
        check(reopened.clearHistory().get(5, TimeUnit.SECONDS) && reopened.history().get().isEmpty(), "Explicit clear persisted");
        File large = Files.createTempDirectory("cache50mb-").toFile();
        TranslationStore roomy = new TranslationStore(large); roomy.history().get(5, TimeUnit.SECONDS);
        String originalSuffix = "A".repeat(80000), largeTranslation = "Я".repeat(220000);
        TranslationEngine.Result big = new TranslationEngine.Result(largeTranslation, "en", false, "google", false, proof("google"));
        for (int index = 0; index < 105; index++) roomy.put(TranslationEngine.Provider.GOOGLE, "Large " + index + originalSuffix, big);
        check(roomy.cached(TranslationEngine.Provider.GOOGLE, "Large 0" + originalSuffix) == null
            && roomy.cached(TranslationEngine.Provider.GOOGLE, "Large 10" + originalSuffix) != null
            && roomy.cached(TranslationEngine.Provider.GOOGLE, "Large 104" + originalSuffix) != null,
            "The cache genuinely retains nearly 50 MiB and evicts older rows when the byte budget fills");
        check(roomy.flush().get(20, TimeUnit.SECONDS), "The large cache snapshot saves through the serial disk writer");
        File largeFile = new File(large, "cache-google.jsonl");
        check(largeFile.length() > 45L * 1024 * 1024 && largeFile.length() <= 50L * 1024 * 1024,
            "The emitted Google cache is actually between 45 and 50 MiB, rather than still using the former 2 MiB limit");
        long unchanged = largeFile.lastModified(); Thread.sleep(20);
        roomy.record("Only new history", new TranslationEngine.Result("История", "en", false, "google", false, proof("google")));
        check(roomy.flush().get(20, TimeUnit.SECONDS) && unchanged == largeFile.lastModified(),
            "A history-only change does not rewrite an unchanged 50 MiB provider cache");
        TranslationStore largeRestart = new TranslationStore(large); largeRestart.history().get(20, TimeUnit.SECONDS);
        check(largeRestart.cached(TranslationEngine.Provider.GOOGLE, "Large 10" + originalSuffix) != null
            && largeRestart.cached(TranslationEngine.Provider.GOOGLE, "Large 104" + originalSuffix) != null,
            "Streaming reload restores the full large cache after restart");
        File damaged = Files.createTempDirectory("bad-cache-").toFile();
        for (String name : Arrays.asList("cache-google.jsonl", "history.jsonl")) Files.write(new File(damaged, name).toPath(), "broken".getBytes(StandardCharsets.UTF_8));
        TranslationStore recovered = new TranslationStore(damaged); recovered.ready().get(5, TimeUnit.SECONDS); recovered.history().get(5, TimeUnit.SECONDS);
        check(new File(damaged, "cache-google.jsonl.broken").exists() && new File(damaged, "history.jsonl.broken").exists(), "Damaged snapshots preserved before recovery");
        TranslationEngine.Result fresh = new TranslationEngine.Result("Восстановлено", "en", false, "google", false, proof("google"));
        recovered.put(TranslationEngine.Provider.GOOGLE, "Recovered", fresh); recovered.record("Recovered", fresh);
        check(recovered.flush().get(5, TimeUnit.SECONDS), "Corrupt cache/history do not prevent fresh persistence");
        TranslationStore recoveredAgain = new TranslationStore(damaged); recoveredAgain.ready().get(5, TimeUnit.SECONDS); recoveredAgain.history().get(5, TimeUnit.SECONDS);
        check(recoveredAgain.cached(TranslationEngine.Provider.GOOGLE, "Recovered") != null && recoveredAgain.history().get().size() == 1, "Recovered snapshots survive next restart");
        File broken = Files.createTempDirectory("bad-settings-").toFile(); Files.write(new File(broken, "settings.jsonl").toPath(), "broken".getBytes(StandardCharsets.UTF_8));
        TranslationEngine engine = new TranslationEngine(new TranslationStore(broken), null);
        rejects(() -> engine.translate("Must not send this", "en", 0).get(5, TimeUnit.SECONDS), "Unreadable chosen provider fails closed");
    }
    private static void awaitOrder(java.util.function.BooleanSupplier condition, String label) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) { if (System.nanoTime() >= deadline) throw new AssertionError(label); Thread.sleep(5); }
    }
    private static void orderedQueue() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("ordered-six-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null);
        awaitOrder(() -> engine.getState().ready, "Ordered fixture loads settings"); engine.setProvider(TranslationEngine.Provider.CHATGPT);
        List<String> sent = Collections.synchronizedList(new ArrayList<>()); Map<String, CountDownLatch> releases = new ConcurrentHashMap<>();
        List<CompletableFuture<TranslationEngine.Result>> running = new ArrayList<>();
        engine.setChatGptProvider((text, hint, cancellation) -> {
            cancellation.beforeRequest(); sent.add(text); cancellation.requestStarted();
            if (!releases.get(text).await(5, TimeUnit.SECONDS)) throw new AssertionError("Release ordered transport");
            cancellation.check(); return new TranslationEngine.Result("Перевод " + text, "en", false, "chatgpt", false, proof("chatgpt"));
        });
        try {
            for (int i = 0; i < 6; i++) { String text = "Running ordered row " + i; releases.put(text, new CountDownLatch(1)); running.add(engine.translate(text, "en", 0)); }
            awaitOrder(() -> sent.size() == 6, "Six GPT requests start before any response completes");
            check(sent.equals(Arrays.asList("Running ordered row 0", "Running ordered row 1", "Running ordered row 2", "Running ordered row 3", "Running ordered row 4", "Running ordered row 5")), "Concurrent initial sends preserve visible admission order");
            for (String text : Arrays.asList("Comment one", "Opened primary", "Comment two")) releases.put(text, new CountDownLatch(1));
            CompletableFuture<TranslationEngine.Result> c1 = engine.translate("Comment one", "en", 0), primary = engine.translate("Opened primary", "en", 1), c2 = engine.translate("Comment two", "en", 0);
            releases.get("Running ordered row 5").countDown(); running.get(5).get(1, TimeUnit.SECONDS); awaitOrder(() -> sent.size() == 7, "A later completion releases one slot");
            check(sent.get(6).equals("Opened primary") && !running.get(0).isDone(), "Opened post wins the next send while earlier requests remain outstanding");
            releases.get("Opened primary").countDown(); primary.get(1, TimeUnit.SECONDS); awaitOrder(() -> sent.size() == 8, "Primary completion admits first reply");
            check(sent.get(7).equals("Comment one"), "First reply follows the primary");
            releases.get("Comment one").countDown(); c1.get(1, TimeUnit.SECONDS); awaitOrder(() -> sent.size() == 9, "Next reply sends");
            check(sent.get(8).equals("Comment two"), "Reply send order remains top to bottom"); releases.get("Comment two").countDown(); c2.get(1, TimeUnit.SECONDS);
            check(engine.translate("Это русский текст", "ru", 0).get(1, TimeUnit.SECONDS).skipped, "Local Russian skip bypasses occupied remote slots");
            check(engine.translate("Running ordered row 5", "en", 0).get(1, TimeUnit.SECONDS).fromCache, "Completed later response is immediately reusable from cache");
        } finally { for (CountDownLatch latch : releases.values()) latch.countDown(); engine.cancelPending(); }
    }
    private static void batchPreparationOrder() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("native-batch-").toFile());
        store.ready().get(5, TimeUnit.SECONDS);
        TranslationEngine engine = new TranslationEngine(store, null); awaitOrder(() -> engine.getState().ready, "Native batch loads current settings");
        engine.setProvider(TranslationEngine.Provider.CHATGPT);
        List<String> dispatched = Collections.synchronizedList(new ArrayList<>());
        Map<String, CountDownLatch> releases = new ConcurrentHashMap<>();
        List<TranslationSource.Post> posts = new ArrayList<>();
        for (int index = 0; index < 6; index++) {
            String text = "Native loaded row number " + index;
            releases.put(text, new CountDownLatch(1));
            posts.add(TranslationSource.fromFields("native-batch-" + index, text, "en", false, null, Collections.emptyList()));
        }
        engine.setChatGptProvider((text, hint, cancellation) -> {
            cancellation.beforeRequest(); dispatched.add(text); cancellation.requestStarted();
            if (!releases.get(text).await(5, TimeUnit.SECONDS)) throw new AssertionError("Batch transport must be explicitly released");
            cancellation.check(); return new TranslationEngine.Result("Перевод " + text, "en", false, "chatgpt", false, proof("chatgpt"));
        });
        List<CompletableFuture<TranslationEngine.Result>> futures = engine.translateBatch(posts);
        try {
            awaitOrder(() -> dispatched.size() == 6, "Batch begins with six parallel requests before any completes");
            List<String> firstSix = new ArrayList<>(); for (TranslationSource.Post post : posts) firstSix.add(post.text);
            check(dispatched.equals(firstSix), "Snapshot top-to-bottom order controls all six initial sends");
            for (int index = 1; index < 6; index++) {
                releases.get(posts.get(index).text).countDown(); futures.get(index).get(1, TimeUnit.SECONDS);
                if (index + 1 < posts.size()) awaitOrder(() -> dispatched.size() >= 3, "A completion opens the next batch slot");
                if (index + 1 < posts.size()) {
                    final int expected = index + 2;
                    awaitOrder(() -> dispatched.size() >= expected, "The next loaded row dispatches without waiting for the first response");
                }
            }
            check(!futures.get(0).isDone(), "An outstanding first response does not delay later complete answers");
            List<String> expected = new ArrayList<>(); for (TranslationSource.Post post : posts) expected.add(post.text);
            check(dispatched.equals(expected), "All posts in a native batch preserve the visible row send order despite inverted completion");
            releases.get(posts.get(0).text).countDown(); futures.get(0).get(1, TimeUnit.SECONDS);
        } finally { for (CountDownLatch release : releases.values()) release.countDown(); engine.cancelPending(); }

        List<String> detailDispatched = Collections.synchronizedList(new ArrayList<>());
        engine.setChatGptProvider((text, hint, cancellation) -> {
            cancellation.beforeRequest(); detailDispatched.add(text); cancellation.requestStarted();
            return new TranslationEngine.Result("Перевод " + text, "en", false, "chatgpt", false, proof("chatgpt"));
        });
        long obsoleteToken = engine.beginDetailPreparation(), activeToken = engine.beginDetailPreparation();
        List<TranslationSource.Post> comments = Arrays.asList(
                TranslationSource.fromFields("detail-comment-1", "First native reply", "en", false, null, Collections.emptyList()),
                TranslationSource.fromFields("detail-comment-2", "Second native reply", "en", false, null, Collections.emptyList()));
        List<CompletableFuture<TranslationEngine.Result>> replies = engine.translateBatch(comments);
        engine.finishDetailPreparation(obsoleteToken); Thread.sleep(30);
        check(detailDispatched.isEmpty(), "An obsolete detail preparation cannot release current comments ahead of the opened post");
        CompletableFuture<TranslationEngine.Result> primary = engine.translate("Opened full native primary", "en", 1);
        primary.get(1, TimeUnit.SECONDS);
        check(detailDispatched.equals(Collections.singletonList("Opened full native primary")), "An opened complete primary can send while comments wait for its source preparation");
        engine.finishDetailPreparation(activeToken);
        for (CompletableFuture<TranslationEngine.Result> reply : replies) reply.get(1, TimeUnit.SECONDS);
        check(detailDispatched.equals(Arrays.asList("Opened full native primary", "First native reply", "Second native reply")),
                "Comments resume in snapshot order only after primary preparation is completed");
        engine.cancelPending();

        engine.setProvider(TranslationEngine.Provider.GOOGLE);
        java.lang.reflect.Field providerField = TranslationEngine.class.getDeclaredField("providers"); providerField.setAccessible(true);
        @SuppressWarnings("unchecked") Map<TranslationEngine.Provider, TranslationEngine.CloudProvider> providers =
                (Map<TranslationEngine.Provider, TranslationEngine.CloudProvider>) providerField.get(engine);
        List<String> googleDispatched = Collections.synchronizedList(new ArrayList<>());
        Map<String, CountDownLatch> googleReleases = new ConcurrentHashMap<>(); List<TranslationSource.Post> googlePosts = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            String text = "Google native visible row " + index;
            googleReleases.put(text, new CountDownLatch(1));
            googlePosts.add(TranslationSource.fromFields("google-batch-" + index, text, "en", false, null, Collections.emptyList()));
        }
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancellation) -> {
            cancellation.beforeRequest(); googleDispatched.add(text); cancellation.requestStarted();
            if (!googleReleases.get(text).await(5, TimeUnit.SECONDS)) throw new AssertionError("Google batch transport must be released");
            cancellation.check(); return new TranslationEngine.Result("Перевод " + text, "en", false, "google", false, proof("google"));
        });
        List<CompletableFuture<TranslationEngine.Result>> googleFutures = engine.translateBatch(googlePosts);
        try {
            awaitOrder(() -> googleDispatched.size() == 5, "Google uses its own five physical request slots");
            List<String> expectedFirst = new ArrayList<>(); for (TranslationSource.Post post : googlePosts.subList(0, 5)) expectedFirst.add(post.text);
            check(googleDispatched.equals(expectedFirst), "Google actual first sends preserve native snapshot order despite five worker threads");
            for (int index = 4; index < googlePosts.size(); index++) {
                googleReleases.get(googlePosts.get(index).text).countDown(); googleFutures.get(index).get(1, TimeUnit.SECONDS);
                if (index + 1 < googlePosts.size()) {
                    final int expected = index + 2; awaitOrder(() -> googleDispatched.size() >= expected, "Google resumes the next visible row immediately after a later response");
                }
            }
            List<String> expected = new ArrayList<>(); for (TranslationSource.Post post : googlePosts) expected.add(post.text);
            check(googleDispatched.equals(expected) && !googleFutures.get(0).isDone(),
                    "All Google sends remain FIFO while completed later results publish before the first response");
            for (int index = 0; index < 4; index++) googleReleases.get(googlePosts.get(index).text).countDown();
            for (CompletableFuture<TranslationEngine.Result> future : googleFutures) future.get(1, TimeUnit.SECONDS);
        } finally { for (CountDownLatch release : googleReleases.values()) release.countDown(); engine.cancelPending(); }
    }
    private static void nativePrependOrder() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("native-prepend-six-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null);
        awaitOrder(() -> engine.getState().ready, "Native prepend loads settings"); engine.setProvider(TranslationEngine.Provider.CHATGPT);
        CountDownLatch running = new CountDownLatch(6), release = new CountDownLatch(1); List<String> sent = Collections.synchronizedList(new ArrayList<>());
        engine.setChatGptProvider((text, hint, cancellation) -> { cancellation.beforeRequest(); sent.add(text); cancellation.requestStarted();
            if (text.startsWith("Running")) { running.countDown(); release.await(5, TimeUnit.SECONDS); }
            return new TranslationEngine.Result("Перевод " + text, "en", false, "chatgpt", false, proof("chatgpt")); });
        try {
            for (int i = 0; i < 6; i++) engine.translate("Running prepend row " + i, "en", 0);
            check(running.await(5, TimeUnit.SECONDS), "All six native slots are busy before prepending");
            TranslationSource.Post c = new TranslationSource.Post("c", "Existing row C", "en", false, Collections.emptyList()), d = new TranslationSource.Post("d", "Existing row D", "en", false, Collections.emptyList()), e = new TranslationSource.Post("e", "New row E", "en", false, Collections.emptyList());
            List<CompletableFuture<TranslationEngine.Result>> previous = engine.translateBatch(Arrays.asList(c, d));
            List<CompletableFuture<TranslationEngine.Result>> reordered = engine.translateBatch(Arrays.asList(e, c, d), Arrays.asList(e.text, c.text, d.text));
            check(previous.get(0) == reordered.get(1) && previous.get(1) == reordered.get(2), "Reordered snapshots retain original deduplicated futures");
            release.countDown(); for (CompletableFuture<TranslationEngine.Result> future : reordered) future.get(5, TimeUnit.SECONDS);
            check(sent.subList(6, 9).equals(Arrays.asList(e.text, c.text, d.text)), "Prepended rows send in the newest visible order");
        } finally { release.countDown(); engine.cancelPending(); }
    }
    private static void nativeManualRetryOrder() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("retry-order-six-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null, 10);
        awaitOrder(() -> engine.getState().ready, "Retry order starts"); engine.setProvider(TranslationEngine.Provider.CHATGPT);
        engine.setChatGptProvider((text, hint, cancellation) -> { cancellation.beforeRequest(); cancellation.requestStarted(); throw new TranslationException("Unavailable", "SPEED_UNAVAILABLE", 400, 0); });
        CompletableFuture<TranslationEngine.Result> c = engine.translate("Failed source C", "en", 0), d = engine.translate("Failed source D", "en", 0);
        rejects(() -> c.get(5, TimeUnit.SECONDS), "First row exhausts its bounded automatic retries"); rejects(() -> d.get(5, TimeUnit.SECONDS), "Second row exhausts independently");
        engine.translateBatch(Collections.emptyList(), Arrays.asList("Failed source D", "Failed source C"));
        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        engine.setChatGptProvider((text, hint, cancellation) -> { cancellation.beforeRequest(); sent.add(text); cancellation.requestStarted(); return new TranslationEngine.Result("Перевод", "en", false, "chatgpt", false, proof("chatgpt")); });
        engine.retryFailed(); awaitOrder(() -> engine.getState().translated == 2, "Manual retry recovers exhausted rows");
        check(sent.equals(Arrays.asList("Failed source D", "Failed source C")), "Explicit retry uses current visible order, not failed completion order"); engine.cancelPending();
    }
    private static void retryPriority() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("delayed-primary-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null, 100);
        awaitOrder(() -> engine.getState().ready, "Delayed primary fixture starts"); engine.setProvider(TranslationEngine.Provider.CHATGPT);
        CountDownLatch occupied = new CountDownLatch(6), release = new CountDownLatch(1); AtomicInteger primaryAttempts = new AtomicInteger();
        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        engine.setChatGptProvider((text, hint, cancel) -> {
            cancel.beforeRequest(); sent.add(text); cancel.requestStarted();
            if (text.equals("Delayed opened primary") && primaryAttempts.incrementAndGet() == 1) throw new TranslationException("Temporary", "NETWORK", 0, 0);
            if (text.startsWith("Occupied")) { occupied.countDown(); release.await(5, TimeUnit.SECONDS); }
            return new TranslationEngine.Result("Перевод", "en", false, "chatgpt", false, proof("chatgpt"));
        });
        CompletableFuture<TranslationEngine.Result> original = engine.translate("Delayed opened primary", "en", 0);
        awaitOrder(() -> primaryAttempts.get() == 1 && engine.getState().active == 0, "Primary is waiting on its retry timer");
        for (int i = 0; i < 6; i++) engine.translate("Occupied row " + i, "en", 0);
        check(occupied.await(5, TimeUnit.SECONDS), "Six unrelated requests occupy all slots during the retry interval");
        CompletableFuture<TranslationEngine.Result> comment = engine.translate("Queued reply below primary", "en", 0);
        check(engine.translate("Delayed opened primary", "en", 1) == original, "Opening a delayed row promotes the original retry future");
        engine.setPostPriority("Delayed opened primary", true); Thread.sleep(150); release.countDown();
        original.get(5, TimeUnit.SECONDS); comment.get(5, TimeUnit.SECONDS);
        check(sent.indexOf("Queued reply below primary") > sent.lastIndexOf("Delayed opened primary"), "A delayed retry retains main-post priority when its timer becomes runnable");
        engine.cancelPending();
    }
    @SuppressWarnings("unchecked")
    private static void providerIsolation() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("profile-isolation-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null, 10);
        awaitOrder(() -> engine.getState().ready, "Provider fixture starts");
        java.lang.reflect.Field field = TranslationEngine.class.getDeclaredField("providers"); field.setAccessible(true);
        Map<TranslationEngine.Provider, TranslationEngine.CloudProvider> providers = (Map<TranslationEngine.Provider, TranslationEngine.CloudProvider>)field.get(engine);
        for (TranslationEngine.Provider profile : TranslationEngine.Provider.values()) providers.put(profile, (text, hint, cancellation) -> {
            cancellation.beforeRequest(); cancellation.requestStarted(); return new TranslationEngine.Result("Перевод", "en", false, profile.wireName, false, proof(profile.wireName)); });
        engine.setProvider(TranslationEngine.Provider.CHATGPT_SPEED);
        AtomicInteger calls = new AtomicInteger();
        providers.put(TranslationEngine.Provider.CHATGPT_SPEED, (text, hint, cancellation) -> { calls.incrementAndGet(); throw new TranslationException("Unavailable speed", "SPEED_UNAVAILABLE", 400, 0); });
        rejects(() -> engine.translate("Same isolated source", "en", 0).get(5, TimeUnit.SECONDS), "Speed errors stop after bounded exhaustion");
        check(calls.get() == 6, "Speed profile uses one initial plus five automatic attempts");
        engine.setProvider(TranslationEngine.Provider.CHATGPT);
        check(engine.translate("Same isolated source", "en", 0).get(1, TimeUnit.SECONDS).provider.equals("chatgpt"), "Speed failure does not poison ordinary Luna");
        check(store.cached(TranslationEngine.Provider.CHATGPT_SPEED, "Same isolated source") == null, "Ordinary cache does not masquerade as Speed");
        providers.put(TranslationEngine.Provider.CHATGPT, (text, hint, cancellation) -> { throw new TranslationException("Quota", QUOTA, 429, System.currentTimeMillis() + 60000); });
        CompletableFuture<TranslationEngine.Result> old = engine.translate("Quota source", "en", 0); awaitOrder(() -> engine.getState().active == 0, "Quota schedules a delayed retry");
        engine.setProvider(TranslationEngine.Provider.GOOGLE); rejects(() -> old.get(1, TimeUnit.SECONDS), "Provider switch cancels pending retry future immediately");
        check(engine.translate("Google after quota", "en", 0).get(1, TimeUnit.SECONDS).provider.equals("google"), "ChatGPT quota cooldown never blocks Google");
        engine.cancelPending();
    }
    private static void queue() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("bounded-retry-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null, 10);
        awaitOrder(() -> engine.getState().ready, "Retry fixture starts"); engine.setProvider(TranslationEngine.Provider.CHATGPT);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1); AtomicInteger calls = new AtomicInteger();
        engine.setChatGptProvider((text, hint, cancellation) -> { calls.incrementAndGet(); entered.countDown(); release.await(5, TimeUnit.SECONDS); cancellation.check(); return new TranslationEngine.Result("Перевод", "en", false, "chatgpt", false, proof("chatgpt")); });
        CompletableFuture<TranslationEngine.Result> a = engine.translate("Deduplicated original", "en", 0), b = engine.translate("Deduplicated original", "en", 1);
        check(entered.await(5, TimeUnit.SECONDS) && a == b, "Visible/prewarm requests share a single pending future"); release.countDown(); a.get(5, TimeUnit.SECONDS);
        check(calls.get() == 1 && engine.translate("Deduplicated original", "en", 0).get(1, TimeUnit.SECONDS).fromCache, "Completed duplicate uses cached verified output");
        engine.cancelPending();
        for (String code : Arrays.asList("NETWORK", "SIGN_IN_REQUIRED", "OPENAI_HTTP_ERROR", "INVALID_RESPONSE", "RUNTIME_COMPATIBILITY")) {
            AtomicInteger attempts = new AtomicInteger(); engine.setChatGptProvider((text, hint, cancellation) -> { attempts.incrementAndGet(); throw new TranslationException("Synthetic error", code, 400, 0); });
            CompletableFuture<TranslationEngine.Result> original = engine.translate("Exhaust " + code, "en", 0);
            rejects(() -> original.get(5, TimeUnit.SECONDS), "Each non-cancellation error completes exceptionally after exhaustion");
            check(attempts.get() == 6 && engine.getState().pending == 0 && engine.getState().errors == 1, "All error categories have exactly six attempts and no permanent pending row");
            check(engine.translate("Exhaust " + code, "en", 1) == original, "Re-rendering exhausted rows cannot reset their automatic retry budget");
            Thread.sleep(50); check(attempts.get() == 6, "No recovery probe resurrects exhausted rows forever"); engine.cancelPending();
        }
        AtomicInteger recovery = new AtomicInteger(); engine.setChatGptProvider((text, hint, cancellation) -> { if (recovery.incrementAndGet() <= 5) throw new TranslationException("Temporary", "NETWORK", 0, 0); return new TranslationEngine.Result("Восстановлено", "en", false, "chatgpt", false, proof("chatgpt")); });
        check(engine.translate("Last allowed recovery", "en", 0).get(5, TimeUnit.SECONDS).text.equals("Восстановлено") && recovery.get() == 6, "The fifth additional retry can still publish success into the original future");
        AtomicInteger cancelled = new AtomicInteger(); engine.setChatGptProvider((text, hint, cancellation) -> { cancelled.incrementAndGet(); throw new TranslationException("Cancelled", "CANCELLED", 0, 0); });
        rejects(() -> engine.translate("Do not retry cancelled", "en", 0).get(1, TimeUnit.SECONDS), "Cancellation finishes immediately"); Thread.sleep(50);
        check(cancelled.get() == 1, "Cancellation never schedules an automatic retry"); engine.cancelPending();
        AtomicInteger delayed = new AtomicInteger(); engine.setChatGptProvider((text, hint, cancellation) -> { delayed.incrementAndGet(); throw new TranslationException("Retry later", "RATE_LIMIT", 429, System.currentTimeMillis() + 2000); });
        CompletableFuture<TranslationEngine.Result> pending = engine.translate("Respect Retry After", "en", 0); awaitOrder(() -> delayed.get() == 1 && engine.getState().active == 0, "Rate-limit attempt becomes pending without occupying a slot");
        Thread.sleep(100); check(delayed.get() == 1 && !pending.isDone(), "Retry-After longer than the configured interval is respected"); engine.setEnabled(false); rejects(() -> pending.get(1, TimeUnit.SECONDS), "Disable cancels retry timer and original future"); Thread.sleep(100); check(delayed.get() == 1 && engine.getState().active == 0, "Disabled retry cannot leak a slot or restart");
    }
    @SuppressWarnings("unchecked")
    private static void googleOutageRecovery() throws Exception {
        TranslationStore store = new TranslationStore(Files.createTempDirectory("google-auto-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null);
        awaitOrder(() -> engine.getState().ready, "Google automatic retry starts");
        java.lang.reflect.Field field = TranslationEngine.class.getDeclaredField("providers"); field.setAccessible(true);
        Map<TranslationEngine.Provider, TranslationEngine.CloudProvider> providers = (Map<TranslationEngine.Provider, TranslationEngine.CloudProvider>)field.get(engine);
        List<Long> starts = Collections.synchronizedList(new ArrayList<>());
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancel) -> { starts.add(System.nanoTime()); throw new TranslationException("Synthetic challenge", "GOOGLE_CHALLENGE", 403, 0); });
        CompletableFuture<TranslationEngine.Result> future = engine.translate("Google budget source", "en", 0);
        rejects(() -> future.get(20, TimeUnit.SECONDS), "The default Google retry budget eventually stops");
        check(starts.size() == 6 && engine.getState().pending == 1 && engine.getState().active == 0 && engine.getState().recovering,
            "Actual default Google policy uses six attempts, then keeps access failure waiting for sparse automatic recovery");
        for (int i = 1; i < starts.size(); i++) check(TimeUnit.NANOSECONDS.toMillis(starts.get(i) - starts.get(i - 1)) >= 2950, "Each default retry waits at least three seconds");
        Thread.sleep(100); check(starts.size() == 6, "Google access recovery does not immediately start another six-request burst"); engine.cancelPending();
    }
    @SuppressWarnings("unchecked")
    private static void networkRecovery() throws Exception {
        for (TranslationEngine.Provider profile : TranslationEngine.Provider.values()) {
            TranslationStore store = new TranslationStore(Files.createTempDirectory("outage-recovery-").toFile());
            store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null, 20);
            awaitOrder(() -> engine.getState().ready, "Recovery fixture starts"); engine.setProvider(profile);
            java.lang.reflect.Field field = TranslationEngine.class.getDeclaredField("providers"); field.setAccessible(true);
            Map<TranslationEngine.Provider, TranslationEngine.CloudProvider> providers = (Map<TranslationEngine.Provider, TranslationEngine.CloudProvider>)field.get(engine);
            java.util.concurrent.atomic.AtomicBoolean online = new java.util.concurrent.atomic.AtomicBoolean();
            AtomicInteger calls = new AtomicInteger(); List<String> sent = Collections.synchronizedList(new ArrayList<>());
            providers.put(profile, (text, hint, cancel) -> {
                cancel.beforeRequest(); cancel.requestStarted(); calls.incrementAndGet(); sent.add(text);
                if (!online.get()) throw new TranslationException("No route to service", "NETWORK", 0, 0);
                return new TranslationEngine.Result("Восстановлено: " + text, "en", false, profile.wireName, false, proof(profile.wireName));
            });
            rejects(() -> engine.translate("Lost connection first", "en", 0).get(3, TimeUnit.SECONDS), "Initial bounded attempts still finish");
            int exhausted = calls.get(); check(exhausted == 6, "Outage initially uses six attempts");
            CompletableFuture<TranslationEngine.Result> later = engine.translate("Queued during outage", "en", 0);
            Thread.sleep(50);
            check(calls.get() == exhausted && !later.isDone(), "Fresh work waits behind the recovery check instead of restarting an outage storm");
            online.set(true);
            awaitOrder(() -> engine.cached("Lost connection first") != null, "Exhausted translation recovers after access returns without a network callback or manual click: " + profile);
            check(later.get(3, TimeUnit.SECONDS).text.startsWith("Восстановлено"), "Queued work automatically resumes after one successful probe");
            check(engine.getState().errors == 0 && engine.getState().pending == 0 && engine.getState().active == 0, "Recovery empties waiting state and network errors");
            check(sent.indexOf("Queued during outage") > sent.lastIndexOf("Lost connection first"), "One real failed post is the recovery probe before parked posts");
            engine.cancelPending();
        }
        TranslationStore store = new TranslationStore(Files.createTempDirectory("outage-controls-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine engine = new TranslationEngine(store, null, 20);
        awaitOrder(() -> engine.getState().ready, "Recovery control fixture starts");
        java.lang.reflect.Field field = TranslationEngine.class.getDeclaredField("providers"); field.setAccessible(true);
        Map<TranslationEngine.Provider, TranslationEngine.CloudProvider> providers = (Map<TranslationEngine.Provider, TranslationEngine.CloudProvider>)field.get(engine);
        AtomicInteger calls = new AtomicInteger();
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancel) -> { calls.incrementAndGet(); throw new TranslationException("DNS offline", "DNS_ERROR", 0, 0); });
        rejects(() -> engine.translate("Long outage", "en", 0).get(3, TimeUnit.SECONDS), "Long outage exhausts initial series");
        awaitOrder(() -> calls.get() == 7, "One failed recovery probe is sent");
        List<CompletableFuture<TranslationEngine.Result>> queued = new ArrayList<>();
        for (int index = 0; index < 12; index++) queued.add(engine.translate("Parked outage " + index, "en", 0));
        Thread.sleep(100); check(calls.get() == 7 && engine.getState().recovering, "Continued outage backs off and parks newly loaded rows without a burst");
        engine.setEnabled(false);
        for (CompletableFuture<?> pending : queued) rejects(() -> pending.get(1, TimeUnit.SECONDS), "Disable cancels parked row");
        Thread.sleep(250); check(calls.get() == 7 && !engine.getState().recovering && engine.getState().pending == 0, "Disable invalidates delayed recovery timer");
        engine.setEnabled(true);
        AtomicInteger permanent = new AtomicInteger();
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancel) -> { permanent.incrementAndGet(); throw new TranslationException("Bad request", "OPENAI_HTTP_ERROR", 400, 0); });
        rejects(() -> engine.translate("Permanent request", "en", 0).get(3, TimeUnit.SECONDS), "Permanent request exhausts usual retries");
        Thread.sleep(250); check(permanent.get() == 6 && !engine.getState().recovering && engine.getState().errors == 1,
            "Permanent HTTP400 stays finite, distinct from connection recovery");
        engine.cancelPending();
        java.util.concurrent.atomic.AtomicBoolean recovered = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicInteger throttled = new AtomicInteger(); List<Long> times = Collections.synchronizedList(new ArrayList<>());
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancel) -> {
            int attempt = throttled.incrementAndGet(); times.add(System.nanoTime());
            if (!recovered.get()) throw new TranslationException("Too many", "RATE_LIMIT", 429, System.currentTimeMillis() + (attempt == 6 ? 350 : 25));
            return new TranslationEngine.Result("После лимита", "en", false, "google", false, proof("google"));
        });
        rejects(() -> engine.translate("Provider rate limit", "en", 0).get(3, TimeUnit.SECONDS), "429 initial bounded series completes");
        recovered.set(true); Thread.sleep(200);
        check(throttled.get() == 6, "Automatic recovery obeys Retry-After beyond ordinary retry interval");
        awaitOrder(() -> engine.cached("Provider rate limit") != null, "Rate-limit reset resumes translation automatically");
        check(throttled.get() == 7 && TimeUnit.NANOSECONDS.toMillis(times.get(6) - times.get(5)) >= 330, "Exactly one rate-limit probe happens after the service deadline");
        engine.cancelPending();
        AtomicInteger earlyCalls = new AtomicInteger(), lateCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean deadlineOnline = new java.util.concurrent.atomic.AtomicBoolean();
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancel) -> {
            int attempt = (text.equals("Early network failure") ? earlyCalls : lateCalls).incrementAndGet();
            if (attempt <= 6) {
                if (text.equals("Late reset deadline") && attempt == 6) {
                    Thread.sleep(40);
                    throw new TranslationException("Provider resets later", "RATE_LIMIT", 429, System.currentTimeMillis() + 350);
                }
                throw new TranslationException("Temporary route failure", "NETWORK", 0, 0);
            }
            if (!deadlineOnline.get()) throw new TranslationException("Still unavailable", "NETWORK", 0, 0);
            return new TranslationEngine.Result("После общего ограничения", "en", false, "google", false, proof("google"));
        });
        CompletableFuture<?> earlyFailure = engine.translate("Early network failure", "en", 0);
        CompletableFuture<?> lateDeadline = engine.translate("Late reset deadline", "en", 0);
        rejects(() -> earlyFailure.get(3, TimeUnit.SECONDS), "First exhausted job starts the recovery timer");
        rejects(() -> lateDeadline.get(3, TimeUnit.SECONDS), "A later concurrent final attempt supplies a later reset deadline");
        deadlineOnline.set(true); Thread.sleep(200);
        check(earlyCalls.get() == 6 && lateCalls.get() == 6,
            "A final concurrent Retry-After extends an already scheduled provider recovery probe");
        awaitOrder(() -> engine.cached("Early network failure") != null && engine.cached("Late reset deadline") != null,
            "Both rows recover after the latest concurrent service deadline");
        engine.cancelPending();
        CountDownLatch probeEntered = new CountDownLatch(1), releaseProbe = new CountDownLatch(1);
        AtomicInteger probes = new AtomicInteger();
        providers.put(TranslationEngine.Provider.GOOGLE, (text, hint, cancel) -> {
            if (probes.incrementAndGet() <= 6) throw new TranslationException("Connection lost", "NETWORK", 0, 0);
            probeEntered.countDown();
            while (releaseProbe.getCount() > 0) try { releaseProbe.await(20, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            return new TranslationEngine.Result("Obsolete probe", "en", false, "google", false, proof("google"));
        });
        rejects(() -> engine.translate("Obsolete recovery", "en", 0).get(3, TimeUnit.SECONDS), "Recovery cancellation fixture exhausts");
        check(probeEntered.await(1, TimeUnit.SECONDS), "Recovery probe is actually in flight");
        engine.setChatGptProvider((text, hint, cancel) -> new TranslationEngine.Result("Другой переводчик", "en", false, "chatgpt", false, proof("chatgpt")));
        engine.setProvider(TranslationEngine.Provider.CHATGPT);
        check(engine.translate("Other provider", "en", 0).get(1, TimeUnit.SECONDS).text.equals("Другой переводчик"), "An obsolete blocked probe cannot hold slots in another provider");
        releaseProbe.countDown(); Thread.sleep(100);
        check(store.cached(TranslationEngine.Provider.GOOGLE, "Obsolete recovery") == null && !engine.getState().recovering,
            "A late obsolete probe cannot publish a translation or resume the selected provider");
        engine.cancelPending();
        Map<String, AtomicInteger> offlineAttempts = new ConcurrentHashMap<>();
        CountDownLatch finalAttempts = new CountDownLatch(2), allowDenial = new CountDownLatch(1);
        CountDownLatch denial = new CountDownLatch(1);
        engine.setChatGptProvider((text, hint, cancel) -> {
            if (!text.equals("A new row while recovering")) {
                int attempt = offlineAttempts.computeIfAbsent(text, unused -> new AtomicInteger()).incrementAndGet();
                if (attempt <= 6) {
                    if (attempt == 6) {
                        finalAttempts.countDown();
                        if (!finalAttempts.await(2, TimeUnit.SECONDS)) throw new AssertionError("Both sources must finish six failed attempts");
                    }
                    throw new TranslationException("Connection lost", "NETWORK", 0, 0);
                }
            }
            if (!allowDenial.await(2, TimeUnit.SECONDS)) throw new AssertionError("Recovery probe was not released");
            if (text.equals("A new row while recovering")) denial.countDown();
            throw new TranslationException("Sign in required", "SIGN_IN_REQUIRED", 0, 0);
        });
        CompletableFuture<?> offlineOne = engine.translate("First offline source", "en", 0);
        CompletableFuture<?> offlineTwo = engine.translate("Second offline source", "en", 0);
        rejects(() -> offlineOne.get(3, TimeUnit.SECONDS), "First source reaches recovery");
        rejects(() -> offlineTwo.get(3, TimeUnit.SECONDS), "Second source reaches recovery");
        CompletableFuture<TranslationEngine.State> firstProbeSettled = new CompletableFuture<>();
        engine.addListener(state -> { if (state.errors > 0) firstProbeSettled.complete(state); });
        CompletableFuture<?> queuedDenial = engine.translate("A new row while recovering", "en", 0);
        allowDenial.countDown();
        check(!firstProbeSettled.get(2, TimeUnit.SECONDS).recovering && denial.await(1, TimeUnit.SECONDS),
            "Definite sign-in denial ends connection waiting for all queued posts without probing other failed sources");
        rejects(() -> queuedDenial.get(2, TimeUnit.SECONDS), "Queued post receives the actual authorization error");
        engine.cancelPending();
    }
    private static void googleTransport(boolean chunksOnly) throws Exception {
        AtomicInteger connections = new AtomicInteger(); java.util.concurrent.atomic.AtomicBoolean slow = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean holdHeaders = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicInteger chunkFailure = new AtomicInteger(1);
        List<String> chunks = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch initiated = new CountDownLatch(5);
        URL.setURLStreamHandlerFactory(protocol -> "https".equals(protocol) ? new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                connections.incrementAndGet();
                String query = URLDecoder.decode(url.getQuery().split("&q=", 2)[1], StandardCharsets.UTF_8);
                return new HttpURLConnection(url) {
                    volatile boolean disconnected;
                    public void connect() { if (holdHeaders.get()) initiated.countDown(); }
                    public boolean usingProxy() { return false; }
                    public void disconnect() { disconnected = true; }
                    public int getResponseCode() throws IOException {
                        if (query.startsWith("Fragment Alpha") || query.startsWith("Fragment Beta")) {
                            chunks.add(query.startsWith("Fragment Alpha") ? "Alpha" : "Beta");
                            if (query.startsWith("Fragment Beta") && chunkFailure.getAndDecrement() > 0) return 503;
                        }
                        if (holdHeaders.get()) try { if (!initiated.await(2, TimeUnit.SECONDS)) throw new IOException("A previous request kept its order gate until response headers"); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                        return 200;
                    }
                    public String getContentType() { return "application/json"; }
                    public InputStream getInputStream() {
                        if (!slow.get()) return new ByteArrayInputStream("[[[\"Перевод\",\"Hello\"]],null,\"en\"]".getBytes(StandardCharsets.UTF_8));
                        return new InputStream() {
                            @Override public int read() throws IOException { byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0]; }
                            @Override public int read(byte[] target, int offset, int length) throws IOException {
                                if (disconnected) throw new IOException("Absolute network deadline closed the fixture");
                                try { Thread.sleep(5); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                                target[offset] = ' '; return 1;
                            }
                        };
                    }
                };
            }
        } : null);
        TranslationStore store = new TranslationStore(Files.createTempDirectory("google-deadline-").toFile());
        store.history().get(5, TimeUnit.SECONDS); TranslationEngine fastEngine = new TranslationEngine(store, null, 20);
        awaitOrder(() -> fastEngine.getState().ready, "Actual Google transport starts");
        slow.set(false);
        String longSource = "Fragment Alpha " + "a".repeat(984) + "\nFragment Beta";
        TranslationEngine.Result assembled = fastEngine.translate(longSource, "en", 0).get(3, TimeUnit.SECONDS);
        check("Перевод\nПеревод".equals(assembled.text) && assembled.evidence.chunks == 2, "Retry publishes the full two-fragment translation and accurate evidence");
        check(chunks.equals(Arrays.asList("Alpha", "Beta", "Beta")), "Successful long-post segments are not sent again when a later segment fails");
        fastEngine.cancelPending();
        if (chunksOnly) return;
        slow.set(true);
        connections.set(0);
        TranslationEngine engine = new TranslationEngine(store, null);
        awaitOrder(() -> engine.getState().ready, "Actual default Google transport starts");
        long start = System.nanoTime(); CompletableFuture<TranslationEngine.Result> delayed = engine.translate("Actual slow-drip Google source", "en", 0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while ((engine.getState().error == null || !engine.getState().error.contains("NETWORK_TIMEOUT")) && System.nanoTime() < deadline) Thread.sleep(10);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        check(engine.getState().error != null && engine.getState().error.contains("NETWORK_TIMEOUT") && elapsed >= 34000 && elapsed < 40000,
            "Actual Google slow-drip attempt exits at the absolute 35-second deadline");
        check(connections.get() == 1 && engine.getState().active == 0 && !delayed.isDone(), "Timeout releases its physical slot while the original future waits for a bounded outer retry");
        engine.cancelPending(); rejects(() -> delayed.get(1, TimeUnit.SECONDS), "Cancellation removes the pending timeout retry");
        slow.set(false); engine.retryFailed();
        check("Перевод".equals(engine.translate("Google source after hung stream", "en", 0).get(5, TimeUnit.SECONDS).text),
            "A completed timeout leaves the actual Google transport usable for following translations");
        holdHeaders.set(true);
        List<TranslationSource.Post> batch = new ArrayList<>();
        for (int index = 0; index < 5; index++) batch.add(new TranslationSource.Post("delayed-headers-" + index, "Google delayed headers " + index, "en", false, Collections.emptyList()));
        List<CompletableFuture<TranslationEngine.Result>> concurrent = engine.translateBatch(batch);
        check(initiated.await(1, TimeUnit.SECONDS), "Five actual Google connection initiations pass the order gate while the first response headers remain unavailable");
        for (CompletableFuture<TranslationEngine.Result> future : concurrent) check("Перевод".equals(future.get(3, TimeUnit.SECONDS).text), "Concurrent Google response completes independently");
        engine.cancelPending();
    }
    private static void loopback() throws Exception {
        ChatGptProvider.LoopbackCallback callback = new ChatGptProvider.LoopbackCallback("expected", 3000);
        CompletableFuture<Map<String, String>> received = CompletableFuture.supplyAsync(() -> { try { return callback.await(); } catch (Exception error) { throw new CompletionException(error); } });
        URI uri = URI.create(callback.redirectUri);
        for (String query : new String[]{"state=wrong&code=evil", "state=expected&code=own&client_id=own-client"}) {
            try (Socket socket = new Socket("127.0.0.1", uri.getPort())) {
                String request = "GET /auth/callback?" + query + " HTTP/1.1\r\nHost: 127.0.0.1:" + uri.getPort() + "\r\n\r\n";
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII)); socket.setSoTimeout(3000);
                if (query.startsWith("state=expected")) {
                    check("own".equals(received.get(5, TimeUnit.SECONDS).get("code")), "Bad loopback request cannot consume real login");
                    socket.setSoTimeout(100);
                    try { socket.getInputStream().read(); throw new AssertionError("Browser confirmation was premature"); }
                    catch (java.net.SocketTimeoutException expected) { checks++; }
                    callback.complete(true, "Session saved"); socket.setSoTimeout(3000);
                }
                socket.getInputStream().read(new byte[1024]);
            }
        }
        callback.close();
    }
}
