package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 商品主数据。tenantId 作为联合主键首列 —— 所有查询必须以它打头，
 * 为后续 RLS / 分库迁移留路。生产表上加 tenant_id GIN/B-tree 索引。
 */
@CompileStatic
@Serdeable
@MappedEntity('product')
class Product {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('sku')
    String sku

    @MappedProperty('name')
    String name

    @MappedProperty('price_cents')
    long priceCents

    @MappedProperty('currency')
    String currency = 'CNY'

    @MappedProperty('active')
    boolean active = true

    @MappedProperty('version')
    @Version
    long version

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    Product() {}

    Product(String tenantId, String sku, String name, long priceCents) {
        this.tenantId = tenantId
        this.sku = sku
        this.name = name
        this.priceCents = priceCents
    }
}
