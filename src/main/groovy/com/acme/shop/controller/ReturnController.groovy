package com.acme.shop.controller

import com.acme.shop.domain.OrderReturn
import com.acme.shop.dto.Page
import com.acme.shop.dto.ReturnView
import com.acme.shop.service.OrderReturnService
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
 * 售后退货单查询（v4.7）：普通用户只能查询自己的退货单，ADMIN 可按客户过滤或查看租户全部。
 * 申请入口在 POST /api/orders/{orderNo}/returns，审批/收货入口在 /admin/returns。
 */
@CompileStatic
@Validated
@Controller('/api/returns')
class ReturnController {

    private final OrderReturnService returns
    private final TenantContext tenantContext
    private final AccessControl access

    ReturnController(OrderReturnService returns, TenantContext tenantContext, AccessControl access) {
        this.returns = returns
        this.tenantContext = tenantContext
        this.access = access
    }

    /** 退货单列表：支持 status、orderNo 模糊搜索；普通用户固定查自己，ADMIN 可查全租户。 */
    @Get
    Page<ReturnView> list(@QueryValue @Nullable String customerId,
                          @QueryValue @Nullable String status,
                          @QueryValue @Nullable String orderNo,
                          @QueryValue(defaultValue = '0') @Min(0L) Integer page,
                          @QueryValue(defaultValue = '20') @Min(1L) @Max(100L) Integer size) {
        String tenant = tenantContext.require()
        String scope = access.resolveCustomerScope(customerId)
        OrderReturn.Status statusFilter = QueryParams.parseEnum(status, OrderReturn.Status,
                'INVALID_RETURN_STATUS', '退货状态')
        returns.list(tenant, scope, statusFilter, orderNo, page ?: 0, size ?: 20)
    }

    /** 退货单详情：普通用户只能查看自己的退货单，ADMIN 可查看本租户任意退货单。 */
    @Get('/{returnNo}')
    ReturnView get(@PathVariable String returnNo) {
        String tenant = tenantContext.require()
        def detail = returns.get(tenant, returnNo)
        access.assertOwner(detail.customerId)
        detail
    }
}
