package dev.orderplatform.order;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Integration event published to Kafka (topic {@code order-events}, key = order id) via the outbox.
 * {@code eventId} is unique per event and is what consumers deduplicate on.
 */
public record OrderEvent(UUID eventId, String eventType, Instant occurredAt, UUID orderId, long userId,
                         long totalCents, List<Item> items) {

    public static final String ORDER_PLACED = "OrderPlaced";
    public static final String ORDER_CANCELLED = "OrderCancelled";

    public record Item(long productId, int quantity, long unitPriceCents) {
    }

    static OrderEvent of(String eventType, Order order, Instant now) {
        List<Item> items = order.getItems().stream()
                .map(item -> new Item(item.getProductId(), item.getQuantity(), item.getUnitPriceCents()))
                .toList();
        return new OrderEvent(UUID.randomUUID(), eventType, now, order.getId(), order.getUserId(),
                order.getTotalCents(), items);
    }
}
