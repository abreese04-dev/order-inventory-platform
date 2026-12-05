package dev.orderplatform.fulfillment;

import dev.orderplatform.order.OrderEvent;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka entry point for fulfillment. Offsets are committed by the listener container only after this method returns,
 * so a crash mid-processing means redelivery (at-least-once), which {@link FulfillmentService} tolerates.
 */
@Component
class FulfillmentConsumer {

    static final String LISTENER_ID = "fulfillment";

    private final FulfillmentService fulfillment;
    private final JsonMapper jsonMapper;

    FulfillmentConsumer(FulfillmentService fulfillment, JsonMapper jsonMapper) {
        this.fulfillment = fulfillment;
        this.jsonMapper = jsonMapper;
    }

    @KafkaListener(id = LISTENER_ID, topics = "${app.outbox.topic}", groupId = "fulfillment")
    void onOrderEvent(String payload) {
        // A JacksonException here is classified as not retryable and goes straight to the dead-letter topic.
        OrderEvent event = jsonMapper.readValue(payload, OrderEvent.class);
        fulfillment.handle(event);
    }
}
