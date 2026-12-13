package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.*

/**
 * 库存分桶：同一 (tenantId, productId) 拆成 N 行，
 * 下单随机命中一桶做条件更新，把单行热点拆成 N 行，降低乐观锁冲突率。
 * 对应生产 DynamoDB 设计：PK=TENANT#t#PRODUCT#p, SK=BUCKET#n。
 */
@CompileStatic
@MappedEntity('inventory_item')
class InventoryItem {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('product_id')
    Long productId

    @MappedProperty('bucket')
    int bucket

    @MappedProperty('available')
    int available

    @MappedProperty('reserved')
    int reserved = 0

    @MappedProperty('version')
    @Version
    long version

    InventoryItem() {}

    InventoryItem(String tenantId, Long productId, int bucket, int available) {
        this.tenantId = tenantId
        this.productId = productId
        this.bucket = bucket
        this.available = available
    }

    boolean tryReserve(int qty) {
        if (qty <= 0 || available < qty) return false
        available -= qty
        reserved  += qty
        true
    }

    void release(int qty) {
        if (qty <= 0) return
        available += qty
        reserved  = Math.max(0, reserved - qty)
    }
}
