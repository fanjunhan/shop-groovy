package com.acme.shop.controller

import com.acme.shop.dto.OrderDetail
import com.acme.shop.dto.OrderTrackingView
import com.acme.shop.dto.TrackingEventRequest
import com.acme.shop.service.AuditService
import com.acme.shop.service.OrderQueryService
import com.acme.shop.service.OrderService
import com.acme.shop.service.OrderTrackingService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.validation.Validated

/**
 * 管理端订单履约与物流轨迹接口（v4.3/v4.6，仅 ADMIN）：
 * 发货把订单从 PAID 推进到 FULFILLED，记录物流单号/发货时间，写审计并发出 order.fulfilled 事件；
 * 物流轨迹仅允许为 FULFILLED/COMPLETED 订单追加节点并写审计。
 * 普通用户、OPERATOR、AUDITOR 访问返回 403。
 */
@CompileStatic
@Validated
@Controller('/admin/orders')
class AdminOrderController {

    private final OrderService orders
    private final OrderQueryService query
    private final OrderTrackingService tracking
    private final AuditService audit
    private final TenantContext tenantContext
    private final AccessControl access

    AdminOrderController(OrderService orders, OrderQueryService query, OrderTrackingService tracking, AuditService audit,
                         TenantContext tenantContext, AccessControl access) {
        this.orders = orders
        this.query = query
        this.tracking = tracking
        this.audit = audit
        this.tenantContext = tenantContext
        this.access = access
    }

    /**
     * 发货：PAID → FULFILLED；trackingNo 可选（≤64 字符）。
     * 非 PAID（如 PENDING_STOCK/CANCELLED/REFUNDED）返回 409 ORDER_NOT_FULFILLABLE；
     * 重复发货返回 409 ORDER_ALREADY_FULFILLED；订单不存在返回 404。
     */
    @Post('/{orderNo}/fulfill')
    OrderDetail fulfill(@PathVariable String orderNo, @QueryValue @Nullable String trackingNo) {
        access.requireAdmin()
        String tenant = tenantContext.require()
        orders.fulfill(tenant, orderNo, trackingNo)
        def after = query.detail(tenant, orderNo)
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, 'ORDER_FULFILLED', 'ORDER', orderNo,
                "trackingNo=${after.trackingNo}; status=${after.status}; customerId=${after.customerId}")
        after
    }

    /**
     * 追加物流轨迹（v4.6）：仅 FULFILLED/COMPLETED 订单可追加；
     * description 必填且 ≤200 字符，location 可选且 ≤64 字符，occurredAtEpochMilli 为空时取当前时间。
     */
    @Post('/{orderNo}/tracking-events')
    OrderTrackingView addTrackingEvent(@PathVariable String orderNo, @Body TrackingEventRequest req) {
        access.requireAdmin()
        String tenant = tenantContext.require()
        tracking.addEvent(tenant, orderNo, req.description, req.location, req.occurredAtEpochMilli)
        def after = tracking.list(tenant, orderNo)
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, 'ORDER_TRACKING_UPDATED', 'ORDER', orderNo,
                "description=${req.description?.trim()}; location=${req.location?.trim()}; trackingNo=${after.trackingNo}")
        after
    }
}
