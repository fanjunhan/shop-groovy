package com.acme.shop.service

import com.acme.shop.dto.CartView
import com.acme.shop.repo.CartRepository
import groovy.transform.CompileStatic
import jakarta.inject.Singleton

@CompileStatic
@Singleton
class CartService {

    private final CartRepository cart
    private final CatalogService catalog

    CartService(CartRepository cart, CatalogService catalog) {
        this.cart = cart
        this.catalog = catalog
    }

    CartView view(String tenantId, String customerId) {
        def items = cart.load(tenantId, customerId)
        long total = items.isEmpty() ? 0L : (items.sum { it.lineTotalCents() } as long)
        new CartView(tenantId: tenantId, customerId: customerId, items: items, totalCents: total)
    }

    CartView addItem(String tenantId, String customerId, String sku, int qty) {
        def p = catalog.requireActiveBySku(tenantId, sku)
        cart.add(tenantId, customerId, p.id, p.sku, p.name, p.priceCents, qty)
        view(tenantId, customerId)
    }

    CartView updateQty(String tenantId, String customerId, Long productId, int qty) {
        cart.updateQty(tenantId, customerId, productId, qty)
        view(tenantId, customerId)
    }

    void clear(String tenantId, String customerId) {
        cart.clear(tenantId, customerId)
    }
}
