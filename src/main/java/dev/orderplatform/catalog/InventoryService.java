package dev.orderplatform.catalog;

import dev.orderplatform.common.ApiException;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InventoryService {

    private final InventoryRepository inventory;
    private final Clock clock;

    public InventoryService(InventoryRepository inventory, Clock clock) {
        this.inventory = inventory;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public InventoryResponse get(long productId) {
        return inventory.findById(productId)
                .map(InventoryResponse::from)
                .orElseThrow(() -> ApiException.notFound("Product", productId));
    }

    /**
     * Reserves stock inside the caller's transaction (order placement).
     * @return false if there was not enough stock; the caller must then roll back its transaction.
     */
    @Transactional
    public boolean reserve(long productId, int quantity) {
        return inventory.reserve(productId, quantity, clock.instant()) == 1;
    }

    /** Returns previously reserved stock (order cancellation). */
    @Transactional
    public void release(long productId, int quantity) {
        inventory.adjust(productId, quantity, clock.instant());
    }

    @Transactional
    public InventoryResponse adjust(long productId, int delta) {
        if (!inventory.existsById(productId)) {
            throw ApiException.notFound("Product", productId);
        }
        if (inventory.adjust(productId, delta, clock.instant()) == 0) {
            throw ApiException.conflict("insufficient-stock",
                    "Adjustment of " + delta + " would make stock negative for product " + productId);
        }
        return get(productId);
    }
}
