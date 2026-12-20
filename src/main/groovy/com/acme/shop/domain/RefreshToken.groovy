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
 * 刷新令牌记录（只存 SHA-256 哈希，不落明文）。
 *
 * <p>轮换与复用检测：每次 refresh 把旧行标记 revoked 并写入 replacedByHash，同一 familyId 下发新行；
 * 若已 revoked 的 token 被再次使用，视为泄露，整条 family 全部吊销。
 */
@CompileStatic
@Serdeable
@MappedEntity('refresh_token')
class RefreshToken {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('user_id')
    Long userId

    @MappedProperty('token_hash')
    String tokenHash

    @MappedProperty('family_id')
    String familyId

    @MappedProperty('expires_at')
    Instant expiresAt

    @MappedProperty('revoked_at')
    @Nullable
    Instant revokedAt

    @MappedProperty('replaced_by_hash')
    @Nullable
    String replacedByHash

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    RefreshToken() {}
}
