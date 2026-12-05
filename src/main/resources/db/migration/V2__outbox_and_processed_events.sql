-- Transactional outbox: events are written in the same transaction as the state change they describe,
-- then published to Kafka by OutboxPublisher. Guarantees at-least-once delivery without a DB/Kafka dual write.
CREATE TABLE outbox_events (
    id           UUID          PRIMARY KEY,           -- doubles as the event id consumers deduplicate on
    aggregate_id VARCHAR(64)   NOT NULL,              -- Kafka message key (order id): per-order ordering
    event_type   VARCHAR(50)   NOT NULL,
    payload      JSONB         NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL,
    published_at TIMESTAMPTZ,
    attempts     INT           NOT NULL DEFAULT 0,
    last_error   VARCHAR(1000)
);

-- The publisher only ever scans unpublished rows; a partial index keeps that scan small as the table grows.
CREATE INDEX idx_outbox_unpublished ON outbox_events (created_at) WHERE published_at IS NULL;

-- Consumer-side deduplication: inserted in the same transaction as the consumer's side effect.
CREATE TABLE processed_events (
    event_id     UUID        PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL
);
