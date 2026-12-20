package com.acme.shop.service

import com.acme.shop.domain.AuditLog
import com.acme.shop.dto.AuditLogView
import com.acme.shop.dto.Page
import com.acme.shop.error.ApiException
import com.acme.shop.repo.AuditLogRepository
import com.acme.shop.web.QueryParams
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * 审计日志服务（v4.0）。
 *
 * <p>写入为 best-effort：审计落库失败只记录错误日志，不影响登录/取消/退款/重放等主流程。
 * 动作名与资源类型统一转大写存储；查询由 ADMIN 使用，并强制租户隔离。
 */
@CompileStatic
@Singleton
class AuditService {

    private static final log = LoggerFactory.getLogger(AuditService)
    private static final int MAX_PAGE_SIZE = 100
    private static final int MAX_DETAIL = 1000
    private static final Instant MIN_TIME = Instant.EPOCH
    private static final Instant MAX_TIME = Instant.parse('9999-12-31T23:59:59Z')

    private final AuditLogRepository auditRepo

    AuditService(AuditLogRepository auditRepo) {
        this.auditRepo = auditRepo
    }

    /** 记录一条审计日志（best-effort，不抛业务异常）。 */
    void record(String tenantId, @Nullable String actorUserId, @Nullable String actorUsername,
                @Nullable String actorRole, String action, String resourceType,
                @Nullable String resourceId, @Nullable String detail) {
        try {
            auditRepo.save(new AuditLog(
                    tenantId: tenantId,
                    actorUserId: clip(actorUserId, 64),
                    actorUsername: clip(actorUsername, 128),
                    actorRole: clip(actorRole, 32),
                    action: action.toUpperCase(Locale.ROOT),
                    resourceType: resourceType.toUpperCase(Locale.ROOT),
                    resourceId: clip(resourceId, 128),
                    detail: clip(detail, MAX_DETAIL),
                    createdAt: Instant.now().truncatedTo(ChronoUnit.MICROS)))
        } catch (Exception e) {
            log.error('audit write failed tenant={} action={} resourceType={} resourceId={}: {}',
                    tenantId, action, resourceType, resourceId, e.message, e)
        }
    }

    /** 审计日志分页查询：actorUserId/action/resourceType/resourceId 精确匹配，from/to 为创建时间左闭右开。 */
    Page<AuditLogView> list(String tenantId, @Nullable String actorUserId, @Nullable String action,
                            @Nullable String resourceType, @Nullable String resourceId,
                            @Nullable Instant from, @Nullable Instant to, int page, int size) {
        int p = Math.max(0, page)
        int s = Math.min(Math.max(1, size), MAX_PAGE_SIZE)
        int offset = p * s
        String actor = QueryParams.exact(actorUserId, 64, 'ACTOR_QUERY_TOO_LONG', '操作人过滤条件')
        String act = QueryParams.exact(action, 64, 'ACTION_QUERY_TOO_LONG', '动作过滤条件')?.toUpperCase(Locale.ROOT)
        String rt = QueryParams.exact(resourceType, 32, 'RESOURCE_TYPE_QUERY_TOO_LONG', '资源类型过滤条件')?.toUpperCase(Locale.ROOT)
        String rid = QueryParams.exact(resourceId, 128, 'RESOURCE_ID_QUERY_TOO_LONG', '资源 ID 过滤条件')
        Instant fromTime = from != null ? from : MIN_TIME
        Instant toTime = to != null ? to : MAX_TIME
        long total = auditRepo.countSearch(tenantId, actor, act, rt, rid, fromTime, toTime)
        List<AuditLog> rows = total == 0 ? [] : auditRepo.searchPage(tenantId, actor, act, rt, rid,
                fromTime, toTime, s, offset)
        Page.of(rows.collect { AuditLogView.of(it) }, p, s, total)
    }

    AuditLogView detail(String tenantId, Long id) {
        AuditLog row = auditRepo.findByIdAndTenantId(id, tenantId).orElse(null)
        if (row == null) {
            throw new ApiException.NotFound("审计日志 $id 不存在", 'AUDIT_LOG_NOT_FOUND')
        }
        AuditLogView.of(row)
    }

    private static String clip(@Nullable String s, int max) {
        if (s == null) return null
        s.length() <= max ? s : s.substring(0, max)
    }
}
