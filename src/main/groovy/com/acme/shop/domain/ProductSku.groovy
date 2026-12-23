package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 商品 SKU（具体规格）。同一 SPU（product）下可有多个 SKU：
 * 例：SPU=T恤，SKU=红色-L码 / 蓝色-XL码。
 *
 * <p>SKU 拥有独立定价与库存维度；下单时必须指定 skuId。
 * 旧数据（无 SKU）回退到 product_id 维度，保持向后兼容。
 */
@CompileStatic
@Serdeable
@MappedEntity('product_sku')
class ProductSku {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('product_id')
    Long productId

    @MappedProperty('sku_code')
    String skuCode

    @MappedProperty('sku_name')
    String skuName

    @MappedProperty('price_cents')
    Long priceCents   // null 表示继承 SPU 价

    @MappedProperty('currency')
    String currency = 'CNY'

    @MappedProperty('attributes')
    @Nullable
    String attributes   // JSON: {"color":"红","size":"L"}

    @MappedProperty('active')
    boolean active = true

    @MappedProperty('version')
    @Version
    long version

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    ProductSku() {}

    ProductSku(String tenantId, Long productId, String skuCode, String skuName, Long priceCents) {
        this.tenantId = tenantId
        this.productId = productId
        this.skuCode = skuCode
        this.skuName = skuName
        this.priceCents = priceCents
    }
}
