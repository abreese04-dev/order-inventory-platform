package dev.orderplatform.catalog;

import java.time.Instant;

/** Public view of a product. Deliberately excludes stock, which changes too often to cache with the product. */
public record ProductResponse(
        Long id, String sku, String name, String description, long priceCents, boolean active, Instant updatedAt) {

    static ProductResponse from(Product product) {
        return new ProductResponse(product.getId(), product.getSku(), product.getName(), product.getDescription(),
                product.getPriceCents(), product.isActive(), product.getUpdatedAt());
    }
}
