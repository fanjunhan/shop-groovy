package com.acme.shop.setting

import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface TenantQuotaRepository extends CrudRepository<TenantQuota, Long> {

    @Query('SELECT * FROM tenant_quota WHERE tenant_id = :tenantId AND quota_key = :quotaKey')
    Optional<TenantQuota> findByKey(String tenantId, String quotaKey)

    @Query('SELECT * FROM tenant_quota WHERE tenant_id = :tenantId')
    List<TenantQuota> findAllByTenant(String tenantId)
}
