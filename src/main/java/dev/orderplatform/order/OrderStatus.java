package dev.orderplatform.order;

public enum OrderStatus {
    /** Stock reserved, waiting for fulfillment. The only state that can transition. */
    PENDING,
    CONFIRMED,
    CANCELLED
}
