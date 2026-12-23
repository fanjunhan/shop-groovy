package com.acme.shop.tenancy

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton

/**
 * 身份与授权收口：所有“以 customerId 寻址”的资源访问都必须经过本类。
 *
 * <p>规则：
 * <ul>
 *   <li>普通用户（非 ADMIN）只能访问 customerId == 当前 JWT user_id 的资源；</li>
 *   <li>ADMIN 可代操作/查看任意 customerId，用于客服或运维排障；</li>
 *   <li>本地开发模式 X-Tenant-Id 虽然注入为 ADMIN，但生产环境 dev-allow-header=false，不会生效。</li>
 * </ul>
 */
@CompileStatic
@Singleton
class AccessControl {

    private final UserContext userContext

    AccessControl(UserContext userContext) {
        this.userContext = userContext
    }

    UserContext.UserInfo requireUser() {
        def user = userContext.get()
        if (user == null) {
            throw new ApiException.Unauthorized('需要登录用户上下文', 'USER_REQUIRED')
        }
        user
    }

    boolean isAdmin() {
        requireUser().role == 'ADMIN'
    }

    void requireAdmin() {
        if (!isAdmin()) {
            throw new ApiException.Forbidden('该操作需要 ADMIN 角色', 'ADMIN_REQUIRED')
        }
    }

    /** 任意给定角色之一即可，否则 403。 */
    void requireAnyRole(String errorCode, String message, String... roles) {
        def user = requireUser()
        for (String role : roles) {
            if (role == user.role) return
        }
        throw new ApiException.Forbidden(message, errorCode)
    }

    /** 发件箱只读（DLQ 列表/详情/统计）：ADMIN / OPERATOR / AUDITOR。 */
    void requireOutboxRead() {
        requireAnyRole('OUTBOX_ACCESS_REQUIRED', '该操作需要 ADMIN / OPERATOR / AUDITOR 角色',
                'ADMIN', 'OPERATOR', 'AUDITOR')
    }

    /** 发件箱人工重放：ADMIN / OPERATOR（AUDITOR 只读）。 */
    void requireOutboxWrite() {
        requireAnyRole('OUTBOX_WRITE_FORBIDDEN', '发件箱重放需要 ADMIN 或 OPERATOR 角色',
                'ADMIN', 'OPERATOR')
    }

    /** 审计日志查询：ADMIN / AUDITOR（OPERATOR 不可查看审计）。 */
    void requireAuditRead() {
        requireAnyRole('AUDIT_ACCESS_FORBIDDEN', '审计日志查询需要 ADMIN 或 AUDITOR 角色',
                'ADMIN', 'AUDITOR')
    }

    /** 财务操作（退款审批/对账）：ADMIN / FINANCE。 */
    void requireFinance() {
        requireAnyRole('FINANCE_FORBIDDEN', '该操作需要 ADMIN 或 FINANCE 角色',
                'ADMIN', 'FINANCE')
    }

    /** 运营操作（发货/退货审批/库存调整）：ADMIN / OPERATOR。 */
    void requireOperator() {
        requireAnyRole('OPERATOR_FORBIDDEN', '该操作需要 ADMIN 或 OPERATOR 角色',
                'ADMIN', 'OPERATOR')
    }

    /**
     * 解析本次请求实际使用的 customerId。
     * 普通用户传入的 customerId 必须等于自己的 user_id，否则 403；ADMIN 可指定任意 customerId。
     */
    String resolveCustomerId(String requested) {
        def user = requireUser()
        if (user.role == 'ADMIN') {
            if (!requested) {
                throw new ApiException.BadRequest('customerId 必填', 'CUSTOMER_REQUIRED')
            }
            return requested
        }
        if (!requested || requested != user.userId) {
            throw new ApiException.Forbidden('仅允许访问当前登录客户的数据', 'CUSTOMER_SCOPE_FORBIDDEN')
        }
        user.userId
    }

    /**
     * 解析列表查询的客户过滤条件。
     * <ul>
     *   <li>普通用户：忽略/校验请求参数，强制只查自己的 user_id；传入他人 customerId 返回 403；</li>
     *   <li>ADMIN：传入 customerId 查指定客户，未传（null/空）返回 null 表示查本租户全部。</li>
     * </ul>
     */
    @Nullable
    String resolveCustomerScope(@Nullable String requested) {
        def user = requireUser()
        if (user.role == 'ADMIN') {
            return requested?.trim() ? requested.trim() : null
        }
        if (requested && requested != user.userId) {
            throw new ApiException.Forbidden('仅允许查询当前登录客户的数据', 'CUSTOMER_SCOPE_FORBIDDEN')
        }
        user.userId
    }

    /** 校验已有资源归属（如支付单上的 customerId）。 */
    void assertOwner(String customerId) {
        def user = requireUser()
        if (user.role == 'ADMIN') return
        if (!customerId || customerId != user.userId) {
            throw new ApiException.Forbidden('无权访问其他客户的资源', 'RESOURCE_OWNER_FORBIDDEN')
        }
    }
}
