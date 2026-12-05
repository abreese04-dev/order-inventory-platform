package dev.orderplatform.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.orderplatform.catalog.InventoryService;
import dev.orderplatform.catalog.Product;
import dev.orderplatform.catalog.ProductRepository;
import dev.orderplatform.common.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import dev.orderplatform.outbox.OutboxWriter;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

/** Business rules of order placement, with the database mocked out. Concurrency is covered by integration tests. */
class OrderServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final long USER = 7L;

    private final OrderRepository orders = mock(OrderRepository.class);
    private final ProductRepository products = mock(ProductRepository.class);
    private final InventoryService inventory = mock(InventoryService.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private OrderService service;

    @BeforeEach
    void setUp() {
        service = new OrderService(orders, products, inventory, outbox, mock(PlatformTransactionManager.class),
                Clock.fixed(NOW, ZoneOffset.UTC));
        when(orders.findByUserIdAndIdempotencyKey(anyLong(), any())).thenReturn(Optional.empty());
        when(orders.saveAndFlush(any())).thenAnswer(invocation -> {
            Order order = invocation.getArgument(0);
            ReflectionTestUtils.setField(order, "id", UUID.randomUUID()); // what Hibernate does on persist
            return order;
        });
    }

    @Test
    void computesTotalFromCurrentPricesAndReservesInAscendingProductOrder() {
        when(products.findAllById(any())).thenReturn(List.of(product(5L, 300), product(2L, 1000)));
        when(inventory.reserve(anyLong(), anyInt())).thenReturn(true);

        PlaceOrderResult result = service.placeOrder(USER, "k1", request(line(5L, 2), line(2L, 1)));

        assertThat(result.replayed()).isFalse();
        assertThat(result.order().totalCents()).isEqualTo(2 * 300 + 1000);
        assertThat(result.order().status()).isEqualTo(OrderStatus.PENDING);
        InOrder lockOrder = inOrder(inventory);
        lockOrder.verify(inventory).reserve(2L, 1);
        lockOrder.verify(inventory).reserve(5L, 2);
        ArgumentCaptor<OrderEvent> event = ArgumentCaptor.forClass(OrderEvent.class);
        verify(outbox).append(any(), any(), eq(OrderEvent.ORDER_PLACED), event.capture());
        assertThat(event.getValue().totalCents()).isEqualTo(1600);
        assertThat(event.getValue().items()).extracting(OrderEvent.Item::productId).containsExactly(2L, 5L);
    }

    @Test
    void insufficientStockOnAnyLineFailsTheWholeOrder() {
        when(products.findAllById(any())).thenReturn(List.of(product(1L, 100), product(2L, 100)));
        when(inventory.reserve(1L, 1)).thenReturn(true);
        when(inventory.reserve(2L, 1)).thenReturn(false);

        assertThatThrownBy(() -> service.placeOrder(USER, "k1", request(line(1L, 1), line(2L, 1))))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("insufficient-stock");
        verify(outbox, never()).append(any(), any(), any(), any());
    }

    @Test
    void inactiveOrMissingProductsAreRejectedBeforeAnyStockIsReserved() {
        Product inactive = product(1L, 100);
        inactive.update("x", null, 100, false, NOW);
        when(products.findAllById(any())).thenReturn(List.of(inactive));

        assertThatThrownBy(() -> service.placeOrder(USER, "k1", request(line(1L, 1), line(2L, 1))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("[1, 2]")
                .extracting("code").isEqualTo("product-unavailable");
        verify(inventory, never()).reserve(anyLong(), anyInt());
    }

    @Test
    void duplicateProductLinesAreRejected() {
        assertThatThrownBy(() -> service.placeOrder(USER, "k1", request(line(1L, 1), line(1L, 2))))
                .extracting("code").isEqualTo("duplicate-product");
    }

    @Test
    void existingKeyWithSameBodyReplaysWithoutTouchingStock() {
        PlaceOrderRequest request = request(line(1L, 1));
        Order existing = new Order(USER, "k1", RequestHasher.hash(request), NOW);
        when(orders.findByUserIdAndIdempotencyKey(USER, "k1")).thenReturn(Optional.of(existing));

        PlaceOrderResult result = service.placeOrder(USER, "k1", request);

        assertThat(result.replayed()).isTrue();
        verify(orders, never()).saveAndFlush(any());
        verify(inventory, never()).reserve(anyLong(), anyInt());
    }

    @Test
    void existingKeyWithDifferentBodyIsRejected() {
        Order existing = new Order(USER, "k1", RequestHasher.hash(request(line(1L, 1))), NOW);
        when(orders.findByUserIdAndIdempotencyKey(USER, "k1")).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.placeOrder(USER, "k1", request(line(1L, 2))))
                .extracting("code").isEqualTo("idempotency-key-reused");
    }

    @Test
    void losingAConcurrentRaceOnTheSameKeyReturnsTheWinnersOrder() {
        PlaceOrderRequest request = request(line(1L, 1));
        Order winner = new Order(USER, "k1", RequestHasher.hash(request), NOW);
        when(products.findAllById(any())).thenReturn(List.of(product(1L, 100)));
        doThrow(new DataIntegrityViolationException("uq_orders_user_idempotency_key")).when(orders).saveAndFlush(any());
        when(orders.findByUserIdAndIdempotencyKey(USER, "k1"))
                .thenReturn(Optional.empty())       // pre-check: nobody has the key yet
                .thenReturn(Optional.of(winner));   // after our insert lost the race

        PlaceOrderResult result = service.placeOrder(USER, "k1", request);

        assertThat(result.replayed()).isTrue();
        verify(inventory, never()).reserve(anyLong(), anyInt());
    }

    private static Product product(long id, long priceCents) {
        Product product = new Product("SKU-" + id, "Product " + id, null, priceCents, NOW);
        ReflectionTestUtils.setField(product, "id", id);
        return product;
    }

    private static PlaceOrderRequest request(OrderLine... lines) {
        return new PlaceOrderRequest(List.of(lines));
    }

    private static OrderLine line(long productId, int quantity) {
        return new OrderLine(productId, quantity);
    }
}
