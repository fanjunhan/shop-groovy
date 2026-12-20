package com.acme.shop.controller

import com.acme.shop.dto.OrderDetail
import com.acme.shop.service.AuditService
import com.acme.shop.service.OrderQueryService
import com.acme.shop.service.OrderService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.validation.Validated

/**
 * 管理端订单履约接口（v4.3，仅 ADMIN）：
 * 发货把订单从 PAID 推进到 FULFILLED，记录物流单号/发货时间，写审计并发出 order.fulfilled 事件。
 * 普通用户、OPERATOR、AUDITOR 访问返回 403。
 */
@CompileStatic
@Validated
@Controller('/admin/orders')
class AdminOrderController {

    private final OrderService orders
    private final OrderQueryService query
    private final AuditService audit
    private final TenantContext tenantContext
    private final AccessControl access

    AdminOrderController(OrderService orders, OrderQueryService query, AuditService audit,
                         TenantContext tenantContext, AccessControl access) {
        this.orders = orders
        this.query = query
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
}
