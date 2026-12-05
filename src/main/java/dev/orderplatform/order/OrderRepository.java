package dev.orderplatform.order;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    @EntityGraph(attributePaths = "items")
    Optional<Order> findWithItemsById(UUID id);

    /** Customers can only load their own orders; anything else looks like "not found". */
    @EntityGraph(attributePaths = "items")
    Optional<Order> findWithItemsByIdAndUserId(UUID id, long userId);

    @EntityGraph(attributePaths = "items")
    Optional<Order> findByUserIdAndIdempotencyKey(long userId, String idempotencyKey);

    /** Items are loaded in batches (hibernate.default_batch_fetch_size), avoiding N+1 and in-memory paging. */
    Page<Order> findByUserId(long userId, Pageable pageable);

    /**
     * Compare-and-set on status. Concurrent cancel and confirm both target PENDING; PostgreSQL serializes the two
     * UPDATEs on the row lock and re-checks the WHERE clause, so exactly one returns 1.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE CustomerOrder o SET o.status = :to, o.updatedAt = :now
             WHERE o.id = :id AND o.status = :from
            """)
    int transition(@Param("id") UUID id, @Param("from") OrderStatus from, @Param("to") OrderStatus to,
                   @Param("now") Instant now);
}
