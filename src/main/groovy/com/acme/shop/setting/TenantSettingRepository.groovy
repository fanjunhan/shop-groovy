package com.acme.shop.setting

import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

/**
 * 租户级配置仓储。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface TenantSettingRepository extends CrudRepository<TenantSetting, Long> {

    Optional<TenantSetting> findByTenantIdAndSettingKey(String tenantId, String settingKey)

    List<TenantSetting> findByTenantIdOrderById(String tenantId)
}
