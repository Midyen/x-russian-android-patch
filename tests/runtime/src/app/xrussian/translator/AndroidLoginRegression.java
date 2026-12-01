package app.xrussian.translator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLHandshakeException;

/**
 * Guards the reported false browser confirmation and logout racing a committed
 * login/refresh. Runs the real provider and loopback with fake own Store/Transport;
 * no real account, Android device, external browser or remote network is used.
 */
public final class AndroidLoginRegression {
    private static final long NOW = 1_791_260_000_000L;
    private static final String ISSUED_CLIENT = "public-fixture-issued-client";
    private static final String OLD_CLIENT = "public-fixture-old-client";
    private static final String ACCESS_B = "public-fixture-access-B";
    private static final String REFRESH_B = "public-fixture-refresh-B";
    private static final String DENIED = "chatpass_v2_scope_not_authorized";
    private static final String PRIVATE_MARKER = "private-fixture-token-DO-NOT-DISPLAY";
    private static final String QUOTA = "subscription_sharing_usage_limit_exceeded";
    private static final String PUBLIC_ORIGINAL = "Public original body\nThe complete final line";
    private static final AtomicInteger checks = new AtomicInteger();
    private static int scenarios, failures;
    private static KeyPair rsa;

    interface Checked { void run() throws Exception; }
    private static void check(boolean condition, String label) {
        checks.incrementAndGet();
        if (!condition) throw new AssertionError(label);
    }
    private static void scenario(String name, Checked action) {
        scenarios++;
        try { action.run(); System.out.println("PASS " + name); }
        catch (Throwable failure) {
            failures++;
            System.out.println("FAIL " + name + ": " + failure.getClass().getSimpleName() + " " + failure.getMessage());
            failure.printStackTrace(System.out);
        }
    }
    public static void main(String[] args) throws Exception {
        String expectedProduction = System.getProperty("xrt.production.classPath");
        if (expectedProduction != null) {
            java.nio.file.Path production = Paths.get(expectedProduction).toRealPath();
            for (Class<?> actual : Arrays.asList(ChatGptProvider.class, OpenAiResponseReader.class, TranslationEngine.class,
                    TranslationStore.class, RequestDiagnostic.class, SecureAuthStore.class))
                check(Paths.get(actual.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath().equals(production),
                        "Actual production release class is first: " + actual.getSimpleName());
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048);
        rsa = generator.generateKeyPair();
        scenario("Loopback rejects bad state immediately and holds valid callback until completion", AndroidLoginRegression::loopback);
        scenario("Token HTTP 403 remains visible after provider restart and browser never claims success", AndroidLoginRegression::persistedFailure);
        scenario("Verified RS256 OAuth persists scopes and tokens before browser confirms success", AndroidLoginRegression::committedSuccess);
        scenario("Logout during final login save revokes the newly committed registration", AndroidLoginRegression::loginLogoutRace);
        scenario("Logout during refresh save revokes the newly rotated token", AndroidLoginRegression::refreshLogoutRace);
        scenario("Registration save timeout preserves issued client and permits same-registration retry", AndroidLoginRegression::registrationTimeout);
        scenario("Cancelled foreground-readiness intent never opens browser or exchanges a code", AndroidLoginRegression::cancelledIntent);
        scenario("DNS transport failures and nested causes remain distinct and private", () -> {
            transportFailure("DNS_ERROR", new UnknownHostException(PRIVATE_MARKER));
            transportFailure("DNS_ERROR", new IOException(PRIVATE_MARKER, new UnknownHostException(PRIVATE_MARKER)));
        });
        scenario("Connect failures remain distinct and private", () -> transportFailure("CONNECT_ERROR", new ConnectException(PRIVATE_MARKER)));
        scenario("Socket timeout remains distinct and private", () -> transportFailure("NETWORK_TIMEOUT", new SocketTimeoutException(PRIVATE_MARKER)));
        scenario("TLS failure remains distinct and private", () -> transportFailure("TLS_ERROR", new SSLHandshakeException(PRIVATE_MARKER)));
        scenario("Other IO failure remains a private network error", () -> transportFailure("NETWORK_ERROR", new IOException(PRIVATE_MARKER)));
        scenario("Unexpected runtime failure is not mislabeled as a network error", () -> transportFailure("INVALID_RESPONSE", new IllegalStateException(PRIVATE_MARKER)));
        scenario("Provider accepts verified SSE and wrapped JSON despite incorrect MIME, preserving exact request and proof", AndroidLoginRegression::providerCompletions);
        scenario("Ordinary Luna Light omits Fast and preserves actual server model, effort and tier evidence", AndroidLoginRegression::providerFastMode);
        scenario("Speed has a separate strict priority profile, verified cache and six concurrent starts", AndroidLoginRegression::providerSpeedMode);
        scenario("A translation HTTP401 refreshes the rejected token without opening OAuth again", AndroidLoginRegression::providerRefreshAfter401);
        scenario("A cancelled late HTTP401 cannot install a rejection gate for a newer translation", AndroidLoginRegression::providerCancelled401);
        scenario("Structured server rejection keeps truthful diagnostics without claiming an unrequested Fast profile", AndroidLoginRegression::providerRejectedFastParameter);
        scenario("HTTP400 null-code and validation detail errors retain safe field metadata and stop repeated inference", AndroidLoginRegression::providerBadRequests);
        scenario("Provider never caches HTML, partial streams or unverified JSON as translations", AndroidLoginRegression::providerRejects);
        scenario("HTTP200 quota failures pause the feed without cache or secret leakage", AndroidLoginRegression::providerQuota);
        scenario("Cancellation and inference deadline close a blocked stream without publishing partial output", AndroidLoginRegression::providerReadCancellation);
        scenario("A precancelled request leaves no tracked Abort and performs no transport work", AndroidLoginRegression::precancelledRequest);
        System.out.println((failures == 0 ? "PASS" : "FAIL") + ": " + (scenarios - failures) + "/" + scenarios
                + " scenarios; " + checks.get() + " login regression checks");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static ChatGptProvider provider(MemoryStore store, MockTransport transport) {
        return new ChatGptProvider(store, transport, () -> NOW, Runnable::run, false, 5000, 5000, 15000);
    }
    private static void latch(CountDownLatch value, String label) throws Exception {
        check(value.await(5, TimeUnit.SECONDS), label);
    }
    private static TranslationException failed(Future<?> future, String label) throws Exception {
        try { future.get(5, TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException expected) {
            check(expected.getCause() instanceof TranslationException, label + " gives a public failure");
            return (TranslationException) expected.getCause();
        }
        throw new AssertionError(label + " unexpectedly succeeded");
    }
    private static void noBrowserResponse(Socket socket, String label) throws Exception {
        socket.setSoTimeout(150);
        try { int value = socket.getInputStream().read(); throw new AssertionError(label + ": byte/EOF before verified commit " + value); }
        catch (SocketTimeoutException expected) { checks.incrementAndGet(); }
        finally { socket.setSoTimeout(5000); }
    }
    private static String browserResponse(Socket socket) throws Exception {
        socket.setSoTimeout(5000);
        return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
    private static void send(Socket socket, URI redirect, String query) throws Exception {
        String request = "GET " + redirect.getRawPath() + "?" + query + " HTTP/1.1\r\nHost: 127.0.0.1:"
                + redirect.getPort() + "\r\n\r\n";
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII)); socket.getOutputStream().flush();
    }

    private static void loopback() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ChatGptProvider.LoopbackCallback listener = new ChatGptProvider.LoopbackCallback("public-expected-state", 8000)) {
            Future<Map<String, String>> accepted = executor.submit(listener::await);
            URI redirect = URI.create(listener.redirectUri);
            try (Socket bad = new Socket("127.0.0.1", redirect.getPort())) {
                send(bad, redirect, "state=wrong&code=public-code");
                check(browserResponse(bad).startsWith("HTTP/1.1 400 "), "Bad state is rejected immediately");
            }
            check(!accepted.isDone(), "Bad state does not consume valid login");
            try (Socket valid = new Socket("127.0.0.1", redirect.getPort())) {
                send(valid, redirect, "state=public-expected-state&code=public-code&client_id=" + ISSUED_CLIENT);
                check("public-code".equals(accepted.get(5, TimeUnit.SECONDS).get("code")), "Valid callback reaches provider");
                noBrowserResponse(valid, "Callback alone must not confirm login");
                listener.complete(false, "Synthetic verification failed <script>public</script>");
                String page = browserResponse(valid);
                check(page.contains("<h1>Вход не завершён</h1>") && !page.contains("<h1>Вход выполнен</h1>"), "Failure completion has an honest title");
                check(page.contains("&lt;script&gt;public&lt;/script&gt;") && !page.contains("<script>"), "Failure is escaped, never executable HTML");
            }
        } finally { executor.shutdownNow(); }
    }

    private static void persistedFailure() throws Exception {
        MemoryStore store = new MemoryStore(null, false);
        MockTransport transport = new MockTransport(); transport.denyExchange = true; transport.blockExchange = true;
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ChatGptProvider current = provider(store, transport);
        try (MockBrowser browser = new MockBrowser(transport)) {
            Future<ChatGptProvider.AuthStatus> login = executor.submit(() -> current.login(true, browser));
            latch(transport.exchangeEntered, "Code exchange started after valid callback");
            noBrowserResponse(browser.socket, "No success while token exchange is pending");
            transport.exchangeRelease.countDown();
            TranslationException failure = failed(login, "Denied token exchange");
            check(failure.status == 403 && DENIED.equals(failure.code), "HTTP status and specific exchange error remain available");
            String page = browserResponse(browser.socket);
            check(page.contains("<h1>Вход не завершён</h1>") && !page.contains("<h1>Вход выполнен</h1>"), "403 is not a successful browser login");
            check(page.contains("HTTP 403") && page.contains(DENIED), "Browser page explains exchange status and code");
            check("token_exchange".equals(store.snapshot().getJSONObject("lastLoginFailure").getString("stage")), "Failure stage is persisted");
            ChatGptProvider restarted = provider(store, new MockTransport());
            try {
                ChatGptProvider.AuthStatus status = restarted.status();
                check(!status.signedIn, "Restart does not invent signed-in state");
                check(status.error != null && status.error.contains("Обмен кода входа")
                        && status.error.contains("HTTP 403") && status.error.contains(DENIED), "Restart retains visible stage, HTTP status and error code");
            } finally { restarted.close(); }
        } finally { transport.exchangeRelease.countDown(); store.release.countDown(); current.close(); executor.shutdownNow(); }
    }

    private static void committedSuccess() throws Exception {
        MemoryStore store = new MemoryStore(null, true); MockTransport transport = new MockTransport();
        ExecutorService executor = Executors.newSingleThreadExecutor(); ChatGptProvider current = provider(store, transport);
        try (MockBrowser browser = new MockBrowser(transport)) {
            Future<ChatGptProvider.AuthStatus> login = executor.submit(() -> current.login(true, browser));
            latch(store.committing, "Verified credentials reach the final store save");
            check(!record(store.snapshot(), ISSUED_CLIENT).has("idToken"), "Unfinished save is not a persisted session");
            noBrowserResponse(browser.socket, "Browser waits for final verified commit");
            store.release.countDown();
            ChatGptProvider.AuthStatus result = login.get(5, TimeUnit.SECONDS);
            check(result.signedIn && result.planEnabled, "Verified login grants the explicit plan scopes");
            check(result.modelAvailable == null, "Successful OAuth does not pretend that inference model was verified");
            check("model_check_pending".equals(result.status), "Unknown model is an honest pending status without nullable-Boolean crash");
            check(transport.modelsCalls == 0, "OAuth commit does not depend on an optional model catalogue request");
            JSONObject saved = record(store.snapshot(), ISSUED_CLIENT);
            check(ACCESS_B.equals(saved.optString("accessToken")) && REFRESH_B.equals(saved.optString("refreshToken"))
                    && saved.optString("idToken").split("\\.").length == 3, "Full credentials persist only after signed identity validation");
            check(saved.getJSONArray("scopes").toString().contains("chatgpt.tokens.use.direct")
                    && saved.getJSONArray("scopes").toString().contains("resource.invoke"), "Direct invocation scopes are persisted");
            check("public-subject".equals(saved.optString("subject")), "Verified JWT subject is persisted");
            check(browserResponse(browser.socket).contains("<h1>Вход выполнен</h1>"), "Browser confirms after the successful commit");
            MockTransport restartedTransport = new MockTransport();
            ChatGptProvider restarted = provider(store, restartedTransport);
            try {
                ChatGptProvider.AuthStatus restored = restarted.status();
                check(restored.signedIn, "A new provider reads the committed signed-in session");
                check(restored.modelAvailable == null && "model_check_pending".equals(restored.status), "An unlisted model remains pending after session reload without failing login");
                check(restartedTransport.modelsCalls == 1, "Explicit status may query the catalogue once after reload");
            }
            finally { restarted.close(); }
        } finally { store.release.countDown(); current.close(); executor.shutdownNow(); }
    }

    private static void loginLogoutRace() throws Exception {
        MemoryStore store = new MemoryStore(oldSession(false), true); MockTransport transport = new MockTransport();
        ExecutorService executor = Executors.newFixedThreadPool(2); ChatGptProvider current = provider(store, transport);
        try (MockBrowser browser = new MockBrowser(transport)) {
            Future<ChatGptProvider.AuthStatus> login = executor.submit(() -> current.login(true, browser));
            latch(store.committing, "New registration commit is blocked at the real Store boundary");
            AtomicReference<Thread> logoutThread = new AtomicReference<>();
            Future<ChatGptProvider.AuthStatus> logout = executor.submit(() -> { logoutThread.set(Thread.currentThread()); return current.signOut(); });
            check(browser.socket.getInputStream().read() == -1, "Logout cancels browser confirmation while save is pending");
            waitLogoutBlocked(logoutThread);
            store.release.countDown();
            check("AUTH_CANCELLED".equals(failed(login, "Superseded login").code), "Superseded login cannot report success");
            ChatGptProvider.AuthStatus signedOut = logout.get(5, TimeUnit.SECONDS);
            check(!signedOut.signedIn && Boolean.TRUE.equals(signedOut.remoteRevocationConfirmed), "Logout confirms server revocation and local sign-out");
            check(transport.revoked.contains(REFRESH_B), "Logout revokes newly committed B, not just stale A");
            JSONObject finalRecord = record(store.snapshot(), ISSUED_CLIENT);
            check(!finalRecord.has("accessToken") && !finalRecord.has("refreshToken") && !finalRecord.has("idToken"), "Newly committed credentials are removed locally");
        } finally { store.release.countDown(); current.close(); executor.shutdownNow(); }
    }

    private static void refreshLogoutRace() throws Exception {
        MemoryStore store = new MemoryStore(oldSession(true), true); MockTransport transport = new MockTransport();
        ExecutorService executor = Executors.newFixedThreadPool(2); ChatGptProvider current = provider(store, transport);
        try {
            Future<ChatGptProvider.AuthStatus> refresh = executor.submit(() -> { return current.refresh(); });
            latch(store.committing, "Rotated token reaches the blocked final refresh save");
            AtomicReference<Thread> logoutThread = new AtomicReference<>();
            Future<ChatGptProvider.AuthStatus> logout = executor.submit(() -> { logoutThread.set(Thread.currentThread()); return current.signOut(); });
            waitLogoutBlocked(logoutThread);
            store.release.countDown();
            check(!refresh.get(5, TimeUnit.SECONDS).signedIn, "Cancelled refresh cannot publish signed-in state");
            ChatGptProvider.AuthStatus signedOut = logout.get(5, TimeUnit.SECONDS);
            check(!signedOut.signedIn && Boolean.TRUE.equals(signedOut.remoteRevocationConfirmed), "Refresh race finishes signed out with revocation confirmed");
            check(transport.revoked.contains(REFRESH_B), "Logout revokes rotated B, not stale refresh token A");
            JSONObject finalRecord = record(store.snapshot(), OLD_CLIENT);
            check(!finalRecord.has("accessToken") && !finalRecord.has("refreshToken") && !finalRecord.has("idToken"), "Rotated credentials do not survive local logout");
        } finally { store.release.countDown(); current.close(); executor.shutdownNow(); }
    }

    private static void registrationTimeout() throws Exception {
        MemoryStore store = new MemoryStore(null, false, true);
        MockTransport transport = new MockTransport();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ChatGptProvider current = new ChatGptProvider(store, transport, () -> NOW, Runnable::run, false, 5000, 5000, 1200);
        try (MockBrowser browser = new MockBrowser(transport)) {
            Future<ChatGptProvider.AuthStatus> login = executor.submit(() -> current.login(true, browser));
            latch(store.committing, "Issued registration reaches the blocked initial save");
            noBrowserResponse(browser.socket, "Registration alone must not confirm login");
            String cancelledPage = browserResponse(browser.socket);
            check(!cancelledPage.contains("<h1>Вход выполнен</h1>"), "Deadline cannot falsely confirm an unfinished registration");
            check(!login.isDone(), "Callback deadline does not invent an uncommitted registration result");
            store.release.countDown();
            check("AUTH_TIMEOUT".equals(failed(login, "Registration deadline").code), "Deadline is reported as AUTH_TIMEOUT, not user cancellation");
            JSONObject saved = store.snapshot();
            check(ISSUED_CLIENT.equals(saved.getString("activeClientId")) && !record(saved, ISSUED_CLIENT).has("idToken"), "Committed issued client remains selected without inventing verified credentials");
            JSONObject failure = saved.getJSONObject("lastLoginFailure");
            check("registration".equals(failure.getString("stage")) && "AUTH_TIMEOUT".equals(failure.getString("code")), "Registration stage and timeout are persisted with the issued client");
            ChatGptProvider.AuthStatus timedOut = current.status();
            check(!timedOut.signedIn && timedOut.error != null && timedOut.error.contains("AUTH_TIMEOUT"), "Timeout remains visible in signed-out status");
            try (MockBrowser retryBrowser = new MockBrowser(transport)) {
                ChatGptProvider.AuthStatus retry = current.login(false, retryBrowser);
                check(ISSUED_CLIENT.equals(retryBrowser.authorization.get("client_id")), "Retry reuses the issued registration instead of another dynamic client");
                check(retry.signedIn && retry.planEnabled && retry.modelAvailable == null, "A verified retry succeeds without a second registration or fake model confirmation");
                check(browserResponse(retryBrowser.socket).contains("<h1>Вход выполнен</h1>"), "Only the completed retry confirms browser login");
            }
        } finally { store.release.countDown(); current.close(); executor.shutdownNow(); }
    }

    private static void transportFailure(String expectedCode, Exception rawFailure) throws Exception {
        MemoryStore store = new MemoryStore(null, false);
        MockTransport transport = new MockTransport(); transport.tokenFailure = rawFailure;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ChatGptProvider current = provider(store, transport);
        try (MockBrowser browser = new MockBrowser(transport)) {
            Future<ChatGptProvider.AuthStatus> login = executor.submit(() -> current.login(true, browser));
            TranslationException failure = failed(login, "Synthetic transport failure");
            check(expectedCode.equals(failure.code) && failure.status == 0, "Transport keeps its exact public category without inventing an HTTP response");
            check(failure.getMessage() != null && !failure.getMessage().contains(PRIVATE_MARKER)
                    && !failure.diagnostic().contains(PRIVATE_MARKER), "Raw transport exception details never enter public errors");
            String page = browserResponse(browser.socket);
            check(page.contains("<h1>Вход не завершён</h1>") && !page.contains("<h1>Вход выполнен</h1>"), "Failed connection never confirms browser login");
            check(page.contains(expectedCode) && !page.contains(PRIVATE_MARKER), "Browser explains the classified failure without leaking the raw exception");
            JSONObject saved = store.snapshot(), storedFailure = saved.getJSONObject("lastLoginFailure");
            check("token_exchange".equals(storedFailure.getString("stage")) && expectedCode.equals(storedFailure.getString("code"))
                    && storedFailure.getInt("httpStatus") == 0, "Persistent failure keeps stage and transport category");
            check(!saved.toString().contains(PRIVATE_MARKER), "Raw exception details are never written to the durable auth store");
            check(transport.tokenCalls.get() == 1 && !record(saved, ISSUED_CLIENT).has("idToken"), "One failed exchange does not invent a session or retry the single-use code");
            ChatGptProvider restarted = provider(store, new MockTransport());
            try {
                ChatGptProvider.AuthStatus status = restarted.status();
                check(!status.signedIn && status.error != null && status.error.contains(expectedCode)
                        && !status.error.contains(PRIVATE_MARKER), "A fresh provider retains only the private public-category diagnostic");
            } finally { restarted.close(); }
        } finally { current.close(); executor.shutdownNow(); }
    }

    private static void cancelledIntent() throws Exception {
        MemoryStore store = new MemoryStore(null, false);
        MockTransport transport = new MockTransport();
        ChatGptProvider current = provider(store, transport);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch intentPrepared = new CountDownLatch(1), readinessCompleted = new CountDownLatch(1);
        try (MockBrowser browser = new MockBrowser(transport)) {
            Future<ChatGptProvider.AuthStatus> oldIntent = executor.submit(() -> {
                // An external preparation latch models delayed foreground readiness only;
                // this does not claim to run Android's actual service/Activity lifecycle.
                long capturedIntent = 0;
                intentPrepared.countDown();
                if (!readinessCompleted.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test did not release prepared intent");
                return current.login(true, browser, capturedIntent);
            });
            latch(intentPrepared, "Login intent was captured before deferred setup");
            check(!current.signOut().signedIn, "Cancel completes before old preparation is allowed to resume");
            readinessCompleted.countDown();
            check("AUTH_CANCELLED".equals(failed(oldIntent, "Cancelled prepared login").code), "Locked login setup rejects the intent cancelled during readiness");
            check(browser.opens.get() == 0 && transport.totalCalls.get() == 0, "Cancelled intent opens no browser and performs no transport request");
            check(!current.status().signingIn && store.snapshot().getJSONArray("registrations").length() == 0, "Cancelled readiness does not leave a busy flag or issued registration");
            try (MockBrowser freshBrowser = new MockBrowser(transport)) {
                ChatGptProvider.AuthStatus fresh = current.login(true, freshBrowser);
                check(fresh.signedIn && !fresh.signingIn && freshBrowser.opens.get() == 1 && transport.tokenCalls.get() == 1,
                        "A newly initiated login on the same provider still succeeds once");
                check(browserResponse(freshBrowser.socket).contains("<h1>Вход выполнен</h1>"), "Only a fresh completed intent may confirm login");
            }
        } finally { readinessCompleted.countDown(); current.close(); executor.shutdownNow(); }
    }

    private static JSONObject inferenceWrapper(String status) throws Exception {
        JSONObject response = new JSONObject().put("status", status).put("model", ChatGptProvider.MODEL).put("id", "resp_public_fixture")
                .put("reasoning", new JSONObject().put("effort", "low")).put("service_tier", "default").put("output", new JSONArray().put(new JSONObject()
                        .put("type", "message").put("role", "assistant").put("status", "completed").put("content", new JSONArray()
                                .put(new JSONObject().put("type", "output_text").put("text", "Привет 😀\nПоследняя строка")))));
        return new JSONObject().put("type", "response.completed").put("response", response);
    }
    private static byte[] inferenceSse(String status) throws Exception {
        return ("event: response.completed\ndata: " + inferenceWrapper(status) + "\n\n").getBytes(StandardCharsets.UTF_8);
    }
    private static byte[] quotaBody(boolean sse) throws Exception {
        JSONObject error = new JSONObject().put("code", QUOTA).put("message", PRIVATE_MARKER);
        JSONObject body = sse ? new JSONObject().put("type", "response.failed").put("response", new JSONObject().put("status", "failed").put("error", error))
                : new JSONObject().put("error", error);
        return (sse ? "event: response.failed\ndata: " + body + "\n\n" : body.toString()).getBytes(StandardCharsets.UTF_8);
    }
    private static void providerCompletions() throws Exception {
        byte[] sse = inferenceSse("completed");
        for (String mime : new String[]{null, "application/json", "text/plain"}) {
            try (ProviderFixture fixture = new ProviderFixture(sse, mime, null, 5000)) { assertProviderCompletion(fixture); }
        }
        try (ProviderFixture fixture = new ProviderFixture(inferenceWrapper("completed").toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
            assertProviderCompletion(fixture);
        }
        JSONObject terminal = inferenceWrapper("completed");
        JSONObject done = new JSONObject().put("type", "response.output_item.done").put("output_index", 0)
                .put("item", terminal.getJSONObject("response").getJSONArray("output").getJSONObject(0));
        terminal.getJSONObject("response").put("output", new JSONArray());
        byte[] itemStream = ("data: " + done + "\n\ndata: " + terminal + "\n\n").getBytes(StandardCharsets.UTF_8);
        try (ProviderFixture fixture = new ProviderFixture(itemStream, null, null, 5000)) { assertProviderCompletion(fixture); }
    }
    private static void assertProviderCompletion(ProviderFixture fixture) throws Exception {
        TranslationEngine.Result result = fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS);
        check("Привет 😀\nПоследняя строка".equals(result.text) && !result.fromCache && !result.skipped, "Only a verified full completion becomes a fresh translation");
        check(fixture.transport.modelsCalls == 1 && fixture.transport.inferenceCalls.get() == 1, "Unlisted model catalogue still allows exactly the requested model inference once");
        TranslationEngine.Evidence evidence = result.evidence;
        check(evidence != null && evidence.verified && evidence.httpStatus == 200 && "chatgpt".equals(evidence.provider)
                && (ChatGptProvider.RESOURCE + "/responses").equals(evidence.endpoint) && "POST".equals(evidence.method), "Verified response collects actual provider endpoint, method and HTTP status");
        check(ChatGptProvider.MODEL.equals(evidence.requestedModel) && ChatGptProvider.MODEL.equals(evidence.responseModel)
                && "low".equals(evidence.requestedEffort) && "low".equals(evidence.responseEffort)
                && evidence.requestedServiceTier == null && "default".equals(evidence.responseServiceTier)
                && "resp_public_fixture".equals(evidence.responseId), "Proof contains actual requested and returned model, effort and response identity");
        check(fixture.translations.history().get(5, TimeUnit.SECONDS).size() == 1 && fixture.translations.lastRequest(TranslationEngine.Provider.CHATGPT) != null,
                "Only verified completion enters history and last-request proof");
        TranslationStore.Entry genuine = fixture.translations.lastRequest(TranslationEngine.Provider.CHATGPT);
        check(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS).fromCache
                && fixture.transport.inferenceCalls.get() == 1 && fixture.translations.lastRequest(TranslationEngine.Provider.CHATGPT) == genuine,
                "A cache hit sends no second request and cannot replace genuine network proof");
        check(fixture.transport.closedInference.get() == 1, "Successful response body is closed by the provider finally block");
    }
    private static void providerFastMode() throws Exception {
        for (String tier : new String[]{null, "default", "priority", "fast", "flex"}) {
            JSONObject wrapper = inferenceWrapper("completed"); JSONObject terminal = wrapper.getJSONObject("response");
            if (tier == null) terminal.remove("service_tier"); else terminal.put("service_tier", tier);
            try (ProviderFixture fixture = new ProviderFixture(wrapper.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
                TranslationEngine.Result result = fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS);
                check(result.evidence.verified && result.evidence.requestedServiceTier == null
                    && java.util.Objects.equals(tier, result.evidence.responseServiceTier), "Ordinary request accepts exact actual server tier metadata without sending or inventing Fast");
                check(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS).fromCache
                    && fixture.transport.inferenceCalls.get() == 1, "Ordinary verified response caches without a Fast requirement");
            }
        }
        JSONObject missingEffort = inferenceWrapper("completed"); missingEffort.getJSONObject("response").remove("reasoning");
        try (ProviderFixture fixture = new ProviderFixture(missingEffort.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
            TranslationEngine.Result result = fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS);
            check(result.evidence.responseEffort == null && "low".equals(result.evidence.requestedEffort), "Omitted returned effort remains unconfirmed while the request still explicitly chooses low");
        }
        JSONObject futureTier = inferenceWrapper("completed"); futureTier.getJSONObject("response").put("service_tier", "futuretier");
        try (ProviderFixture fixture = new ProviderFixture(futureTier.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
            TranslationEngine.Result result = fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS);
            check("futuretier".equals(result.evidence.responseServiceTier) && result.evidence.requestedServiceTier == null,
                "A bounded valid future actual tier stays truthful and does not change the ordinary request");
            check(TranslationEngine.Evidence.read(result.evidence.toJson(), "chatgpt") != null,
                "Live and persisted proof validators agree on valid actual future tier metadata");
        }
        for (Object invalid : new Object[]{42, new JSONObject(), PRIVATE_MARKER, "", "a".repeat(33)}) {
            JSONObject malformed = inferenceWrapper("completed"); malformed.getJSONObject("response").put("service_tier", invalid);
            try (ProviderFixture fixture = new ProviderFixture(malformed.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
                check("INVALID_RESPONSE".equals(failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Malformed actual tier").code),
                    "Malformed or unbounded actual tier cannot enter a verified proof after removing the Fast requirement");
                check(fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty(), "Malformed speed metadata cannot enter history");
            }
        }
        for (boolean malformedReasoning : new boolean[]{false, true}) {
            JSONObject malformed = inferenceWrapper("completed");
            malformed.getJSONObject("response").put("reasoning", malformedReasoning ? 42 : new JSONObject().put("effort", 42));
            try (ProviderFixture fixture = new ProviderFixture(malformed.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
                check("INVALID_RESPONSE".equals(failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Malformed actual reasoning").code),
                    "Present malformed effort cannot masquerade as absent optional Light confirmation");
            }
        }
        JSONObject wrongModel = inferenceWrapper("completed"); wrongModel.getJSONObject("response").put("model", "gpt-6-sol");
        try (ProviderFixture fixture = new ProviderFixture(wrongModel.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
            check("MODEL_MISMATCH".equals(failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Different model response").code), "Ordinary mode cannot substitute Sol for Luna");
            check(fixture.engine.cached(PUBLIC_ORIGINAL) == null && fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty(), "Wrong-model output never enters verified history or cache");
        }
    }
    private static void providerSpeedMode() throws Exception {
        for (String tier : new String[]{"priority", "fast", "default", null}) {
            JSONObject wrapper = inferenceWrapper("completed");
            if (tier == null) wrapper.getJSONObject("response").remove("service_tier"); else wrapper.getJSONObject("response").put("service_tier", tier);
            try (ProviderFixture fixture = new ProviderFixture(wrapper.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
                fixture.transport.expectedSpeed = true; fixture.engine.setProvider(TranslationEngine.Provider.CHATGPT_SPEED);
                CompletableFuture<TranslationEngine.Result> future = fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0);
                if ("priority".equals(tier) || "fast".equals(tier)) {
                    TranslationEngine.Result value = future.get(5, TimeUnit.SECONDS);
                    check(value.provider.equals("chatgpt-speed") && value.evidence.provider.equals("chatgpt-speed")
                        && value.evidence.requestedServiceTier.equals("priority") && value.evidence.responseServiceTier.equals(tier), "Speed proof records exact request and actual accelerated response");
                    check(TranslationEngine.Evidence.read(value.evidence.toJson(), "chatgpt-speed") != null, "Live Speed proof survives strict persisted validation");
                    check(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(1, TimeUnit.SECONDS).fromCache, "Verified Speed result is reusable only in its own profile cache");
                    fixture.translations.flush().get(5, TimeUnit.SECONDS);
                    TranslationStore restart = new TranslationStore(fixture.directory); restart.history().get(5, TimeUnit.SECONDS);
                    check(restart.cached(TranslationEngine.Provider.CHATGPT_SPEED, PUBLIC_ORIGINAL) != null
                        && restart.cached(TranslationEngine.Provider.CHATGPT, PUBLIC_ORIGINAL) == null, "Speed cache survives restart without crossing into ordinary Luna");
                } else {
                    TranslationException failure = failed(future, "Unconfirmed Speed");
                    check("SPEED_UNCONFIRMED".equals(failure.code) && fixture.transport.inferenceCalls.get() == 6,
                        "Absent or downgraded Speed exhausts the bounded budget without an ordinary fallback");
                    check(fixture.engine.cached(PUBLIC_ORIGINAL) == null && fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty(), "Unconfirmed Speed output never enters cache/history");
                    CompletableFuture<ChatGptProvider.AuthStatus> speedStatus = new CompletableFuture<>();
                    fixture.current.localStatus(new ChatGptProvider.Callback<ChatGptProvider.AuthStatus>() {
                        @Override public void onSuccess(ChatGptProvider.AuthStatus value) { speedStatus.complete(value); }
                        @Override public void onError(TranslationException error) { speedStatus.completeExceptionally(error); }
                    }, true);
                    check("SPEED_UNCONFIRMED".equals(speedStatus.get(1, TimeUnit.SECONDS).status),
                        "Speed settings status reads Speed rejection rather than claiming ordinary Luna is connected");
                }
                fixture.transport.expectedSpeed = false; fixture.engine.setProvider(TranslationEngine.Provider.CHATGPT);
                check(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS).provider.equals("chatgpt"), "Speed outcome cannot poison or replace ordinary Luna inference");
            }
        }
        try (ProviderFixture fixture = new ProviderFixture(inferenceSse("completed"), "text/event-stream", null, 5000)) {
            fixture.transport.inferenceEntered = new CountDownLatch(6); fixture.transport.inferenceRelease = new CountDownLatch(1);
            List<CompletableFuture<TranslationEngine.Result>> futures = new ArrayList<>();
            fixture.transport.allowDistinctPosts = true;
            for (int index = 0; index < 6; index++) futures.add(fixture.engine.translate(PUBLIC_ORIGINAL + index, "en", 0));
            try {
                check(fixture.transport.inferenceEntered.await(3, TimeUnit.SECONDS) && fixture.transport.closedInference.get() == 0,
                    "All six actual authenticated Responses transports start before any response or body completion");
            } finally { fixture.transport.inferenceRelease.countDown(); }
            for (CompletableFuture<TranslationEngine.Result> future : futures) future.get(5, TimeUnit.SECONDS);
        }
    }
    private static void providerRefreshAfter401() throws Exception {
        try (ProviderFixture fixture = new ProviderFixture(inferenceSse("completed"), "text/event-stream", null, 5000)) {
            fixture.transport.rejectFirstInferenceToken = true;
            fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0).get(5, TimeUnit.SECONDS);
            check(fixture.transport.inferenceCalls.get() == 2 && fixture.transport.tokenCalls.get() == 2,
                "After HTTP401 the bounded retry performs one refresh-token grant, then retries the same profile");
        }
    }
    private static void providerCancelled401() throws Exception {
        try (ProviderFixture fixture = new ProviderFixture(inferenceSse("completed"), "text/event-stream", null, 5000)) {
            fixture.transport.rejectFirstInferenceToken = true; fixture.transport.inferenceEntered = new CountDownLatch(1);
            fixture.transport.inferenceRelease = new CountDownLatch(1); TranslationEngine.Cancellation cancellation = new TranslationEngine.Cancellation();
            CompletableFuture<TranslationEngine.Result> old = CompletableFuture.supplyAsync(() -> {
                try { return fixture.current.translate(PUBLIC_ORIGINAL, "en", cancellation); }
                catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
            });
            check(fixture.transport.inferenceEntered.await(3, TimeUnit.SECONDS), "Old translation transport is awaiting response headers");
            cancellation.cancel(); fixture.transport.inferenceRelease.countDown();
            check("CANCELLED".equals(failed(old, "Cancelled late 401").code), "Cancellation keeps its own reason even when headers say 401");
            TranslationEngine.Result fresh = fixture.current.translate(PUBLIC_ORIGINAL, "en", new TranslationEngine.Cancellation());
            check(fresh.evidence.verified && fixture.transport.inferenceCalls.get() == 2 && fixture.transport.tokenCalls.get() == 1,
                "A cancelled response cannot reject or refresh the token used by an unrelated newer request");
        }
    }
    private static void providerRejectedFastParameter() throws Exception {
        for (boolean streaming : new boolean[]{false,true}) {
            JSONObject error = new JSONObject().put("code", "unsupported_parameter").put("param", "service_tier").put("message", PRIVATE_MARKER);
            JSONObject body = streaming ? new JSONObject().put("type", "response.failed").put("response", new JSONObject().put("status", "failed").put("error", error)) : new JSONObject().put("error",error);
            byte[] bytes = (streaming ? "event: response.failed\ndata: " + body + "\n\n" : body.toString()).getBytes(StandardCharsets.UTF_8);
            try (ProviderFixture fixture = new ProviderFixture(bytes, streaming ? "text/event-stream" : "application/json", null, 5000)) {
                fixture.transport.inferenceStatus = streaming ? 200 : 400;
                TranslationException failure = failed(fixture.engine.translate(PUBLIC_ORIGINAL,"en",0),"Rejected server parameter");
                check("unsupported_parameter".equals(failure.code) && failure.requestDiagnostic().requestedServiceTier == null,
                    "Server error keeps its actual category and cannot claim that this ordinary request selected Fast");
                assertFailedDiagnostic(fixture,failure,streaming?200:400,streaming?"text/event-stream":"application/json",streaming?"sse":"json");
            }
        }
    }
    private static void providerBadRequests() throws Exception {
        JSONObject[] bodies = {
            new JSONObject().put("error", new JSONObject().put("code", JSONObject.NULL).put("param", "service_tier")
                    .put("type", "invalid_request_error").put("message", PRIVATE_MARKER)),
            new JSONObject().put("detail", new JSONObject().put("code", JSONObject.NULL).put("param", "reasoning.effort")
                    .put("type", "invalid_request_error").put("message", PRIVATE_MARKER)),
            new JSONObject().put("detail", new JSONArray().put(new JSONObject().put("loc", new JSONArray().put("body").put("service_tier"))
                    .put("type", "literal_error").put("msg", PRIVATE_MARKER).put("input", PRIVATE_MARKER)
                    .put("ctx", new JSONObject().put("expected", PRIVATE_MARKER)))),
            new JSONObject().put("detail", new JSONArray().put(new JSONObject().put("loc", new JSONArray().put("body").put("input").put(0).put("content"))
                    .put("type", "string_type").put("msg", PRIVATE_MARKER).put("input", PRIVATE_MARKER))),
            new JSONObject().put("detail", PRIVATE_MARKER),
            new JSONObject().put("error", new JSONObject().put("code", "unsafe echoed " + PRIVATE_MARKER)
                    .put("param", PRIVATE_MARKER).put("type", PRIVATE_MARKER).put("message", PRIVATE_MARKER))
        };
        String[] params = {"service_tier", "reasoning.effort", "service_tier", "input.content", null, null};
        String[] types = {"invalid_request_error", "invalid_request_error", "literal_error", "string_type", null, null};
        for (int index = 0; index < bodies.length; index++) {
            try (ProviderFixture fixture = new ProviderFixture(bodies[index].toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
                fixture.transport.inferenceStatus = 400;
                TranslationException failure = failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Rejected request body layout " + index);
                check(failure.status == 400 && !"SPEED_UNAVAILABLE".equals(failure.code),
                        "A null code, validation path or opaque server text does not falsely identify unavailable Fast mode");
                RequestDiagnostic diagnostic = failure.requestDiagnostic();
                check(diagnostic != null && java.util.Objects.equals(params[index], diagnostic.errorParam)
                        && java.util.Objects.equals(types[index], diagnostic.errorType),
                        "The actual rejected request field/type is captured from the structured error layout only");
                check(fixture.transport.inferenceCalls.get() == 6 && fixture.engine.getState().pending == 0
                        && fixture.engine.getState().errors == 1,
                        "A rejected request stops after one initial plus five automatic attempts");
                try {
                    fixture.current.translate(PUBLIC_ORIGINAL, "en", new TranslationEngine.Cancellation());
                    throw new AssertionError("The direct provider bypassed the final rejection gate");
                } catch (TranslationException gated) {
                    check(gated.status == 400 && fixture.transport.inferenceCalls.get() == 6,
                            "Direct provider remains gated after the outer retry budget is exhausted");
                }
                check(fixture.engine.cached(PUBLIC_ORIGINAL) == null && fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty(),
                        "Rejected request diagnostics cannot become completed translations");
                assertFailedDiagnostic(fixture, failure, 400, "application/json", "json");
                String formatted = TranslationSettingsScreen.failureEvidence(diagnostic);
                if (params[index] != null) check(formatted.contains(params[index]) && formatted.contains(types[index]),
                        "Last-request UI displays the safe rejected field and category for diagnosis");
            }
        }
        JSONObject retryBody = new JSONObject().put("error", new JSONObject().put("code", JSONObject.NULL)
                .put("param", "service_tier").put("type", "invalid_request_error").put("message", PRIVATE_MARKER));
        try (ProviderFixture fixture = new ProviderFixture(retryBody.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
            fixture.transport.inferenceStatus = 400;
            failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "A bad request before explicit recovery");
            fixture.engine.retryFailed();
            long retryBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((fixture.transport.inferenceCalls.get() != 12 || fixture.engine.getState().pending != 0) && System.nanoTime() < retryBy) Thread.sleep(5);
            check(fixture.transport.inferenceCalls.get() == 12 && fixture.engine.getState().pending == 0,
                    "A deliberate manual retry starts a fresh bounded six-attempt budget after exhaustion");
            Thread.sleep(30);
            check(fixture.transport.inferenceCalls.get() == 12 && fixture.engine.getState().pending == 0,
                    "Automatic recovery does not resume after the explicitly retried budget is also exhausted");
            check(fixture.current.status().signedIn && fixture.engine.cached(PUBLIC_ORIGINAL) == null,
                    "Recovery retains the account while keeping every unverified request out of the cache");
        }
    }
    private static void providerRejects() throws Exception {
        byte[][] bodies = {
                ("<html><script>" + PRIVATE_MARKER + "</script><body>Challenge</body></html>").getBytes(StandardCharsets.UTF_8),
                ("data: {\"type\":\"response.output_text.delta\",\"delta\":\"" + PRIVATE_MARKER + "\"}\n\n").getBytes(StandardCharsets.UTF_8),
                inferenceSse("incomplete"),
                inferenceWrapper("completed").getJSONObject("response").toString().getBytes(StandardCharsets.UTF_8),
                ("event: response.completed\ndata: {" + PRIVATE_MARKER + "}\n\n").getBytes(StandardCharsets.UTF_8)
        };
        String[] shapes = {"html", "sse", "sse", "json", "sse"};
        for (int index = 0; index < bodies.length; index++) {
            byte[] body = bodies[index];
            try (ProviderFixture fixture = new ProviderFixture(body, "text/plain", null, 5000)) {
                TranslationException failure = failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Unverified inference response");
                check(!failure.diagnostic().contains(PRIVATE_MARKER) && fixture.engine.getState().error != null
                        && !fixture.engine.getState().error.contains(PRIVATE_MARKER), "Rejected response has a private typed provider/feed diagnostic");
                check(fixture.engine.cached(PUBLIC_ORIGINAL) == null && fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty()
                        && fixture.translations.lastRequest(TranslationEngine.Provider.CHATGPT) == null, "HTML, deltas and malformed completion never enter cache, history or proof");
                check(fixture.transport.inferenceCalls.get() == 6 && fixture.transport.closedInference.get() == 6, "Every rejected attempt closes its body and the sixth is final");
                assertFailedDiagnostic(fixture, failure, 200, "text/plain", shapes[index]);
            }
        }
    }
    private static void providerQuota() throws Exception {
        for (boolean sse : new boolean[]{false, true}) {
            try (ProviderFixture fixture = new ProviderFixture(quotaBody(sse), sse ? "text/event-stream" : "application/json", null, 5000)) {
                TranslationException failure = failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Quota response inside HTTP200");
                check(QUOTA.equals(failure.code) && failure.status == 200 && !failure.diagnostic().contains(PRIVATE_MARKER), "Provider preserves actionable quota and actual HTTP200 without raw error text");
                check(fixture.transport.inferenceCalls.get() == 6 && fixture.engine.getState().pending == 1 && fixture.engine.getState().errors == 0 && fixture.engine.getState().recovering,
                        "Quota exhaustion enters sparse automatic recovery instead of a permanent manual-retry error");
                check(QUOTA.equals(fixture.current.status().status) && !fixture.engine.getState().error.contains(PRIVATE_MARKER), "Provider and feed retain the classified quota admission state");
                check(fixture.engine.cached(PUBLIC_ORIGINAL) == null && fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty()
                        && fixture.translations.lastRequest(TranslationEngine.Provider.CHATGPT) == null, "Quota response cannot produce a cached translation or verified proof");
                assertFailedDiagnostic(fixture, failure, 200, sse ? "text/event-stream" : "application/json", sse ? "sse" : "json");
            }
        }
        for (boolean detailObject : new boolean[]{false, true}) {
            JSONObject body = new JSONObject().put("detail", detailObject
                    ? new JSONObject().put("code", QUOTA).put("message", PRIVATE_MARKER) : PRIVATE_MARKER);
            try (ProviderFixture fixture = new ProviderFixture(body.toString().getBytes(StandardCharsets.UTF_8), "application/json", null, 5000)) {
                fixture.transport.inferenceStatus = detailObject ? 429 : 403;
                TranslationException failure = failed(fixture.engine.translate(PUBLIC_ORIGINAL, "en", 0), "Non2xx detail response");
                check((detailObject ? QUOTA : "OPENAI_HTTP_ERROR").equals(failure.code)
                        && failure.status == fixture.transport.inferenceStatus && !failure.diagnostic().contains(PRIVATE_MARKER),
                        "Nested detail code keeps actual non2xx status while opaque detail text remains private");
                assertFailedDiagnostic(fixture, failure, fixture.transport.inferenceStatus, "application/json", "json");
            }
        }
    }
    private static void providerReadCancellation() throws Exception {
        for (boolean deadline : new boolean[]{false, true}) {
            BlockingBody body = new BlockingBody(("data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n").getBytes(StandardCharsets.UTF_8));
            try (ProviderFixture fixture = new ProviderFixture(null, null, body, deadline ? 300 : 5000)) {
                TranslationEngine.Cancellation cancellation = new TranslationEngine.Cancellation();
                CompletableFuture<TranslationEngine.Result> reading = CompletableFuture.supplyAsync(() -> {
                    try { return fixture.current.translate(PUBLIC_ORIGINAL, "en", cancellation); }
                    catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
                });
                latch(body.blocked, "Reader consumes a partial event and blocks before terminal completion");
                if (!deadline) cancellation.cancel();
                TranslationException failure = failed(reading, "Interrupted inference reader");
                check((deadline ? "REQUEST_TIMEOUT" : "CANCELLED").equals(failure.code), "Abort reason takes precedence over the socket/reader close error");
                long closedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (fixture.transport.closedInference.get() == 0 && System.nanoTime() < closedBy) Thread.sleep(5);
                check(body.closed && fixture.transport.closedInference.get() == 1, "Cancellation or deadline closes the blocked response once");
                check(fixture.engine.cached(PUBLIC_ORIGINAL) == null && fixture.translations.history().get(5, TimeUnit.SECONDS).isEmpty(), "A cancelled partial stream never becomes cached output");
                if (deadline) check(failure.requestDiagnostic() != null && failure.requestDiagnostic().httpStatus == 200, "Provider deadline keeps safe actual HTTP metadata");
            }
        }
    }
    private static void assertFailedDiagnostic(ProviderFixture fixture, TranslationException failure, int status, String mime, String shape) throws Exception {
        RequestDiagnostic diagnostic = failure.requestDiagnostic();
        check(diagnostic != null && fixture.engine.lastFailedRequest() == diagnostic && diagnostic.httpStatus == status
                && failure.code.equals(diagnostic.errorCode) && (ChatGptProvider.RESOURCE + "/responses").equals(diagnostic.endpoint)
                && "POST".equals(diagnostic.method), "Failure retains actual HTTP status, endpoint, method and typed error separately from verified proof");
        check(mime.equals(diagnostic.contentType) && shape.equals(diagnostic.bodyShape) && "req_public123456".equals(diagnostic.requestId)
                && ChatGptProvider.MODEL.equals(diagnostic.requestedModel) && "low".equals(diagnostic.requestedEffort)
                && diagnostic.requestedServiceTier == null
                && diagnostic.observedAt == NOW && diagnostic.durationMs >= 0, "Failure diagnosis exposes sanitized MIME/body shape/request identity and exact requested plan");
        String safe = diagnostic.toJson().toString(), formatted = TranslationSettingsScreen.failureEvidence(diagnostic);
        check(!safe.contains(PRIVATE_MARKER) && !safe.contains(PUBLIC_ORIGINAL) && !safe.contains(ACCESS_B)
                && !safe.contains(REFRESH_B) && !formatted.contains(PRIVATE_MARKER) && !formatted.contains(PUBLIC_ORIGINAL),
                "Failure metadata and its UI formatter never contain raw body, post or credential values");
        check(formatted.contains("HTTP " + status) && formatted.contains(failure.code) && formatted.contains(shape)
                && formatted.contains(ChatGptProvider.MODEL) && formatted.contains("low"), "UI failure evidence reports actual status/format/code and requested model without claiming a completed response");
        check(fixture.translations.flush().get(5, TimeUnit.SECONDS), "Failure-only metadata flush completes");
        String persisted = Files.readString(new File(fixture.directory, "last-errors.jsonl").toPath(), StandardCharsets.UTF_8);
        check(!persisted.contains(PRIVATE_MARKER) && !persisted.contains(PUBLIC_ORIGINAL) && !persisted.contains(ACCESS_B)
                && !persisted.contains(REFRESH_B), "Failure-only persistence contains no response, post or credential contents");
        TranslationStore reopened = new TranslationStore(fixture.directory);
        reopened.ready().get(5, TimeUnit.SECONDS); reopened.history().get(5, TimeUnit.SECONDS);
        RequestDiagnostic restored = reopened.lastFailure(TranslationEngine.Provider.CHATGPT);
        check(restored != null && restored.toJson().toString().equals(diagnostic.toJson().toString())
                && reopened.lastFailure(TranslationEngine.Provider.GOOGLE) == null, "Sanitized failed request survives restart only for its actual provider");
        check(reopened.history().get(5, TimeUnit.SECONDS).isEmpty() && reopened.lastRequest(TranslationEngine.Provider.CHATGPT) == null
                && reopened.cached(TranslationEngine.Provider.CHATGPT, PUBLIC_ORIGINAL) == null, "Restoring a failed request invents no translation, cache entry or verified last-request proof");
    }
    private static void precancelledRequest() throws Exception {
        MockTransport transport = new MockTransport();
        ChatGptProvider current = provider(new MemoryStore(null, false), transport);
        try {
            // This private boundary is intentional: public translate checks cancellation earlier
            // and cannot reproduce an Abort added immediately before request's own check throws.
            java.lang.reflect.Field tracked = ChatGptProvider.class.getDeclaredField("requests"); tracked.setAccessible(true);
            java.lang.reflect.Method request = ChatGptProvider.class.getDeclaredMethod("request", String.class, String.class,
                    Map.class, byte[].class, int.class, TranslationEngine.Cancellation.class, long.class, ChatGptProvider.Parser.class);
            request.setAccessible(true);
            check(((java.util.Set<?>) tracked.get(current)).isEmpty(), "Fresh provider begins with no tracked transport Abort");
            TranslationEngine.Cancellation cancellation = new TranslationEngine.Cancellation(); cancellation.cancel();
            TranslationException failure;
            try {
                request.invoke(current, ChatGptProvider.RESOURCE + "/responses", "POST", Collections.emptyMap(), new byte[0], 5000,
                        cancellation, -1L, (ChatGptProvider.Parser<Object>) response -> { throw new AssertionError("Cancelled parser must not run"); });
                throw new AssertionError("Precancelled private request unexpectedly succeeded");
            } catch (java.lang.reflect.InvocationTargetException wrapped) {
                if (!(wrapped.getCause() instanceof TranslationException)) throw new AssertionError("Precancelled boundary must remain a typed failure");
                failure = (TranslationException) wrapped.getCause();
            }
            check("CANCELLED".equals(failure.code) && failure.status == 0 && transport.totalCalls.get() == 0,
                    "Precancelled request reaches no transport and invents no HTTP response");
            check(((java.util.Set<?>) tracked.get(current)).isEmpty(), "Request finally removes its Abort even when its initial cancellation check throws");
        } finally { current.close(); }
    }
    private static final class ProviderFixture implements AutoCloseable {
        final MemoryStore auth = new MemoryStore(null, false);
        final MockTransport transport = new MockTransport();
        final ChatGptProvider current;
        final TranslationStore translations;
        final TranslationEngine engine;
        final File directory;
        ProviderFixture(byte[] body, String mime, InputStream stream, int inferenceMs) throws Exception {
            transport.inferenceBytes = body; transport.inferenceMime = mime; transport.inferenceStream = stream;
            current = new ChatGptProvider(auth, transport, () -> NOW, Runnable::run, false, 5000, inferenceMs, 15000);
            try (MockBrowser browser = new MockBrowser(transport)) {
                if (!current.login(true, browser).signedIn) throw new AssertionError("Synthetic verified OAuth did not establish the fixture");
                browserResponse(browser.socket);
            }
            directory = Files.createTempDirectory("response-").toFile();
            translations = new TranslationStore(directory);
            translations.ready().get(5, TimeUnit.SECONDS); translations.history().get(5, TimeUnit.SECONDS);
            engine = new TranslationEngine(translations, current, 10);
            long readyBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!engine.getState().ready && System.nanoTime() < readyBy) Thread.sleep(5);
            if (!engine.getState().ready) throw new AssertionError("Synthetic engine settings did not load");
            engine.setProvider(TranslationEngine.Provider.CHATGPT);
        }
        @Override public void close() { engine.cancelPending(); current.close(); }
    }
    private static final class BlockingBody extends InputStream {
        final CountDownLatch blocked = new CountDownLatch(1);
        private final byte[] prefix; private int position; volatile boolean closed;
        BlockingBody(byte[] prefix) { this.prefix = prefix; }
        @Override public synchronized int read() throws IOException {
            if (position < prefix.length) return prefix[position++] & 255;
            awaitClosed(); return -1;
        }
        @Override public synchronized int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (position < prefix.length) {
                int size = Math.min(length, prefix.length - position); System.arraycopy(prefix, position, bytes, offset, size); position += size; return size;
            }
            awaitClosed(); return -1;
        }
        private void awaitClosed() throws IOException {
            blocked.countDown();
            while (!closed) try { wait(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(PRIVATE_MARKER); }
            throw new IOException(PRIVATE_MARKER);
        }
        @Override public synchronized void close() { closed = true; notifyAll(); }
    }

    private static void waitLogoutBlocked(AtomicReference<Thread> reference) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            Thread thread = reference.get();
            if (thread != null && thread.getState() == Thread.State.BLOCKED) {
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getClassName().equals(ChatGptProvider.class.getName()) && frame.getMethodName().equals("ensureLoaded")) {
                        checks.incrementAndGet(); return; // signOut has invalidated generation before waiting for the Store mutation lock.
                    }
                }
            }
            Thread.sleep(5);
        }
        throw new AssertionError("Logout did not reach the blocked provider mutation boundary");
    }

    private static JSONObject oldSession(boolean expired) throws Exception {
        JSONObject old = new JSONObject().put("clientId", OLD_CLIENT).put("subject", "public-subject")
                .put("issuer", ChatGptProvider.ISSUER).put("email", "public-fixture@example.test")
                .put("accessToken", "public-fixture-access-A").put("refreshToken", "public-fixture-refresh-A")
                .put("idToken", "public-fixture-old-id-token").put("expiresAt", expired ? NOW - 1000 : NOW + 3600000)
                .put("earliestRefreshAt", 0).put("scopes", new JSONArray(ChatGptProvider.SCOPES.split(" ")));
        return new JSONObject().put("version", 1).put("hostId", "urn:uuid:00000000-0000-4000-8000-000000000001")
                .put("activeClientId", OLD_CLIENT).put("registrations", new JSONArray().put(old));
    }
    private static JSONObject record(JSONObject session, String id) throws Exception {
        JSONArray entries = session.getJSONArray("registrations");
        for (int i = 0; i < entries.length(); i++) if (id.equals(entries.getJSONObject(i).optString("clientId"))) return entries.getJSONObject(i);
        throw new AssertionError("Expected synthetic registration missing");
    }
    private static final class MemoryStore implements ChatGptProvider.Store {
        private JSONObject value; private final boolean blockFinalSave, blockRegistrationSave;
        final CountDownLatch committing = new CountDownLatch(1), release = new CountDownLatch(1);
        MemoryStore(JSONObject initial, boolean blockFinalSave) throws Exception {
            this(initial, blockFinalSave, false);
        }
        MemoryStore(JSONObject initial, boolean blockFinalSave, boolean blockRegistrationSave) throws Exception {
            value = initial == null ? null : new JSONObject(initial.toString()); this.blockFinalSave = blockFinalSave;
            this.blockRegistrationSave = blockRegistrationSave;
        }
        @Override public synchronized JSONObject load() throws Exception { return value == null ? null : new JSONObject(value.toString()); }
        JSONObject snapshot() throws Exception { return load(); }
        @Override public void save(JSONObject next) throws Exception {
            boolean finalSave = false, registrationSave = false; JSONArray entries = next.getJSONArray("registrations");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                finalSave |= ACCESS_B.equals(entry.optString("accessToken"));
                registrationSave |= ISSUED_CLIENT.equals(entry.optString("clientId")) && !entry.has("idToken");
            }
            if ((blockFinalSave && finalSave) || (blockRegistrationSave && registrationSave)) {
                committing.countDown(); if (!release.await(8, TimeUnit.SECONDS)) throw new AssertionError("Test did not release blocked save");
            }
            synchronized (this) { value = new JSONObject(next.toString()); }
        }
    }
    private static final class MockBrowser implements ChatGptProvider.Browser, AutoCloseable {
        final MockTransport transport; Map<String, String> authorization; volatile Socket socket;
        final AtomicInteger opens = new AtomicInteger();
        MockBrowser(MockTransport transport) { this.transport = transport; transport.browser = this; }
        @Override public void open(String url) throws Exception {
            opens.incrementAndGet();
            URI authorize = URI.create(url); authorization = ChatGptProvider.query(authorize.getRawQuery());
            check(ChatGptProvider.AUTHORIZE_URL.equals(authorize.getScheme() + "://" + authorize.getHost() + authorize.getPath()), "OAuth opens only the official authorization endpoint");
            check(ChatGptProvider.SCOPES.equals(authorization.get("scope")) && ChatGptProvider.RESOURCE.equals(authorization.get("resource")), "Requested plan scopes and resource are explicit");
            URI redirect = URI.create(authorization.get("redirect_uri")); socket = new Socket("127.0.0.1", redirect.getPort());
            socket.setSoTimeout(5000);
            send(socket, redirect, ChatGptProvider.form(Map.of("state", authorization.get("state"), "code", "public-code", "client_id", ISSUED_CLIENT)));
        }
        @Override public void close() throws Exception { if (socket != null) socket.close(); }
    }
    private static final class MockTransport implements ChatGptProvider.Transport {
        MockBrowser browser; boolean denyExchange, blockExchange;
        Exception tokenFailure;
        final AtomicInteger tokenCalls = new AtomicInteger();
        final AtomicInteger totalCalls = new AtomicInteger();
        final AtomicInteger inferenceCalls = new AtomicInteger(), closedInference = new AtomicInteger();
        volatile boolean expectedSpeed, allowDistinctPosts, rejectFirstInferenceToken;
        volatile CountDownLatch inferenceEntered, inferenceRelease;
        byte[] inferenceBytes; String inferenceMime; InputStream inferenceStream;
        int inferenceStatus = 200;
        int modelsCalls;
        final CountDownLatch exchangeEntered = new CountDownLatch(1), exchangeRelease = new CountDownLatch(1);
        final List<String> revoked = Collections.synchronizedList(new ArrayList<>());
        @Override public ChatGptProvider.HttpResponse execute(ChatGptProvider.HttpRequest request, ChatGptProvider.Abort abort) throws Exception {
            totalCalls.incrementAndGet();
            abort.attach(() -> { });
            if (ChatGptProvider.TOKEN_URL.equals(request.url)) {
                tokenCalls.incrementAndGet();
                Map<String, String> fields = ChatGptProvider.query(new String(request.body, StandardCharsets.UTF_8));
                String client = fields.get("client_id"), nonce = null;
                if ("authorization_code".equals(fields.get("grant_type"))) {
                    check(ISSUED_CLIENT.equals(client) && "public-code".equals(fields.get("code")), "Exchange uses the callback's issued client and code");
                    check(browser.authorization.get("code_challenge").equals(ChatGptProvider.challenge(fields.get("code_verifier")))
                            && browser.authorization.get("redirect_uri").equals(fields.get("redirect_uri")), "PKCE and redirect remain bound to this login");
                    nonce = browser.authorization.get("nonce");
                } else check("refresh_token".equals(fields.get("grant_type")) && (OLD_CLIENT.equals(client)
                        && "public-fixture-refresh-A".equals(fields.get("refresh_token")) || rejectFirstInferenceToken && ISSUED_CLIENT.equals(client)
                        && REFRESH_B.equals(fields.get("refresh_token"))), "Refresh exchanges only its own prior token");
                exchangeEntered.countDown();
                if (blockExchange && !exchangeRelease.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test did not release exchange");
                if (tokenFailure != null) throw tokenFailure;
                if (denyExchange) return json(403, new JSONObject().put("error", new JSONObject().put("code", DENIED)));
                JSONObject claims = new JSONObject().put("iss", ChatGptProvider.ISSUER).put("aud", client)
                        .put("sub", "public-subject").put("iat", NOW / 1000).put("exp", NOW / 1000 + 3600)
                        .put("email", "public-fixture@example.test");
                if (nonce != null) claims.put("nonce", nonce);
                return json(200, new JSONObject().put("token_type", "bEaReR").put("access_token", ACCESS_B)
                        .put("refresh_token", REFRESH_B).put("id_token", signed(claims)).put("expires_in", 3600)
                        .put("scope", ChatGptProvider.SCOPES));
            }
            if ((ChatGptProvider.ISSUER + "/.well-known/openid-configuration").equals(request.url))
                return json(200, new JSONObject().put("issuer", ChatGptProvider.ISSUER).put("authorization_endpoint", ChatGptProvider.AUTHORIZE_URL)
                        .put("token_endpoint", ChatGptProvider.TOKEN_URL).put("jwks_uri", ChatGptProvider.ISSUER + "/public-fixture-jwks")
                        .put("revocation_endpoint", ChatGptProvider.ISSUER + "/public-fixture-revoke"));
            if ((ChatGptProvider.ISSUER + "/public-fixture-jwks").equals(request.url)) {
                RSAPublicKey key = (RSAPublicKey) rsa.getPublic();
                return json(200, new JSONObject().put("keys", new JSONArray().put(new JSONObject().put("kid", "public-fixture-key")
                        .put("kty", "RSA").put("use", "sig").put("alg", "RS256")
                        .put("n", base64(unsigned(key.getModulus()))).put("e", base64(unsigned(key.getPublicExponent()))))));
            }
            if ((ChatGptProvider.ISSUER + "/public-fixture-revoke").equals(request.url)) {
                revoked.add(ChatGptProvider.query(new String(request.body, StandardCharsets.UTF_8)).get("token"));
                return json(200, new JSONObject());
            }
            if ((ChatGptProvider.RESOURCE + "/models").equals(request.url)) {
                modelsCalls++;
                return json(200, new JSONObject().put("models", new JSONArray()));
            }
            if ((ChatGptProvider.RESOURCE + "/responses").equals(request.url)) {
                inferenceCalls.incrementAndGet();
                JSONObject payload = new JSONObject(new String(request.body, StandardCharsets.UTF_8));
                check("POST".equals(request.method) && ("Bearer " + ACCESS_B).equals(request.headers.get("Authorization")), "Inference uses only the authenticated registration token and POST endpoint");
                check(ChatGptProvider.MODEL.equals(payload.getString("model")) && "low".equals(payload.getJSONObject("reasoning").getString("effort"))
                        && (expectedSpeed ? "priority".equals(payload.optString("service_tier")) : !payload.has("service_tier")) && payload.getBoolean("stream") && !payload.getBoolean("store"), "Inference sends the exact ordinary or accelerated profile, low effort, stream and disabled storage");
                check(allowDistinctPosts ? payload.getJSONArray("input").getJSONObject(0).getString("content").startsWith(PUBLIC_ORIGINAL) : PUBLIC_ORIGINAL.equals(payload.getJSONArray("input").getJSONObject(0).getString("content")), "Inference receives the complete original body without truncation");
                request.requestStarted();
                if (inferenceEntered != null) inferenceEntered.countDown();
                if (inferenceRelease != null && !inferenceRelease.await(5, TimeUnit.SECONDS)) throw new AssertionError("Release concurrent inference transports");
                if (rejectFirstInferenceToken && inferenceCalls.get() == 1) return json(401, new JSONObject().put("error", new JSONObject().put("code", "invalid_token")));
                InputStream body = inferenceStream == null ? new ByteArrayInputStream(inferenceBytes) : inferenceStream;
                abort.attach(() -> { try { body.close(); } catch (IOException ignored) { } });
                Map<String, String> headers = new java.util.HashMap<>();
                headers.put("x-request-id", "req_public123456");
                if (inferenceMime != null) headers.put("Content-Type", inferenceMime + "; private=" + PRIVATE_MARKER);
                return new ChatGptProvider.HttpResponse(inferenceStatus, headers, body, () -> closedInference.incrementAndGet());
            }
            throw new AssertionError("Unexpected mocked OAuth request endpoint");
        }
    }
    private static ChatGptProvider.HttpResponse json(int status, JSONObject body) {
        return new ChatGptProvider.HttpResponse(status, Collections.singletonMap("Content-Type", "application/json"),
                new ByteArrayInputStream(body.toString().getBytes(StandardCharsets.UTF_8)), () -> { });
    }
    private static String signed(JSONObject claims) throws Exception {
        String header = base64(new JSONObject().put("alg", "RS256").put("kid", "public-fixture-key").toString().getBytes(StandardCharsets.UTF_8));
        String value = header + "." + base64(claims.toString().getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA"); signature.initSign(rsa.getPrivate()); signature.update(value.getBytes(StandardCharsets.US_ASCII));
        return value + "." + base64(signature.sign());
    }
    private static String base64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static byte[] unsigned(java.math.BigInteger number) {
        byte[] bytes = number.toByteArray(); return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }
}
