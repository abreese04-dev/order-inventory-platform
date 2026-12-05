package dev.orderplatform.catalog;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

record CreateProductRequest(
        @NotBlank @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9_-]+", message = "must contain only letters, digits, '-' or '_'")
        String sku,
        @NotBlank @Size(max = 200) String name,
        @Size(max = 2000) String description,
        @NotNull @PositiveOrZero Long priceCents,
        @NotNull @PositiveOrZero @Max(1_000_000) Integer initialQuantity) {
}

record UpdateProductRequest(
        @NotBlank @Size(max = 200) String name,
        @Size(max = 2000) String description,
        @NotNull @PositiveOrZero Long priceCents,
        @NotNull Boolean active) {
}

record AdjustInventoryRequest(@NotNull @Min(-1_000_000) @Max(1_000_000) Integer delta) {
}

record InventoryResponse(Long productId, int availableQuantity) {

    static InventoryResponse from(Inventory inventory) {
        return new InventoryResponse(inventory.getProductId(), inventory.getAvailableQuantity());
    }
}
