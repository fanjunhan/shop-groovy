package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.*

@CompileStatic
@MappedEntity('order_item')
class OrderItem {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @Relation(Relation.Kind.MANY_TO_ONE)
    Order order

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('product_id')
    Long productId

    @MappedProperty('sku')
    @Nullable
    String sku

    @MappedProperty('name')
    @Nullable
    String name

    @MappedProperty('qty')
    int qty

    @MappedProperty('unit_price_cents')
    long unitPriceCents

    OrderItem() {}

    OrderItem(String tenantId, Long productId, String sku, String name, int qty, long unitPriceCents) {
        this.tenantId = tenantId
        this.productId = productId
        this.sku = sku
        this.name = name
        this.qty = qty
        this.unitPriceCents = unitPriceCents
    }

    long lineTotalCents() { unitPriceCents * qty }
}
