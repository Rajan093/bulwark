package com.platform.notification;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Dev/inspection only: not routed through the gateway. */
@RestController
public class NotificationController {
    private final JdbcTemplate jdbc;
    public NotificationController(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @GetMapping("/notifications")
    public List<Map<String, Object>> list(@RequestParam String orderId) {
        return jdbc.queryForList("SELECT event_id, type, message FROM notification WHERE order_id = ? ORDER BY id", orderId);
    }
}
