package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant

/**
 * 审计日志（v4.0）：记录认证生命周期、订单取消、退款发起、发件箱人工重放等敏感操作。
 * 写入为 best-effort（失败不阻断主业务），查询仅 ADMIN 且强制租户隔离。
 */
@CompileStatic
@MappedEntity('audit_log')
class AuditLog {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('actor_user_id')
    @Nullable
    String actorUserId

    @MappedProperty('actor_username')
    @Nullable
    String actorUsername

    @MappedProperty('actor_role')
    @Nullable
    String actorRole

    String action

    @MappedProperty('resource_type')
    String resourceType

    @MappedProperty('resource_id')
    @Nullable
    String resourceId

    @MappedProperty(value = 'detail', definition = 'VARCHAR(1000)')
    @Nullable
    String detail

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    AuditLog() {}
}
