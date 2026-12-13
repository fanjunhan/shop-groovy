package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

/** 购物车 DTO。生产实现落 DynamoDB（PK=TENANT#t#CUST#c, SK=CART#ACTIVE, TTL=30d）。 */
@CompileStatic
@Serdeable
class CartItem {
    Long productId
    String sku
    String name
    int qty
    long unitPriceCents

    CartItem() {}

    CartItem(Long productId, String sku, String name, int qty, long unitPriceCents) {
        this.productId = productId
        this.sku = sku
        this.name = name
        this.qty = qty
        this.unitPriceCents = unitPriceCents
    }

    long lineTotalCents() { unitPriceCents * qty }
}
