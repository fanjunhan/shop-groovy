package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty
import io.micronaut.data.annotation.Transient

import java.time.Instant

/**
 * 库存预留租约（修复项 3）。
 *
 * <p>下单时先落 PENDING_STOCK 订单 + 一条 RESERVED 预留，库存扣减成功后才转 CONFIRMED。
 * 若进程在两个动作之间崩溃，预留会一直挂着 —— 由 OrderReconciliationJob 扫描过期预留
 * 并反向释放。bucketIndex 记录命中的分桶，回补才能落回同一行；-1 表示尚未扣减成功，
 * 对账时必须跳过，否则会出现「没扣却加回去」的反向超卖。
 */
@CompileStatic
@MappedEntity('stock_reservation')
class StockReservation {

    static enum Status {
        /** 已扣减，等待订单确认 */
        RESERVED,
        /** 订单已确认，预留转正，不再释放 */
        COMMITTED,
        /** 已释放（回滚或对账），不可重复释放 */
        RELEASED
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('order_id')
    Long orderId

    @MappedProperty('product_id')
    Long productId

    @MappedProperty('sku')
    @Nullable
    String sku

    @MappedProperty('qty')
    int qty

    @MappedProperty('bucket_index')
    int bucketIndex = -1

    @MappedProperty('status')
    Status status = Status.RESERVED

    @MappedProperty('expires_at')
    Instant expiresAt

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    StockReservation() {}

    @Transient
    boolean isReleasable() {
        status == Status.RESERVED && bucketIndex >= 0
    }
}
