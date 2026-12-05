package dev.orderplatform.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param topic        Kafka topic for order events
 * @param pollInterval delay between publisher runs
 * @param batchSize    max rows locked and sent per transaction
 * @param sendTimeout  max wait for one broker acknowledgement
 * @param retention    how long published rows are kept (for debugging/replay) before cleanup
 */
@ConfigurationProperties("app.outbox")
public record OutboxProperties(String topic, Duration pollInterval, int batchSize, Duration sendTimeout,
                               Duration retention) {
}
