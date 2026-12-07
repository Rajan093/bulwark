package com.platform.inventory;

/** How a quantity is taken out of stock. Both implementations must never let stock go negative. */
public interface StockStrategy {
    /** @return true if {@code qty} was taken, false if there was not enough stock. */
    boolean decrement(String productId, int qty);
}
