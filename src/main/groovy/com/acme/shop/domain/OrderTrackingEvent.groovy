package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 订单物流轨迹节点（v4.6）：由 ADMIN 为已发货/已完成订单追加，按发生时间升序查询。
 */
@CompileStatic
@Serdeable
@MappedEntity('order_tracking_event')
class OrderTrackingEvent {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('order_id')
    Long orderId

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('tracking_no')
    @Nullable
    String trackingNo

    @MappedProperty('description')
    String description

    @MappedProperty('location')
    @Nullable
    String location

    @MappedProperty('occurred_at')
    Instant occurredAt

    /** 承运商事件ID，用于物流自动同步去重（v4.8） */
    @MappedProperty('carrier_event_id')
    @Nullable
    String carrierEventId

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    OrderTrackingEvent() {}
}
