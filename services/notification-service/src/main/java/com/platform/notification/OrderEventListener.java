package com.platform.notification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.listener-enabled", havingValue = "true")
public class OrderEventListener {
    private final NotificationHandler handler;
    public OrderEventListener(NotificationHandler handler) { this.handler = handler; }

    @KafkaListener(topics = "${app.topic}")
    public void onEvent(String payload) { handler.handle(payload); }   // throws => error handler retries, then dead-letters
}
