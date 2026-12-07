package com.platform.order;

public class Errors {
    /** 404. Also used for "exists but belongs to someone else", so ids cannot be probed. */
    public static class NotFoundException extends RuntimeException { public NotFoundException(String m) { super(m); } }
    /** 422: a business rule said no (window expired, wrong status, ...). {@code code} is stable and machine-readable. */
    public static class PolicyViolation extends RuntimeException {
        public final String code;
        public PolicyViolation(String code, String message) { super(message); this.code = code; }
    }
    public static class BadRequestException extends RuntimeException { public BadRequestException(String m) { super(m); } }
    /** 503: a dependency is down and the operation was NOT applied; safe for the client to retry. */
    public static class ServiceUnavailableException extends RuntimeException { public ServiceUnavailableException(String m) { super(m); } }
}
