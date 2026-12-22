package com.acme.shop.controller

import com.acme.shop.dto.ReturnView
import com.acme.shop.service.AuditService
import com.acme.shop.service.OrderReturnService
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
 * 管理端售后退货审批与收货退款接口（v4.7，仅 ADMIN）。
 * 普通用户、OPERATOR、AUDITOR 访问返回 403。
 */
@CompileStatic
@Validated
@Controller('/admin/returns')
class AdminReturnController {

    private final OrderReturnService returns
    private final AuditService audit
    private final TenantContext tenantContext
    private final AccessControl access

    AdminReturnController(OrderReturnService returns, AuditService audit, TenantContext tenantContext,
                          AccessControl access) {
        this.returns = returns
        this.audit = audit
        this.tenantContext = tenantContext
        this.access = access
    }

    /** 批准退货申请：REQUESTED → APPROVED。 */
    @Post('/{returnNo}/approve')
    ReturnView approve(@PathVariable String returnNo) {
        access.requireAdmin()
        String tenant = tenantContext.require()
        def after = returns.approve(tenant, returnNo)
        record(tenant, 'RETURN_APPROVED', after,
                "orderNo=${after.orderNo}; status=${after.status}; customerId=${after.customerId}")
        after
    }

    /** 拒绝退货申请：REQUESTED → REJECTED，订单恢复原 FULFILLED/COMPLETED 状态。 */
    @Post('/{returnNo}/reject')
    ReturnView reject(@PathVariable String returnNo,
                      @QueryValue(defaultValue = 'ADMIN_REJECT') String reason) {
        access.requireAdmin()
        String tenant = tenantContext.require()
        def after = returns.reject(tenant, returnNo, reason)
        record(tenant, 'RETURN_REJECTED', after,
                "orderNo=${after.orderNo}; status=${after.status}; reason=${after.rejectReason}")
        after
    }

    /**
     * 确认收到退货并触发退款：仅 APPROVED 可首次收货；returnTrackingNo 可选且 ≤64 字符。
     * 渠道退款失败时退货单回到 RECEIVED、订单回到 RETURN_RECEIVED，可调用 retry-refund 重试。
     */
    @Post('/{returnNo}/receive')
    ReturnView receive(@PathVariable String returnNo,
                       @QueryValue @Nullable String returnTrackingNo) {
        access.requireAdmin()
        String tenant = tenantContext.require()
        def after = returns.receive(tenant, returnNo, returnTrackingNo)
        record(tenant, 'RETURN_RECEIVED', after,
                "orderNo=${after.orderNo}; status=${after.status}; refundNo=${after.refundNo}; " +
                        "returnTrackingNo=${after.returnTrackingNo}; failureMessage=${after.failureMessage}")
        after
    }

    /** 对已收货但渠道退款失败的退货单重试退款：仅 RECEIVED；成功后订单/退货单进入 REFUNDED。 */
    @Post('/{returnNo}/retry-refund')
    ReturnView retryRefund(@PathVariable String returnNo) {
        access.requireAdmin()
        String tenant = tenantContext.require()
        def after = returns.retryRefund(tenant, returnNo)
        record(tenant, 'RETURN_REFUND_RETRIED', after,
                "orderNo=${after.orderNo}; status=${after.status}; refundNo=${after.refundNo}; " +
                        "failureMessage=${after.failureMessage}")
        after
    }

    private void record(String tenant, String action, ReturnView view, String detail) {
        def actor = access.requireUser()
        audit.record(tenant, actor.userId, actor.username, actor.role, action, 'RETURN', view.returnNo, detail)
    }
}
