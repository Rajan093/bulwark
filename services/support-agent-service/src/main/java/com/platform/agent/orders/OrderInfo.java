package com.platform.agent.orders;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The slice of the Order service's order view the agent needs. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderInfo(String id, String customerId, String status, BigDecimal total, String currency, String failureReason,
                        Instant createdAt, Instant deliveredAt, List<Map<String, Object>> items) {}
