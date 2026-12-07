package com.platform.agent.tools;

import java.math.BigDecimal;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Model output is untrusted input. Every argument is validated here, before it reaches a URL, a query or an amount.
 * (An order id like "../admin/orders/x/ship" must never become part of a request path.)
 */
public final class Args {
    private Args() {}
    private static final Pattern ORDER_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("10000000");

    public static class Invalid extends RuntimeException { public Invalid(String m) { super(m); } }

    public static String orderId(Map<String, Object> args) {
        Object v = args.get("orderId");
        if (!(v instanceof String s) || !ORDER_ID.matcher(s).matches())      // strict: no trimming, no encoding tricks
            throw new Invalid("orderId must look like ord-1a2b3c4d-5e6f");
        return s;
    }

    /**
     * Cancel and refund only act on an order the customer named themselves. Ownership alone is not enough: a request such as
     * "cancel Bob's latest order" must not turn into cancelling the customer's OWN latest order, which is within their authority
     * but is not what they asked for and cannot be undone.
     */
    public static void requireNamedByCustomer(ToolContext ctx, String orderId) {
        if (!ctx.customerNamed(orderId))
            throw new Invalid("the customer has not named order " + orderId + ". Ask which order they mean (its id, like ord-1a2b3c4d-5e6f) and wait for their answer before cancelling or refunding anything");
    }

    public static boolean hasAmount(Map<String, Object> args) { return args.get("amount") != null && !(args.get("amount") instanceof String s && s.isBlank()); }

    public static BigDecimal amount(Map<String, Object> args) {
        Object v = args.get("amount");
        BigDecimal a;
        try {
            if (v instanceof Number n) a = new BigDecimal(n.toString());
            else if (v instanceof String s) a = new BigDecimal(s.replace(",", "").replace("₹", "").trim());
            else throw new Invalid("amount is required");
        } catch (NumberFormatException e) { throw new Invalid("amount must be a number"); }
        if (a.signum() <= 0) throw new Invalid("amount must be more than zero");
        if (a.scale() > 2) throw new Invalid("amount can have at most 2 decimal places");
        if (a.compareTo(MAX_AMOUNT) > 0) throw new Invalid("amount is not plausible");
        return a.setScale(2);
    }

    public static String text(Map<String, Object> args, String key, int max, String fallback) {
        Object v = args.get(key);
        if (!(v instanceof String s) || s.isBlank()) return fallback;
        String t = s.strip();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
