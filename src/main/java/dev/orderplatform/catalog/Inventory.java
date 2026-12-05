package dev.orderplatform.catalog;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * Stock level for one product. Quantity changes go through {@link InventoryRepository}'s atomic UPDATE queries,
 * never through read-modify-write on this entity, so concurrent orders cannot lose updates.
 */
@Entity
@Table(name = "inventory")
public class Inventory {

    @Id
    @Column(name = "product_id")
    private Long productId;

    @Column(name = "available_quantity", nullable = false)
    private int availableQuantity;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Inventory() {
        // for JPA
    }

    public Inventory(Long productId, int availableQuantity, Instant now) {
        this.productId = productId;
        this.availableQuantity = availableQuantity;
        this.updatedAt = now;
    }

    public Long getProductId() {
        return productId;
    }

    public int getAvailableQuantity() {
        return availableQuantity;
    }
}
