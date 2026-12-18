package com.acme.shop.controller

import com.acme.shop.dto.OrderDetail
import com.acme.shop.dto.OrderSummary
import com.acme.shop.dto.Page
import com.acme.shop.error.ApiException
import com.acme.shop.service.OrderQueryService
import com.acme.shop.service.OrderService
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
    private final TenantContext tenantContext
    private final AccessControl access

    OrderController(OrderQueryService query, OrderService orders,
                    TenantContext tenantContext, AccessControl access) {
        this.query = query
        this.orders = orders
        this.tenantContext = tenantContext
        this.access = access
    }

    /** 订单列表：普通用户固定查自己；ADMIN 可按 customerId 过滤或查看租户全部。 */
    @Get
    Page<OrderSummary> list(@QueryValue @Nullable String customerId,
                            @QueryValue(defaultValue = '0') @Min(0L) Integer page,
                            @QueryValue(defaultValue = '20') @Min(1L) @Max(100L) Integer size) {
        String tenant = tenantContext.require()
        String scope = access.resolveCustomerScope(customerId)
        query.list(tenant, scope, page ?: 0, size ?: 20)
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
        query.detail(tenant, orderNo)
    }
}
