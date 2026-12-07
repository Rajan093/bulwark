package com.platform.inventory;

public class Exceptions {
    public static class InsufficientStockException extends RuntimeException {
        public final String productId;
        public InsufficientStockException(String productId) {
            super("insufficient stock for " + productId);
            this.productId = productId;
        }
    }
    public static class ReservationConflictException extends RuntimeException {
        public ReservationConflictException(String msg) { super(msg); }
    }
    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String msg) { super(msg); }
    }
}
