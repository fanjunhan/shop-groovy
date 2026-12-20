package com.acme.shop.repo

import com.acme.shop.domain.AuditLog
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant
import java.util.Optional

/**
 * 审计日志仓储：所有查询强制带 tenantId，支持按操作人/动作/资源类型/资源 ID/时间窗过滤。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface AuditLogRepository extends CrudRepository<AuditLog, Long> {

    Optional<AuditLog> findByIdAndTenantId(Long id, String tenantId)

    @Query('''SELECT * FROM audit_log
              WHERE tenant_id = :tenantId
                AND (:actorUserId IS NULL OR actor_user_id = :actorUserId)
                AND (:action IS NULL OR action = :action)
                AND (:resourceType IS NULL OR resource_type = :resourceType)
                AND (:resourceId IS NULL OR resource_id = :resourceId)
                AND created_at >= :fromTime AND created_at < :toTime
              ORDER BY id DESC
              LIMIT :limit OFFSET :offset''')
    List<AuditLog> searchPage(String tenantId, @Nullable String actorUserId, @Nullable String action,
                              @Nullable String resourceType, @Nullable String resourceId,
                              Instant fromTime, Instant toTime, int limit, int offset)

    @Query('''SELECT COUNT(*) FROM audit_log
              WHERE tenant_id = :tenantId
                AND (:actorUserId IS NULL OR actor_user_id = :actorUserId)
                AND (:action IS NULL OR action = :action)
                AND (:resourceType IS NULL OR resource_type = :resourceType)
                AND (:resourceId IS NULL OR resource_id = :resourceId)
                AND created_at >= :fromTime AND created_at < :toTime''')
    long countSearch(String tenantId, @Nullable String actorUserId, @Nullable String action,
                     @Nullable String resourceType, @Nullable String resourceId,
                     Instant fromTime, Instant toTime)
}
