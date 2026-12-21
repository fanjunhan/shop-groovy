package com.acme.shop.dto

import com.acme.shop.domain.OrderTrackingEvent
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/** 追加物流轨迹请求（occurredAtEpochMilli 为空时使用当前时间）。 */
@CompileStatic
@Serdeable
class TrackingEventRequest {
    String description
    @Nullable String location
    @Nullable Long occurredAtEpochMilli
}

@CompileStatic
@Serdeable
class TrackingEventView {
    Long id
    String description
    @Nullable String location
    long occurredAtEpochMilli
    long createdAtEpochMilli

    static TrackingEventView of(OrderTrackingEvent e) {
        new TrackingEventView(
                id: e.id,
                description: e.description,
                location: e.location,
                occurredAtEpochMilli: e.occurredAt?.toEpochMilli() ?: 0L,
                createdAtEpochMilli: e.createdAt?.toEpochMilli() ?: 0L)
    }
}

/** 订单物流轨迹：订单号、当前物流单号、订单状态与按发生时间升序的轨迹节点。 */
@CompileStatic
@Serdeable
class OrderTrackingView {
    String orderNo
    @Nullable String trackingNo
    String status
    List<TrackingEventView> events = []
}
