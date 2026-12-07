package com.platform.order.client;

/** A dependency failed in a way that is worth retrying (5xx, timeout, connection refused). Business answers (409, 402...) are NOT this. */
public class TransientDownstreamException extends RuntimeException {
    public TransientDownstreamException(String message) { super(message); }
    public TransientDownstreamException(String message, Throwable cause) { super(message, cause); }
}
