package com.acme.shop.event

import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 订单取消事件。库存不足、用户主动取消都会发；reason 便于下游区分是否要补偿优惠券/积分。
 */
@CompileStatic
@Serdeable
class OrderCancelled implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String orderNo
    String customerId
    String reason

    OrderCancelled() {}

    OrderCancelled(String tenantId, String orderNo, String customerId, String reason) {
        this.tenantId = tenantId
        this.orderNo = orderNo
        this.customerId = customerId
        this.reason = reason
    }

    @Override String type() { 'order.cancelled' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    String getReason() { reason }
}

/**
 * 订单超时事件。由对账任务判定（PENDING_STOCK 超过宽限期仍未确认），
 * 库存已按预留记录反向释放，下游需撤销预占的营销资源。
 */
@CompileStatic
@Serdeable
class OrderExpired implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String orderNo
    String customerId
    long totalCents

    OrderExpired() {}

    OrderExpired(String tenantId, String orderNo, String customerId, long totalCents) {
        this.tenantId = tenantId
        this.orderNo = orderNo
        this.customerId = customerId
        this.totalCents = totalCents
    }

    @Override String type() { 'order.expired' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    long getTotalCents() { totalCents }
}
