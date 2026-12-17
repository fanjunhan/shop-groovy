package com.acme.shop.repo

import com.acme.shop.domain.TenantUser
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant
import java.util.Optional

/**
 * 租户用户仓储。
 */
@JdbcRepository(dialect = Dialect.ANSI)  // 运行时按 datasources.default.dialect 选择 H2 / PostgreSQL
interface TenantUserRepository extends CrudRepository<TenantUser, Long> {

    /** 租户内按用户名精确查找（登录入口）。 */
    Optional<TenantUser> findByTenantIdAndUsername(String tenantId, String username)

    /** 租户内按 ID 查找（JWT 校验后还原用户信息）。 */
    Optional<TenantUser> findByTenantIdAndId(String tenantId, Long id)

    /** 登录成功后刷新 last_login_at。 */
    @Query('UPDATE tenant_user SET last_login_at = :loginAt WHERE id = :id')
    int updateLogin(Long id, Instant loginAt)
}
