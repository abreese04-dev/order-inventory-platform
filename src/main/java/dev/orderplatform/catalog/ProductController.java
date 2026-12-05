package dev.orderplatform.catalog;

import dev.orderplatform.common.PageResponse;
import jakarta.validation.Valid;
import java.net.URI;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read endpoints are public; writes require ADMIN (enforced in SecurityConfig). */
@RestController
@RequestMapping("/api/products")
class ProductController {

    private final ProductService productService;
    private final InventoryService inventoryService;

    ProductController(ProductService productService, InventoryService inventoryService) {
        this.productService = productService;
        this.inventoryService = inventoryService;
    }

    @GetMapping
    PageResponse<ProductResponse> list(@PageableDefault(size = 20, sort = "id") Pageable pageable) {
        return productService.list(pageable);
    }

    @GetMapping("/{id}")
    ProductResponse get(@PathVariable long id) {
        return productService.get(id);
    }

    @PostMapping
    ResponseEntity<ProductResponse> create(@Valid @RequestBody CreateProductRequest request) {
        ProductResponse created = productService.create(request);
        return ResponseEntity.created(URI.create("/api/products/" + created.id())).body(created);
    }

    @PutMapping("/{id}")
    ProductResponse update(@PathVariable long id, @Valid @RequestBody UpdateProductRequest request) {
        return productService.update(id, request);
    }

    @GetMapping("/{id}/inventory")
    InventoryResponse inventory(@PathVariable long id) {
        return inventoryService.get(id);
    }

    @PostMapping("/{id}/inventory/adjustments")
    InventoryResponse adjustInventory(@PathVariable long id, @Valid @RequestBody AdjustInventoryRequest request) {
        return inventoryService.adjust(id, request.delta());
    }
}
