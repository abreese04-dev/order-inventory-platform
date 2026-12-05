package dev.orderplatform.outbox;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Relays outbox rows to Kafka.
 *
 * <ul>
 *   <li><b>At-least-once:</b> a row is marked published only after the broker acknowledged it (acks=all). A crash
 *       between the acknowledgement and the UPDATE means the event is sent again; consumers deduplicate on event id.</li>
 *   <li><b>Multiple instances:</b> {@code FOR UPDATE SKIP LOCKED} lets several app instances poll concurrently without
 *       sending the same row twice at the same time.</li>
 *   <li><b>Kafka down:</b> sends fail, rows stay unpublished with {@code attempts}/{@code last_error} updated, and the
 *       next poll retries. Order placement is unaffected because it only writes to PostgreSQL.</li>
 *   <li><b>Ordering:</b> rows are sent oldest first, keyed by order id (one partition per order). On the first failure
 *       the batch stops, so later events are not marked published ahead of an earlier one that failed.</li>
 * </ul>
 */
@Component
class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate transaction;
    private final OutboxProperties properties;
    private final Clock clock;

    OutboxPublisher(JdbcClient jdbc, KafkaTemplate<String, String> kafka, PlatformTransactionManager transactionManager,
                    OutboxProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.transaction = new TransactionTemplate(transactionManager);
        this.properties = properties;
        this.clock = clock;
    }

    record PendingEvent(UUID id, String aggregateId, String eventType, String payload) {
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval}")
    void publishPending() {
        int published;
        do {
            // One transaction per batch: row locks are held only while that batch is being sent.
            published = transaction.execute(status -> publishBatch());
        } while (published == properties.batchSize()); // a full batch means there may be a backlog; keep draining
    }

    /** @return number of events acknowledged by Kafka and marked published */
    int publishBatch() {
        List<PendingEvent> batch = jdbc.sql("""
                        SELECT id, aggregate_id, event_type, payload::text AS payload
                          FROM outbox_events
                         WHERE published_at IS NULL
                         ORDER BY created_at, id
                         LIMIT :limit
                           FOR UPDATE SKIP LOCKED
                        """)
                .param("limit", properties.batchSize())
                .query(PendingEvent.class)
                .list();
        if (batch.isEmpty()) {
            return 0;
        }

        // Send asynchronously so the producer can batch, then wait for acknowledgements in order.
        List<CompletableFuture<SendResult<String, String>>> sends = new ArrayList<>();
        for (PendingEvent event : batch) {
            CompletableFuture<SendResult<String, String>> send = send(event);
            sends.add(send);
            if (send.isCompletedExceptionally()) {
                break; // e.g. broker unreachable (metadata timeout): don't block once per remaining row
            }
        }

        List<UUID> acknowledged = new ArrayList<>();
        for (int i = 0; i < sends.size(); i++) {
            PendingEvent event = batch.get(i);
            try {
                sends.get(i).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
                acknowledged.add(event.id());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | TimeoutException e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                recordFailure(event.id(), cause);
                log.warn("Outbox publish failed for event {} ({}); will retry: {}",
                        event.id(), event.eventType(), cause.toString());
                break;
            }
        }

        if (!acknowledged.isEmpty()) {
            jdbc.sql("UPDATE outbox_events SET published_at = :now WHERE id IN (:ids)")
                    .param("now", Timestamp.from(clock.instant()))
                    .param("ids", acknowledged)
                    .update();
        }
        return acknowledged.size();
    }

    private CompletableFuture<SendResult<String, String>> send(PendingEvent event) {
        ProducerRecord<String, String> record =
                new ProducerRecord<>(properties.topic(), event.aggregateId(), event.payload());
        record.headers().add("eventType", event.eventType().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventId", event.id().toString().getBytes(StandardCharsets.UTF_8));
        try {
            return kafka.send(record);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private void recordFailure(UUID id, Throwable cause) {
        String message = String.valueOf(cause);
        jdbc.sql("UPDATE outbox_events SET attempts = attempts + 1, last_error = :error WHERE id = :id")
                .param("error", message.length() > 1000 ? message.substring(0, 1000) : message)
                .param("id", id)
                .update();
    }

    /** Published rows are kept for a while for debugging and manual replay, then deleted so the table stays small. */
    @Scheduled(cron = "${app.outbox.cleanup-cron:0 17 * * * *}")
    void deletePublished() {
        int deleted = jdbc.sql("DELETE FROM outbox_events WHERE published_at < :cutoff")
                .param("cutoff", Timestamp.from(clock.instant().minus(properties.retention())))
                .update();
        if (deleted > 0) {
            log.info("Deleted {} published outbox events older than {}", deleted, properties.retention());
        }
    }
}
