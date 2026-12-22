package com.acme.shop.controller

import com.acme.shop.domain.Order
import com.acme.shop.dto.OrderDetail
import com.acme.shop.dto.OrderSummary
import com.acme.shop.dto.OrderTrackingView
import com.acme.shop.dto.Page
import com.acme.shop.dto.RefundView
import com.acme.shop.dto.ReturnView
import com.acme.shop.error.ApiException
import com.acme.shop.payment.RefundService
import com.acme.shop.service.AuditService
import com.acme.shop.service.OrderQueryService
import com.acme.shop.service.OrderReturnService
import com.acme.shop.service.OrderService
import com.acme.shop.service.OrderTrackingService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.validation.Validated
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min

import java.time.Instant
import java.util.Locale

/**
 * 订单用户侧查询与取消。
 *
 * <p>普通用户只能查询/取消自己的订单；ADMIN 可代查任意客户，列表不传 customerId 时查看本租户全部。
 */
@CompileStatic
@Validated
@Controller('/api/orders')
class OrderController {

    private final OrderQueryService query
    private final OrderService orders
    private final RefundService refunds
    private final OrderTrackingService tracking
    private final OrderReturnService returnOrders
    private final AuditService audit
    private final TenantContext tenantContext
    private final AccessControl access

    OrderController(OrderQueryService query, OrderService orders, RefundService refunds, OrderTrackingService tracking,
                    OrderReturnService returnOrders, AuditService audit, TenantContext tenantContext,
                    AccessControl access) {
        this.query = query
        this.orders = orders
        this.refunds = refunds
        this.tracking = tracking
        this.returnOrders = returnOrders
        this.audit = audit
        this.tenantContext = tenantContext
        this.access = access
    }

    /**
     * 订单列表：普通用户固定查自己；ADMIN 可按 customerId 过滤或查看租户全部。
     * 支持组合筛选：status（状态名）、from/to（创建时间窗，左闭右开，ISO-8601 或毫秒时间戳）、
     * orderNo（订单号模糊匹配，大小写不敏感）。
     */
    @Get
    Page<OrderSummary> list(@QueryValue @Nullable String customerId,
                            @QueryValue @Nullable String status,
                            @QueryValue @Nullable String from,
                            @QueryValue @Nullable String to,
                            @QueryValue @Nullable String orderNo,
                            @QueryValue(defaultValue = '0') @Min(0L) Integer page,
                            @QueryValue(defaultValue = '20') @Min(1L) @Max(100L) Integer size) {
        String tenant = tenantContext.require()
        String scope = access.resolveCustomerScope(customerId)
        Order.Status statusFilter = parseStatus(status)
        Instant fromTime = parseTime(from, 'from')
        Instant toTime = parseTime(to, 'to')
        if (fromTime != null && toTime != null && fromTime.isAfter(toTime)) {
            throw new ApiException.BadRequest('from 不能晚于 to', 'INVALID_TIME_RANGE')
        }
        query.list(tenant, scope, statusFilter, fromTime, toTime, orderNo?.trim() ?: null, page ?: 0, size ?: 20)
    }

    private static Order.Status parseStatus(@Nullable String raw) {
        String s = raw?.trim()
        if (!s) return null
        try {
            return Order.Status.valueOf(s.toUpperCase(Locale.ROOT))
        } catch (IllegalArgumentException ignored) {
            throw new ApiException.BadRequest("不支持的订单状态: $s", 'INVALID_ORDER_STATUS')
        }
    }

    /** 接受 ISO-8601（如 2026-12-19T00:00:00Z）或毫秒时间戳；空返回 null。 */
    private static Instant parseTime(@Nullable String raw, String field) {
        String s = raw?.trim()
        if (!s) return null
        try {
            if (s ==~ /-?\d+/) {
                return Instant.ofEpochMilli(Long.parseLong(s))
            }
            return Instant.parse(s)
        } catch (Exception ignored) {
            throw new ApiException.BadRequest("$field 时间格式非法，需为 ISO-8601 或毫秒时间戳", 'INVALID_TIME_FORMAT')
        }
    }

    /** 订单详情（含订单项）。 */
    @Get('/{orderNo}')
    OrderDetail get(@PathVariable String orderNo) {
        String tenant = tenantContext.require()
        def detail = query.detail(tenant, orderNo)
        access.assertOwner(detail.customerId)
        detail
    }

    /** 取消订单：校验归属后复用 OrderService.cancel（关支付单、释放库存、写取消事件）。 */
    @Post('/{orderNo}/cancel')
    OrderDetail cancel(@PathVariable String orderNo,
                       @QueryValue(defaultValue = 'USER_CANCEL') String reason) {
        String tenant = tenantContext.require()
        String why = reason?.trim() ? reason.trim() : 'USER_CANCEL'
        if (why.length() > 64) {
            throw new ApiException.BadRequest('取消原因过长', 'CANCEL_REASON_TOO_LONG')
        }
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        orders.cancel(tenant, orderNo, why)
        def after = query.detail(tenant, orderNo)
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, 'ORDER_CANCELLED', 'ORDER', orderNo,
                "reason=${why}; status=${after.status}; customerId=${current.customerId}")
        after
    }

    /** 确认收货：仅订单归属用户或 ADMIN 可操作，FULFILLED → COMPLETED，写审计与 order.completed 事件。 */
    @Post('/{orderNo}/confirm-receipt')
    OrderDetail confirmReceipt(@PathVariable String orderNo) {
        String tenant = tenantContext.require()
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        orders.confirmReceipt(tenant, orderNo)
        def after = query.detail(tenant, orderNo)
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, 'ORDER_COMPLETED', 'ORDER', orderNo,
                "status=${after.status}; customerId=${current.customerId}; trackingNo=${after.trackingNo}")
        after
    }

    /**
     * 全额退款（仅 PAID 订单；幂等：已退款返回最近成功的退款单）。
     * 校验归属后由 RefundService 抢占订单、事务外调渠道、按结果落终态与库存回补。
     */
    @Post('/{orderNo}/refund')
    RefundView refund(@PathVariable String orderNo,
                      @QueryValue(defaultValue = 'USER_REFUND') String reason) {
        String tenant = tenantContext.require()
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        def result = refunds.refund(tenant, orderNo, reason)
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, 'REFUND_CREATED', 'REFUND', result.refundNo,
                "orderNo=${orderNo}; status=${result.status}; amountCents=${result.amountCents}; reason=${result.reason}")
        result
    }

    /** 某订单物流轨迹（校验归属，按发生时间升序返回）。 */
    @Get('/{orderNo}/tracking')
    OrderTrackingView tracking(@PathVariable String orderNo) {
        String tenant = tenantContext.require()
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        tracking.list(tenant, orderNo)
    }

    /** 某订单的退款记录（按 id 倒序）。 */
    @Get('/{orderNo}/refunds')
    List<RefundView> refundList(@PathVariable String orderNo) {
        String tenant = tenantContext.require()
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        refunds.listByOrder(tenant, orderNo)
    }

    /**
     * 售后退货申请（v4.7）：仅 FULFILLED/COMPLETED 订单可申请，归属用户或 ADMIN 可操作；
     * 申请后订单进入 RETURN_REQUESTED，等待 ADMIN 审批。
     */
    @Post('/{orderNo}/returns')
    ReturnView requestReturn(@PathVariable String orderNo,
                             @QueryValue(defaultValue = 'USER_RETURN') String reason) {
        String tenant = tenantContext.require()
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        def result = returnOrders.create(tenant, orderNo, reason)
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, 'RETURN_REQUESTED', 'RETURN', result.returnNo,
                "orderNo=${orderNo}; status=${result.status}; reason=${result.reason}; customerId=${current.customerId}")
        result
    }

    /** 某订单的退货记录（按 id 倒序）。 */
    @Get('/{orderNo}/returns')
    List<ReturnView> returnList(@PathVariable String orderNo) {
        String tenant = tenantContext.require()
        def current = query.detail(tenant, orderNo)
        access.assertOwner(current.customerId)
        returnOrders.listByOrder(tenant, orderNo)
    }
}
