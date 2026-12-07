package com.platform.agent.tools;

/**
 * Everything a tool needs to know about the caller, set by code from the verified token. The model cannot supply or
 * change any of it: tool arguments never contain a user id.
 */
public record ToolContext(String userId, String token, String conversationId, boolean dryRun, String customerText) {
    /** True only if the CUSTOMER wrote this id in this conversation (not the model, not a tool result). */
    public boolean customerNamed(String orderId) { return customerText != null && customerText.toLowerCase().contains(orderId.toLowerCase()); }
}
