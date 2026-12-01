package app.xrussian.translator;

/** A short user-visible failure, never a token, request body or raw server response. */
public final class TranslationException extends Exception {
    public final String code;
    public final int status;
    public final long retryAt;
    private RequestDiagnostic requestDiagnostic;
    public TranslationException(String message, String code, int status, long retryAt) {
        super(message); this.code = code; this.status = status; this.retryAt = retryAt;
    }
    public RequestDiagnostic requestDiagnostic() { return requestDiagnostic; }
    TranslationException withDiagnostic(RequestDiagnostic value) { requestDiagnostic = value; return this; }
    public String diagnostic() {
        String safe = code != null && code.matches("[A-Za-z0-9_.-]{1,100}") ? code : "REQUEST_FAILED";
        return getMessage() + " (" + (status > 0 ? "HTTP " + status + " · " : "") + safe + ")";
    }
}
