package dev.orderplatform.fulfillment;

import dev.orderplatform.order.OrderEvent;
import dev.orderplatform.order.OrderRepository;
import dev.orderplatform.order.OrderStatus;
import java.sql.Timestamp;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Simulated downstream fulfillment: confirms orders when their OrderPlaced event arrives.
 *
 * <p>Idempotent: the event id is inserted into {@code processed_events} in the same transaction as the side effect.
 * A redelivered event finds its id already there and is skipped. If two consumers race on the same event, the second
 * INSERT waits for the first transaction and then inserts nothing.
 */
@Service
public class FulfillmentService {

    private static final Logger log = LoggerFactory.getLogger(FulfillmentService.class);

    private final JdbcClient jdbc;
    private final OrderRepository orders;
    private final Clock clock;

    public FulfillmentService(JdbcClient jdbc, OrderRepository orders, Clock clock) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.clock = clock;
    }

    /** @return false if this event was already processed (duplicate delivery) */
    @Transactional
    public boolean handle(OrderEvent event) {
        int inserted = jdbc.sql("""
                        INSERT INTO processed_events (event_id, processed_at) VALUES (:id, :now)
                        ON CONFLICT (event_id) DO NOTHING
                        """)
                .param("id", event.eventId())
                .param("now", Timestamp.from(clock.instant()))
                .update();
        if (inserted == 0) {
            log.info("Skipping duplicate event {} ({})", event.eventId(), event.eventType());
            return false;
        }

        if (OrderEvent.ORDER_PLACED.equals(event.eventType())) {
            confirm(event);
        }
        // Other event types (OrderCancelled) need no fulfillment action; they are still recorded as processed.
        return true;
    }

    private void confirm(OrderEvent event) {
        int updated = orders.transition(event.orderId(), OrderStatus.PENDING, OrderStatus.CONFIRMED, clock.instant());
        if (updated == 1) {
            log.info("Order {} confirmed", event.orderId());
            return;
        }
        if (!orders.existsById(event.orderId())) {
            // Cannot happen for events written by the outbox (event and order commit together), so this is a data
            // problem: throw, let the error handler retry, then park the event in the dead-letter topic.
            throw new IllegalStateException("OrderPlaced event " + event.eventId() + " refers to unknown order "
                    + event.orderId());
        }
        // Lost the race with a customer cancellation (compare-and-set on status): nothing to fulfil.
        log.info("Order {} is no longer PENDING; not confirming", event.orderId());
    }
}
