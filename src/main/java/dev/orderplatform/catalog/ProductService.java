package dev.orderplatform.catalog;

import dev.orderplatform.common.ApiException;
import dev.orderplatform.common.PageResponse;
import java.time.Clock;
import java.time.Instant;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProductService {

    private final ProductRepository products;
    private final InventoryRepository inventory;
    private final Clock clock;

    public ProductService(ProductRepository products, InventoryRepository inventory, Clock clock) {
        this.products = products;
        this.inventory = inventory;
        this.clock = clock;
    }

    @Transactional
    public ProductResponse create(CreateProductRequest request) {
        if (products.existsBySku(request.sku())) {
            throw duplicateSku(request.sku());
        }
        Instant now = clock.instant();
        try {
            Product product = products.saveAndFlush(
                    new Product(request.sku(), request.name(), request.description(), request.priceCents(), now));
            inventory.save(new Inventory(product.getId(), request.initialQuantity(), now));
            return ProductResponse.from(product);
        } catch (DataIntegrityViolationException e) {
            throw duplicateSku(request.sku()); // lost a race with a concurrent create of the same SKU
        }
    }

    @CacheEvict(cacheNames = "products", key = "#id")
    @Transactional
    public ProductResponse update(long id, UpdateProductRequest request) {
        Product product = products.findById(id).orElseThrow(() -> ApiException.notFound("Product", id));
        product.update(request.name(), request.description(), request.priceCents(), request.active(), clock.instant());
        return ProductResponse.from(product);
    }

    @Cacheable(cacheNames = "products", key = "#id")
    @Transactional(readOnly = true)
    public ProductResponse get(long id) {
        return products.findById(id)
                .map(ProductResponse::from)
                .orElseThrow(() -> ApiException.notFound("Product", id));
    }

    @Transactional(readOnly = true)
    public PageResponse<ProductResponse> list(Pageable pageable) {
        return PageResponse.of(products.findAll(pageable), ProductResponse::from);
    }

    private static ApiException duplicateSku(String sku) {
        return ApiException.conflict("duplicate-sku", "A product with SKU " + sku + " already exists");
    }
}
