package com.acme.shop.setting

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant

/**
 * 租户级配置（v4.8）。KV 形式，同一 tenantId + settingKey 唯一。
 */
@CompileStatic
@MappedEntity('tenant_setting')
class TenantSetting {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('setting_key')
    String settingKey

    @MappedProperty('setting_value')
    String settingValue

    @MappedProperty('description')
    @Nullable
    String description

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    @MappedProperty('updated_at')
    Instant updatedAt = Instant.now()

    TenantSetting() {}

    TenantSetting(String tenantId, String settingKey, String settingValue, String description = null) {
        this.tenantId = tenantId
        this.settingKey = settingKey
        this.settingValue = settingValue
        this.description = description
    }
}
