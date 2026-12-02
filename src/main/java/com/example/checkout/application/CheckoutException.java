package com.example.checkout.application;

/**
 * A request the service refuses. The kind decides the HTTP status; the code and the detail go to the client as
 * {@code {"error": code, "detail": detail}}.
 */
public final class CheckoutException extends RuntimeException {

    /**
     * Why the request is refused.
     */
    public enum Kind {
        /** The request itself is malformed: HTTP 400. */
        INVALID,
        /** What the request names does not exist: HTTP 404. */
        NOT_FOUND,
        /** The request clashes with the current state: HTTP 409. */
        CONFLICT,
        /** The request is well formed, but a business rule refuses it: HTTP 422. */
        UNPROCESSABLE
    }

    private final Kind kind;
    private final String code;
    private final String detail;

    private CheckoutException(Kind kind, String code, String detail) {
        super(code + ": " + detail);
        this.kind = kind;
        this.code = code;
        this.detail = detail;
    }

    public static CheckoutException invalid(String field) {
        return new CheckoutException(Kind.INVALID, "VALIDATION", field);
    }

    public static CheckoutException notFound(String what, String id) {
        return new CheckoutException(Kind.NOT_FOUND, "NOT_FOUND", what + " " + id);
    }

    public static CheckoutException conflict(String code, String detail) {
        return new CheckoutException(Kind.CONFLICT, code, detail);
    }

    public static CheckoutException unprocessable(String code, String detail) {
        return new CheckoutException(Kind.UNPROCESSABLE, code, detail);
    }

    public Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }

    public String detail() {
        return detail;
    }
}
