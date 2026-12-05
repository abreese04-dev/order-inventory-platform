package dev.orderplatform.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appends an event to the outbox table as part of the caller's transaction, so the event exists if and only if the
 * state change it describes was committed. This replaces the unsafe "write DB, then send to Kafka" dual write.
 */
@Component
public class OutboxWriter {

    private final JdbcClient jdbc;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OutboxWriter(JdbcClient jdbc, JsonMapper jsonMapper, Clock clock) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /** MANDATORY: appending outside a transaction would defeat the purpose, so it fails loudly instead. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(UUID eventId, String aggregateId, String eventType, Object payload) {
        jdbc.sql("""
                        INSERT INTO outbox_events (id, aggregate_id, event_type, payload, created_at)
                        VALUES (:id, :aggregateId, :eventType, CAST(:payload AS jsonb), :createdAt)
                        """)
                .param("id", eventId)
                .param("aggregateId", aggregateId)
                .param("eventType", eventType)
                .param("payload", jsonMapper.writeValueAsString(payload))
                .param("createdAt", Timestamp.from(clock.instant()))
                .update();
    }
}
