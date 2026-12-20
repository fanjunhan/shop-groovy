package com.acme.shop.controller

import com.acme.shop.dto.Page
import com.acme.shop.dto.RefundView
import com.acme.shop.error.ApiException
import com.acme.shop.payment.Refund
import com.acme.shop.payment.RefundQueryService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import com.acme.shop.web.QueryParams
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.QueryValue
import io.micronaut.validation.Validated
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min

/**
 * 退款单查询接口（v3.9）：普通用户只能查询自己的退款单，ADMIN 可按客户过滤或查看租户全部。
 * 退款发起与按订单查询退款记录仍在 OrderController（/api/orders/{orderNo}/refund[s]）。
 */
@CompileStatic
@Validated
@Controller('/api/refunds')
class RefundController {

    private final RefundQueryService query
    private final TenantContext tenantContext
    private final AccessControl access

    RefundController(RefundQueryService query, TenantContext tenantContext, AccessControl access) {
        this.query = query
        this.tenantContext = tenantContext
        this.access = access
    }

    /**
     * 退款单列表：支持 status、from/to（创建时间窗，左闭右开）、orderNo/payNo 模糊搜索组合筛选；
     * 普通用户固定查自己，ADMIN 可按 customerId 过滤或查看租户全部。
     */
    @Get
    Page<RefundView> list(@QueryValue @Nullable String customerId,
                          @QueryValue @Nullable String status,
                          @QueryValue @Nullable String from,
                          @QueryValue @Nullable String to,
                          @QueryValue @Nullable String orderNo,
                          @QueryValue @Nullable String payNo,
                          @QueryValue(defaultValue = '0') @Min(0L) Integer page,
                          @QueryValue(defaultValue = '20') @Min(1L) @Max(100L) Integer size) {
        String tenant = tenantContext.require()
        String scope = access.resolveCustomerScope(customerId)
        Refund.Status statusFilter = QueryParams.parseEnum(status, Refund.Status, 'INVALID_REFUND_STATUS', '退款状态')
        def fromTime = QueryParams.parseTime(from, 'from')
        def toTime = QueryParams.parseTime(to, 'to')
        if (fromTime != null && toTime != null && fromTime.isAfter(toTime)) {
            throw new ApiException.BadRequest('from 不能晚于 to', 'INVALID_TIME_RANGE')
        }
        query.list(tenant, scope, statusFilter, fromTime, toTime, orderNo, payNo, page ?: 0, size ?: 20)
    }

    /** 退款单详情：普通用户只能查看自己的退款单，ADMIN 可查看本租户任意退款单。 */
    @Get('/{refundNo}')
    RefundView get(@PathVariable String refundNo) {
        String tenant = tenantContext.require()
        def detail = query.detail(tenant, refundNo)
        access.assertOwner(detail.customerId)
        detail
    }
}
