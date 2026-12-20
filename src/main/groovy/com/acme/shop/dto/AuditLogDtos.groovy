package com.acme.shop.dto

import com.acme.shop.domain.AuditLog
import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

/** 审计日志视图（ADMIN 查询返回）。 */
@CompileStatic
@Serdeable
class AuditLogView {
    Long id
    String tenantId
    String actorUserId
    String actorUsername
    String actorRole
    String action
    String resourceType
    String resourceId
    String detail
    long createdAtEpochMilli

    static AuditLogView of(AuditLog a) {
        def v = new AuditLogView()
        v.id = a.id
        v.tenantId = a.tenantId
        v.actorUserId = a.actorUserId
        v.actorUsername = a.actorUsername
        v.actorRole = a.actorRole
        v.action = a.action
        v.resourceType = a.resourceType
        v.resourceId = a.resourceId
        v.detail = a.detail
        v.createdAtEpochMilli = a.createdAt != null ? a.createdAt.toEpochMilli() : 0L
        v
    }
}
