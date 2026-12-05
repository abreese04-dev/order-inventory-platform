package dev.orderplatform.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Topics are declared in code and created at startup by Spring's KafkaAdmin, so a fresh environment needs no manual
 * setup. Three partitions allow up to three consumer threads; the dead-letter topic has the same partition count
 * because failed records are republished to the same partition number.
 */
@Configuration
@EnableScheduling
class KafkaTopicsConfig {

    static final int PARTITIONS = 3;

    @Bean
    NewTopic orderEventsTopic(OutboxProperties properties) {
        return TopicBuilder.name(properties.topic()).partitions(PARTITIONS).replicas(1).build();
    }

    @Bean
    NewTopic orderEventsDeadLetterTopic(OutboxProperties properties) {
        return TopicBuilder.name(properties.topic() + ".DLT").partitions(PARTITIONS).replicas(1).build();
    }
}
