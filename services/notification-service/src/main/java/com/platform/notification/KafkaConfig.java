package com.platform.notification;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Failure policy: retry a few times quickly, then park the message on "<topic>.DLT" and MOVE ON.
 * Without the dead-letter step, one poison message would block every event behind it forever.
 */
@Configuration
@ConditionalOnProperty(name = "app.listener-enabled", havingValue = "true")
public class KafkaConfig {

    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<Object, Object> template,
                                     @Value("${app.retry.attempts}") long attempts, @Value("${app.retry.backoff-ms}") long backoffMs) {
        var recoverer = new DeadLetterPublishingRecoverer(template);       // default target: <original topic>.DLT, same partition number
        return new DefaultErrorHandler(recoverer, new FixedBackOff(backoffMs, attempts));
    }

    /**
     * The same definition as the Order service's (3 partitions). Whichever service starts first creates the topic correctly.
     * Found by a clean-start test: a brand-new Kafka let THIS consumer auto-create the topic with the broker default of 1 partition,
     * the Order service then grew it to 3, and the consumer (still holding 1 partition) never read the events on the other two.
     */
    @Bean NewTopic sourceTopic(@Value("${app.topic}") String topic) {
        return TopicBuilder.name(topic).partitions(3).replicas(1).build();
    }

    @Bean NewTopic deadLetterTopic(@Value("${app.topic}") String topic) {
        return TopicBuilder.name(topic + ".DLT").partitions(3).replicas(1).build();   // must have >= as many partitions as the source topic
    }
}
