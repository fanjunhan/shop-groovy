package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 租户用户。tenant_id + username 联合唯一。
 * 登录后 JWT 承载这三个核心属性：tenantId / id / role，
 * 鉴权过滤器从 token 解出来后写入 TenantContext + UserContext。
 */
@CompileStatic
@Serdeable
@MappedEntity('tenant_user')
class TenantUser {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('username')
    String username

    /** BCrypt 哈希，永远不回传前端。 */
    @MappedProperty('password_hash')
    String passwordHash

    @MappedProperty('role')
    String role = 'CUSTOMER'   // CUSTOMER | ADMIN

    @Nullable
    @MappedProperty('display_name')
    String displayName

    @MappedProperty('active')
    boolean active = true

    /**
     * 令牌版本：写入 JWT 的 tv claim。登出/强制下线时 +1，
     * TenantFilter 校验时与库内值比对，旧 access token 立即失效。
     */
    @MappedProperty('token_version')
    int tokenVersion = 0

    @Nullable
    @MappedProperty('last_login_at')
    Instant lastLoginAt

    @Nullable
    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    @Nullable
    @MappedProperty('updated_at')
    Instant updatedAt = Instant.now()

    TenantUser() {}

    TenantUser(String tenantId, String username, String passwordHash, String role = 'CUSTOMER') {
        this.tenantId = tenantId
        this.username = username
        this.passwordHash = passwordHash
        this.role = role
    }
}
