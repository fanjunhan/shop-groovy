package com.acme.shop.setting

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 租户配额（v4.13 P1-9）。
 * 按窗口（如 daily_orders=1000）限制租户 API 调用量，超配额返回 429。
 */
@CompileStatic
@Serdeable
@MappedEntity('tenant_quota')
class TenantQuota {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('quota_key')
    String quotaKey

    @MappedProperty('quota_value')
    long quotaValue

    @MappedProperty('window_seconds')
    int windowSeconds = 86400

    @MappedProperty('updated_at')
    Instant updatedAt = Instant.now()
}
