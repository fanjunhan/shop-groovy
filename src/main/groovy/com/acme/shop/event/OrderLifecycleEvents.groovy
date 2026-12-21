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
 * 订单发货事件（v4.3）。订单 PAID → FULFILLED 时随事务写入 outbox 并由 relay 投递。
 */
@CompileStatic
@Serdeable
class OrderFulfilled implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String orderNo
    String customerId
    String trackingNo

    OrderFulfilled() {}

    OrderFulfilled(String tenantId, String orderNo, String customerId, String trackingNo) {
        this.tenantId = tenantId
        this.orderNo = orderNo
        this.customerId = customerId
        this.trackingNo = trackingNo
    }

    @Override String type() { 'order.fulfilled' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    String getTrackingNo() { trackingNo }
}

/**
 * 订单完成事件（v4.4）。用户确认收货使订单 FULFILLED → COMPLETED 时随事务写入 outbox 并由 relay 投递。
 */
@CompileStatic
@Serdeable
class OrderCompleted implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String orderNo
    String customerId
    Instant receivedAt

    OrderCompleted() {}

    OrderCompleted(String tenantId, String orderNo, String customerId, Instant receivedAt) {
        this.tenantId = tenantId
        this.orderNo = orderNo
        this.customerId = customerId
        this.receivedAt = receivedAt
    }

    @Override String type() { 'order.completed' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    Instant getReceivedAt() { receivedAt }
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
