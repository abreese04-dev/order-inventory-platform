package dev.orderplatform.fulfillment;

import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.core.JacksonException;

/**
 * What happens when the fulfillment listener throws:
 * <ul>
 *   <li>Malformed message (JSON error): retrying cannot help, so it goes straight to {@code order-events.DLT}.</li>
 *   <li>Database unreachable: every message would fail the same way, so retry the same record every 2s until the
 *       database is back. Sending them to the DLT would turn a short outage into manual cleanup.</li>
 *   <li>Anything else: 3 retries with exponential backoff (200ms, 400ms, 800ms), then the DLT so one bad record
 *       cannot block its partition forever.</li>
 * </ul>
 * Retries are blocking (the partition waits). Spring's non-blocking retry topics would avoid that, at the cost of
 * extra topics and losing per-order ordering; for this volume, blocking is simpler and preserves order.
 */
@Configuration
class ConsumerErrorHandlingConfig {

    static final long INITIAL_BACKOFF_MS = 200;
    static final int MAX_RETRIES = 3;

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> new TopicPartition(record.topic() + ".DLT", record.partition()));

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(MAX_RETRIES);
        backOff.setInitialInterval(INITIAL_BACKOFF_MS);
        backOff.setMultiplier(2.0);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(JacksonException.class);
        handler.setBackOffFunction((record, exception) -> isDatabaseUnavailable(exception)
                ? new FixedBackOff(2000, FixedBackOff.UNLIMITED_ATTEMPTS)
                : null); // null = use the default backoff above
        return handler;
    }

    static boolean isDatabaseUnavailable(Throwable exception) {
        for (Throwable t = exception; t != null; t = t.getCause()) {
            if (t instanceof DataAccessResourceFailureException
                    || t instanceof CannotCreateTransactionException
                    || t instanceof TransientDataAccessException) {
                return true;
            }
        }
        return false;
    }
}
