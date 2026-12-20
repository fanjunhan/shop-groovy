package com.acme.shop.repo

import com.acme.shop.domain.RefreshToken
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant
import java.util.Optional

/**
 * 刷新令牌仓储。轮换用条件 UPDATE（revoked_at IS NULL）保证并发下同一 token 仅一次成功。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface RefreshTokenRepository extends CrudRepository<RefreshToken, Long> {

    Optional<RefreshToken> findByTokenHash(String tokenHash)

    /** 仅当仍未吊销时置为 revoked，成功返回 1。 */
    @Query('''UPDATE refresh_token
              SET revoked_at = :now, replaced_by_hash = :replacedByHash
              WHERE id = :id AND revoked_at IS NULL''')
    int revokeIfActive(Long id, Instant now, @Nullable String replacedByHash)

    /** 吊销某用户全部活跃 refresh token（登出/禁用）。 */
    @Query('''UPDATE refresh_token SET revoked_at = :now
              WHERE tenant_id = :tenantId AND user_id = :userId AND revoked_at IS NULL''')
    int revokeAllByUser(String tenantId, Long userId, Instant now)

    /** 吊销整条令牌 family（检测到旧 token 复用）。 */
    @Query('''UPDATE refresh_token SET revoked_at = :now
              WHERE family_id = :familyId AND revoked_at IS NULL''')
    int revokeFamily(String familyId, Instant now)
}
