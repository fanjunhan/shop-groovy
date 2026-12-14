package com.acme.shop.event

import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/** 域事件出口契约。生产实现 EventBridgePublisher，本地/测试 InMemoryEventBus。 */
interface DomainEvent {

    String type()

    String eventId()

    String tenantId()

    Instant occurredAt()
}

/** order.placed —— 只有在支付成功之后才发布，避免“可能成功”的歧义事件。 */
@CompileStatic
@Serdeable
class OrderPlaced implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String orderNo
    String customerId
    long totalCents
    String currency = 'CNY'

    OrderPlaced() {}

    OrderPlaced(String tenantId, String orderNo, String customerId, long totalCents) {
        this(tenantId, orderNo, customerId, totalCents, 'CNY')
    }

    OrderPlaced(String tenantId, String orderNo, String customerId, long totalCents, String currency) {
        this.tenantId = tenantId
        this.orderNo = orderNo
        this.customerId = customerId
        this.totalCents = totalCents
        this.currency = currency
    }

    @Override String type() { 'order.placed' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    long getTotalCents() { totalCents }
    String getCurrency() { currency }
}
