package dev.orderplatform.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

record PlaceOrderRequest(@NotEmpty @Size(max = 50) List<@NotNull @Valid OrderLine> items) {
}

record OrderLine(@NotNull @Positive Long productId, @NotNull @Min(1) @Max(1000) Integer quantity) {
}

record OrderResponse(UUID id, OrderStatus status, long totalCents, List<OrderItemResponse> items,
                     Instant createdAt, Instant updatedAt) {

    static OrderResponse from(Order order) {
        return new OrderResponse(order.getId(), order.getStatus(), order.getTotalCents(),
                order.getItems().stream().map(OrderItemResponse::from).toList(),
                order.getCreatedAt(), order.getUpdatedAt());
    }
}

record OrderItemResponse(long productId, int quantity, long unitPriceCents) {

    static OrderItemResponse from(OrderItem item) {
        return new OrderItemResponse(item.getProductId(), item.getQuantity(), item.getUnitPriceCents());
    }
}

/** {@code replayed} is true when an earlier request with the same Idempotency-Key already created the order. */
record PlaceOrderResult(OrderResponse order, boolean replayed) {
}
