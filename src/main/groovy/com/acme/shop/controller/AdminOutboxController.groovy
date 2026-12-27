package com.acme.shop.controller

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.dto.OkResponse
import com.acme.shop.error.ApiException
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.service.AuditService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import com.acme.shop.tenancy.UserContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.*
import io.micronaut.serde.annotation.Serdeable
import io.micronaut.validation.Validated
import jakarta.validation.constraints.Min
import org.slf4j.LoggerFactory

/**
 * 发件箱管理端点（DLQ 人工重放）。
 *
 * <p>为什么必须要：OutboxRelay 把连续失败 maxAttempts 次的事件置为 DEAD 后<b>不再自动重试</b>
 * （否则毒消息会永久占住槽位并刷屏）。这些事件意味着「订单已提交但下游没收到」，
 * 必须有可审计的人工介入通道，而不是去数据库里手改状态。
 *
 * <p>三条硬约束：
 * <ul>
 *   <li><b>租户隔离</b>：所有查询/重放都强制带 tenantId，跨租户访问一律 404；</li>
 *   <li><b>可审计</b>：每次重放打 WARN 日志（含操作者、事件 ID、原失败原因），接 CloudTrail/审计索引；</li>
 *   <li><b>只重置状态</b>：本端点不改事件内容、不直接调 EventBridge，重放后仍由 relay 走正常投递链路，
 *       因此「消费端幂等」这道防线依然有效。</li>
 * </ul>
 *
 * <p>鉴权由 TenantFilter 统一处理：/admin/** 必须携带有效 JWT 且 role=ADMIN。
 * 审计日志使用 JWT 中的用户名，不信任可伪造的 X-Admin-User。
 */
@CompileStatic
@Validated
@Controller('/admin/outbox')
class AdminOutboxController {

    private static final log = LoggerFactory.getLogger(AdminOutboxController)

    private final OutboxRepository outbox
    private final AuditService audit
    private final AccessControl access
    private final TenantContext tenantContext
    private final UserContext userContext

    AdminOutboxController(OutboxRepository outbox, AuditService audit, AccessControl access,
                          TenantContext tenantContext, UserContext userContext) {
        this.outbox = outbox
        this.audit = audit
        this.access = access
        this.tenantContext = tenantContext
        this.userContext = userContext
    }

    private String operator() {
        def user = userContext.get()
        user ? "${user.username}(${user.userId})" : 'anonymous'
    }

    /** DLQ 分页列表：只返回本租户的 DEAD 事件。 */
    @Get('/dead')
    List<DeadEventView> dead(@QueryValue(defaultValue = '100') @Min(1L) Integer limit,
                             @QueryValue(defaultValue = '0') @Min(0L) Integer offset) {
        access.requireOutboxRead()
        String tenant = tenantContext.require()
        outbox.findByTenantIdAndStatusPage(tenant, OutboxEvent.Status.DEAD, Math.min(limit, 500), Math.max(0, offset ?: 0))
                .collect { DeadEventView.of(it) }
    }

    /** 单条详情，跨租户访问返回 404（不暴露存在性）。 */
    @Get('/{id}')
    OutboxEventView get(Long id) {
        access.requireOutboxRead()
        String tenant = tenantContext.require()
        def e = outbox.findByIdAndTenantId(id, tenant).orElseThrow {
            new ApiException.NotFound("outbox 事件 $id 不存在", 'OUTBOX_NOT_FOUND')
        }
        OutboxEventView.of(e)
    }

    /**
     * 重放单条：DEAD / SENT → PENDING，下次 relay 轮询即重新投递。
     * @param forceSettled 为 true 时连 SENT 事件也允许重投（下游补数场景），默认只允许 DEAD。
     */
    @Post('/{id}/replay')
    HttpResponse<OkResponse> replay(Long id,
                                    @QueryValue(defaultValue = 'false') Boolean forceSettled) {
        access.requireOutboxWrite()
        String tenant = tenantContext.require()
        def e = outbox.findByIdAndTenantId(id, tenant).orElseThrow {
            new ApiException.NotFound("outbox 事件 $id 不存在", 'OUTBOX_NOT_FOUND')
        }
        if (e.status == OutboxEvent.Status.PENDING || e.status == OutboxEvent.Status.CLAIMED) {
            throw new ApiException.Conflict("事件 $id 状态为 ${e.status}，无需重放", 'OUTBOX_NOT_REPLAYABLE')
        }
        if (e.status == OutboxEvent.Status.SENT && !Boolean.TRUE.equals(forceSettled)) {
            throw new ApiException.Conflict("事件 $id 已投递成功，如需强制重投放 ?forceSettled=true", 'OUTBOX_ALREADY_SENT')
        }
        int n = outbox.requeue(id)
        if (n != 1) {
            throw new ApiException.Conflict("事件 $id 重放失败（并发修改），请重试", 'OUTBOX_REQUEUE_FAILED')
        }
        log.warn('[AUDIT] outbox replay tenant={} id={} type={} aggregate={} by={} prevStatus={} error={}',
                tenant, id, e.eventType, e.aggregateId, operator(), e.status, e.lastError)
        def actor = userContext.get()
        audit.record(tenant, actor?.userId, actor?.username, actor?.role, 'OUTBOX_REPLAY', 'OUTBOX',
                String.valueOf(id),
                "eventType=${e.eventType}; aggregate=${e.aggregateType}:${e.aggregateId}; prevStatus=${e.status}; forceSettled=${forceSettled}; error=${e.lastError}")
        HttpResponse.accepted().body(OkResponse.of("事件 $id 已重新入队"))
    }

    /**
     * 批量重放本租户全部 DEAD 事件。返回实际入队条数。
     * 大批量时建议先修根因（如 EventBridge 配额、下游权限），否则会再次全部 DEAD。
     */
    @Post('/replay-all')
    OkResponse replayAll(@QueryValue(defaultValue = '500') @Min(1L) Integer limit) {
        access.requireOutboxWrite()
        String tenant = tenantContext.require()
        def dead = outbox.findByTenantIdAndStatusOrderByIdDesc(tenant, OutboxEvent.Status.DEAD, Math.min(limit, 500))
        // 单条 SQL 批量重置，避免最多 500 次单行 UPDATE
        int ok = dead.isEmpty() ? 0 : outbox.requeueAll(tenant, dead.collect { it.id })
        log.warn('[AUDIT] outbox replay-all tenant={} count={}/{} by={}', tenant, ok, dead.size(), operator())
        def actor = userContext.get()
        audit.record(tenant, actor?.userId, actor?.username, actor?.role, 'OUTBOX_REPLAY_ALL', 'OUTBOX',
                null, "requeued=${ok}/${dead.size()}")
        OkResponse.of("已重新入队 $ok 条 DEAD 事件")
    }

    /** 概览：各状态计数，便于看板与告警阈值设定。 */
    @Get('/stats')
    List<Map<String, Object>> stats() {
        access.requireOutboxRead()
        String tenant = tenantContext.require()
        outbox.countByStatusForTenant(tenant).collect {
            [(it[0] instanceof OutboxEvent.Status ? ((OutboxEvent.Status) it[0]).name() : String.valueOf(it[0])): (it[1] as Number).longValue()]
        }
    }

    /** DEAD 事件视图：不回显完整 payload，避免把含 PII 的事件体在列表接口里批量吐出。 */
    @CompileStatic
    @Serdeable
    static class DeadEventView {
        Long id
        String eventType
        String aggregateType
        String aggregateId
        int attempts
        String lastError
        String createdAt

        static DeadEventView of(OutboxEvent e) {
            def v = new DeadEventView()
            v.id = e.id
            v.eventType = e.eventType
            v.aggregateType = e.aggregateType
            v.aggregateId = e.aggregateId
            v.attempts = e.attempts
            v.lastError = e.lastError
            v.createdAt = String.valueOf(e.createdAt)
            v
        }
    }

    @CompileStatic
    @Serdeable
    static class OutboxEventView {
        Long id
        String tenantId
        String eventType
        String aggregateType
        String aggregateId
        String status
        int attempts
        String nextAttemptAt
        String lastError
        String payload

        static OutboxEventView of(OutboxEvent e) {
            def v = new OutboxEventView()
            v.id = e.id
            v.tenantId = e.tenantId
            v.eventType = e.eventType
            v.aggregateType = e.aggregateType
            v.aggregateId = e.aggregateId
            v.status = e.status.name()
            v.attempts = e.attempts
            v.nextAttemptAt = String.valueOf(e.nextAttemptAt)
            v.lastError = e.lastError
            v.payload = e.payload
            v
        }
    }
}
