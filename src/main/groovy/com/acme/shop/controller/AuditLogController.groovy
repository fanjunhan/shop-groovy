package com.acme.shop.controller

import com.acme.shop.dto.AuditLogView
import com.acme.shop.dto.Page
import com.acme.shop.error.ApiException
import com.acme.shop.service.AuditService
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
 * 审计日志查询（仅 ADMIN，路径 /admin/** 同时由 TenantFilter 强制 ADMIN 角色）。
 * 普通用户访问返回 403；查询强制租户隔离，跨租户按 id 查询返回 404。
 */
@CompileStatic
@Validated
@Controller('/admin/audit-logs')
class AuditLogController {

    private final AuditService audit
    private final TenantContext tenantContext
    private final AccessControl access

    AuditLogController(AuditService audit, TenantContext tenantContext, AccessControl access) {
        this.audit = audit
        this.tenantContext = tenantContext
        this.access = access
    }

    /**
     * 审计日志列表：支持 actorUserId / action / resourceType / resourceId 精确筛选、
     * from/to 创建时间窗（左闭右开）与分页；action/resourceType 不区分大小写。
     */
    @Get
    Page<AuditLogView> list(@QueryValue @Nullable String actorUserId,
                            @QueryValue @Nullable String action,
                            @QueryValue @Nullable String resourceType,
                            @QueryValue @Nullable String resourceId,
                            @QueryValue @Nullable String from,
                            @QueryValue @Nullable String to,
                            @QueryValue(defaultValue = '0') @Min(0L) Integer page,
                            @QueryValue(defaultValue = '20') @Min(1L) @Max(100L) Integer size) {
        access.requireAuditRead()
        String tenant = tenantContext.require()
        def fromTime = QueryParams.parseTime(from, 'from')
        def toTime = QueryParams.parseTime(to, 'to')
        if (fromTime != null && toTime != null && fromTime.isAfter(toTime)) {
            throw new ApiException.BadRequest('from 不能晚于 to', 'INVALID_TIME_RANGE')
        }
        audit.list(tenant, actorUserId, action, resourceType, resourceId, fromTime, toTime, page ?: 0, size ?: 20)
    }

    /** 审计日志详情（仅本租户；跨租户返回 404 不暴露存在性）。 */
    @Get('/{id}')
    AuditLogView get(@PathVariable Long id) {
        access.requireAuditRead()
        String tenant = tenantContext.require()
        audit.detail(tenant, id)
    }
}
