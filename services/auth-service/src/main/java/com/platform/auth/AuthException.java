package com.platform.auth;

public class AuthException extends RuntimeException {
    public final int status;
    public final String code;
    public AuthException(int status, String code, String message) { super(message); this.status = status; this.code = code; }
}
