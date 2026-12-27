package com.acme.shop.service

import com.acme.shop.domain.Product
import com.acme.shop.dto.ProductView
import com.acme.shop.error.ApiException
import com.acme.shop.repo.InventoryRepository
import com.acme.shop.repo.ProductRepository
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import jakarta.inject.Singleton

@CompileStatic
@Singleton
class CatalogService {

    private final ProductRepository products
    private final InventoryRepository inventory
    private final TenantContext tenantContext

    CatalogService(ProductRepository products, InventoryRepository inventory, TenantContext tenantContext) {
        this.products = products
        this.inventory = inventory
        this.tenantContext = tenantContext
    }

    @Timed('catalog.list')
    List<ProductView> listActive() {
        String t = tenantContext.require()
        Map<Long, Long> availableByProduct = inventory.sumAvailableByTenant(t)
                .collectEntries { row -> [((Number) row[0]).longValue(), ((Number) row[1]).longValue()] }
        products.findByTenantIdAndActiveTrueOrderByIdAsc(t).collect { toView(it, availableByProduct[it.id] ?: 0L) }
    }

    @Timed('catalog.get')
    ProductView get(Long productId) {
        String t = tenantContext.require()
        def p = products.findByTenantIdAndId(t, productId)
            .orElseThrow { new ApiException.NotFound("商品 ${productId} 不存在", 'PRODUCT_NOT_FOUND') }
        toView(p, inventory.sumAvailable(t, p.id))
    }

    Product requireActiveProduct(String tenantId, Long productId) {
        def p = products.findByTenantIdAndId(tenantId, productId)
            .orElseThrow { new ApiException.NotFound("商品 ${productId} 不存在", 'PRODUCT_NOT_FOUND') }
        if (!p.active) throw new ApiException.Conflict("商品 ${productId} 已下架", 'PRODUCT_INACTIVE')
        p
    }

    Product requireActiveBySku(String tenantId, String sku) {
        def p = products.findByTenantIdAndSku(tenantId, sku)
            .orElseThrow { new ApiException.NotFound("SKU ${sku} 不存在", 'PRODUCT_NOT_FOUND') }
        if (!p.active) throw new ApiException.Conflict("SKU ${sku} 已下架", 'PRODUCT_INACTIVE')
        p
    }

    Product create(String sku, String name, long priceCents) {
        String t = tenantContext.require()
        if (products.existsByTenantIdAndSku(t, sku)) {
            throw new ApiException.Conflict("SKU ${sku} 已存在", 'SKU_DUPLICATED')
        }
        products.save(new Product(t, sku, name, priceCents))
    }

    private static ProductView toView(Product p, long available) {
        def v = new ProductView()
        v.id = p.id
        v.sku = p.sku
        v.name = p.name
        v.priceCents = p.priceCents
        v.currency = p.currency
        v.available = available
        v
    }
}
