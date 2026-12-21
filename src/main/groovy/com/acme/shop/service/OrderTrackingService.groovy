package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.domain.OrderTrackingEvent
import com.acme.shop.dto.OrderTrackingView
import com.acme.shop.dto.TrackingEventView
import com.acme.shop.error.ApiException
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OrderTrackingEventRepository
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import jakarta.transaction.Transactional

import java.time.Instant

/**
 * 订单物流轨迹（v4.6）：仅 FULFILLED/COMPLETED 订单允许追加轨迹；
 * 查询按 occurred_at、id 升序返回，强制租户隔离。
 */
@CompileStatic
@Singleton
class OrderTrackingService {

    private static final Instant MIN_TRACKING_TIME = Instant.EPOCH
    private static final Instant MAX_TRACKING_TIME = Instant.parse('9999-12-31T23:59:59Z')

    private final OrderRepository orders
    private final OrderTrackingEventRepository events

    OrderTrackingService(OrderRepository orders, OrderTrackingEventRepository events) {
        this.orders = orders
        this.events = events
    }

    OrderTrackingView list(String tenantId, String orderNo) {
        Order order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        new OrderTrackingView(
                orderNo: order.orderNo,
                trackingNo: order.trackingNo,
                status: order.status?.name(),
                events: events.findEvents(tenantId, orderNo)
                        .collect { TrackingEventView.of(it) })
    }

    @Transactional(rollbackOn = Throwable)
    TrackingEventView addEvent(String tenantId, String orderNo, String description,
                               @Nullable String location, @Nullable Long occurredAtEpochMilli) {
        Order order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        if (order.status != Order.Status.FULFILLED && order.status != Order.Status.COMPLETED) {
            throw new ApiException.Conflict("订单 $orderNo 当前状态 ${order.status}，仅 FULFILLED/COMPLETED 可追加物流轨迹",
                    'ORDER_NOT_SHIPPED')
        }
        String desc = description?.trim()
        if (!desc) {
            throw new ApiException.BadRequest('物流轨迹描述不能为空', 'TRACKING_DESCRIPTION_REQUIRED')
        }
        if (desc.length() > 200) {
            throw new ApiException.BadRequest('物流轨迹描述不能超过 200 个字符', 'TRACKING_DESCRIPTION_TOO_LONG')
        }
        String loc = location?.trim() ? location.trim() : null
        if (loc != null && loc.length() > 64) {
            throw new ApiException.BadRequest('物流位置不能超过 64 个字符', 'TRACKING_LOCATION_TOO_LONG')
        }
        Instant occurredAt = occurredAtEpochMilli != null ? Instant.ofEpochMilli(occurredAtEpochMilli) : Instant.now()
        if (occurredAt.isBefore(MIN_TRACKING_TIME) || occurredAt.isAfter(MAX_TRACKING_TIME)) {
            throw new ApiException.BadRequest('物流轨迹发生时间超出允许范围', 'TRACKING_TIME_INVALID')
        }
        def saved = events.save(new OrderTrackingEvent(
                tenantId: tenantId,
                orderId: order.id,
                orderNo: order.orderNo,
                trackingNo: order.trackingNo,
                description: desc,
                location: loc,
                occurredAt: occurredAt))
        TrackingEventView.of(saved)
    }
}
