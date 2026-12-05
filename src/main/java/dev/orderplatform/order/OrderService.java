package dev.orderplatform.order;

import dev.orderplatform.auth.AuthenticatedUser;
import dev.orderplatform.catalog.InventoryService;
import dev.orderplatform.catalog.Product;
import dev.orderplatform.catalog.ProductRepository;
import dev.orderplatform.common.ApiException;
import dev.orderplatform.common.PageResponse;
import dev.orderplatform.outbox.OutboxWriter;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderService {

    private final OrderRepository orders;
    private final ProductRepository products;
    private final InventoryService inventoryService;
    private final OutboxWriter outbox;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public OrderService(OrderRepository orders, ProductRepository products, InventoryService inventoryService,
                        OutboxWriter outbox, PlatformTransactionManager transactionManager, Clock clock) {
        this.orders = orders;
        this.products = products;
        this.inventoryService = inventoryService;
        this.outbox = outbox;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /**
     * Places an order exactly once per (user, Idempotency-Key).
     *
     * <p>Not {@code @Transactional} on purpose: if a concurrent request with the same key wins the race, our
     * transaction fails on the unique constraint and must be fully rolled back <em>before</em> we read the
     * winner's order in a fresh transaction.
     */
    public PlaceOrderResult placeOrder(long userId, String idempotencyKey, PlaceOrderRequest request) {
        rejectDuplicateProducts(request);
        String requestHash = RequestHasher.hash(request);

        Optional<Order> existing = orders.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }
        try {
            OrderResponse created = transaction.execute(
                    status -> createOrder(userId, idempotencyKey, requestHash, request));
            return new PlaceOrderResult(created, false);
        } catch (DataIntegrityViolationException e) {
            Order winner = orders.findByUserIdAndIdempotencyKey(userId, idempotencyKey).orElseThrow(() -> e);
            return replay(winner, requestHash);
        }
    }

    /** Runs inside one transaction: any failure (e.g. insufficient stock on one line) rolls back everything. */
    private OrderResponse createOrder(long userId, String idempotencyKey, String requestHash,
                                      PlaceOrderRequest request) {
        Map<Long, Product> productsById = loadOrderableProducts(request);
        Instant now = clock.instant();

        Order order = new Order(userId, idempotencyKey, requestHash, now);
        // Ascending product id: every transaction locks inventory rows in the same order, so no deadlocks.
        request.items().stream()
                .sorted(Comparator.comparing(OrderLine::productId))
                .forEach(line -> order.addItem(line.productId(), line.quantity(),
                        productsById.get(line.productId()).getPriceCents()));

        // Insert first: a duplicate Idempotency-Key fails here, before any stock is touched.
        orders.saveAndFlush(order);

        for (OrderItem item : order.getItems()) {
            if (!inventoryService.reserve(item.getProductId(), item.getQuantity())) {
                throw ApiException.conflict("insufficient-stock",
                        "Insufficient stock for product " + item.getProductId());
            }
        }
        // Same transaction: the event exists if and only if the order does.
        publish(OrderEvent.of(OrderEvent.ORDER_PLACED, order, now));
        return OrderResponse.from(order);
    }

    @Transactional
    public OrderResponse cancel(AuthenticatedUser caller, UUID orderId) {
        Order order = findAccessible(caller, orderId);
        if (orders.transition(orderId, OrderStatus.PENDING, OrderStatus.CANCELLED, clock.instant()) == 0) {
            throw ApiException.conflict("order-not-cancellable", "Only PENDING orders can be cancelled");
        }
        // Items are sorted by product id (@OrderBy), matching the lock order used when placing orders.
        for (OrderItem item : order.getItems()) {
            inventoryService.release(item.getProductId(), item.getQuantity());
        }
        Order cancelled = orders.findWithItemsById(orderId).orElseThrow();
        publish(OrderEvent.of(OrderEvent.ORDER_CANCELLED, cancelled, clock.instant()));
        return OrderResponse.from(cancelled);
    }

    private void publish(OrderEvent event) {
        outbox.append(event.eventId(), event.orderId().toString(), event.eventType(), event);
    }

    @Transactional(readOnly = true)
    public OrderResponse get(AuthenticatedUser caller, UUID orderId) {
        return OrderResponse.from(findAccessible(caller, orderId));
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> listOwn(long userId, Pageable pageable) {
        return PageResponse.of(orders.findByUserId(userId, pageable), OrderResponse::from);
    }

    private Order findAccessible(AuthenticatedUser caller, UUID orderId) {
        Optional<Order> order = caller.isAdmin()
                ? orders.findWithItemsById(orderId)
                : orders.findWithItemsByIdAndUserId(orderId, caller.id());
        return order.orElseThrow(() -> ApiException.notFound("Order", orderId));
    }

    private Map<Long, Product> loadOrderableProducts(PlaceOrderRequest request) {
        Set<Long> ids = request.items().stream().map(OrderLine::productId).collect(Collectors.toSet());
        Map<Long, Product> found = products.findAllById(ids).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));
        List<Long> unavailable = ids.stream()
                .filter(id -> !found.containsKey(id) || !found.get(id).isActive())
                .sorted()
                .toList();
        if (!unavailable.isEmpty()) {
            throw ApiException.unprocessable("product-unavailable", "Products not available: " + unavailable);
        }
        return found;
    }

    private static PlaceOrderResult replay(Order existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw ApiException.unprocessable("idempotency-key-reused",
                    "Idempotency-Key was already used with a different request body");
        }
        return new PlaceOrderResult(OrderResponse.from(existing), true);
    }

    private static void rejectDuplicateProducts(PlaceOrderRequest request) {
        Set<Long> seen = new HashSet<>();
        for (OrderLine line : request.items()) {
            if (!seen.add(line.productId())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "duplicate-product",
                        "Product " + line.productId() + " appears more than once; combine the quantities");
            }
        }
    }
}
