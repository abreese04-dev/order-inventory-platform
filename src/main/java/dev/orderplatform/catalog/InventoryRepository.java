package dev.orderplatform.catalog;

import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Stock changes are single conditional UPDATE statements. PostgreSQL takes a row lock for the UPDATE and
 * re-evaluates the WHERE clause against the latest committed row, so two concurrent orders for the last unit
 * cannot both succeed: the second one sees available_quantity = 0 and updates 0 rows.
 */
public interface InventoryRepository extends JpaRepository<Inventory, Long> {

    /**
     * @return 1 if the stock was reserved, 0 if there was not enough.
     * Does not clear the persistence context: it runs inside order placement after the new order is persisted.
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE Inventory i
               SET i.availableQuantity = i.availableQuantity - :quantity, i.updatedAt = :now
             WHERE i.productId = :productId AND i.availableQuantity >= :quantity
            """)
    int reserve(@Param("productId") long productId, @Param("quantity") int quantity, @Param("now") Instant now);

    /** Adds or removes stock; refuses (returns 0) if the result would be negative. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Inventory i
               SET i.availableQuantity = i.availableQuantity + :delta, i.updatedAt = :now
             WHERE i.productId = :productId AND i.availableQuantity + :delta >= 0
            """)
    int adjust(@Param("productId") long productId, @Param("delta") int delta, @Param("now") Instant now);
}
