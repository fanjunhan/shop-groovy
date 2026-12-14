package com.acme.shop.service.outbox

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.event.DomainEvent
import com.acme.shop.event.EventTypeRegistry
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.OutboxRepository
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.eventbridge.EventBridgeClient
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequest
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 发件箱中继（修复项 2 的另一半）：把 outbox 表里的事件投递到 EventBridge。
 *
 * <p>三个关键设计：
 * <ol>
 *   <li><b>认领与投递分处两个事务边界</b>：认领是一条极短的本地事务（SELECT ... FOR UPDATE
 *       SKIP LOCKED + UPDATE），投递在事务<b>外</b>。否则 EventBridge 抖动会拖长事务、
 *       占住连接池并把下单一起拖死。</li>
 *   <li><b>多实例安全</b>：SKIP LOCKED 让 N 个实例各拿各的，不会重复投递也不会互相阻塞。</li>
 *   <li><b>崩溃可恢复</b>：认领后实例挂掉，记录会停在 CLAIMED；reclaimZombies 把超时未完成的
 *       归还 PENDING，由别的实例重投 —— 配合消费端幂等表，最终是一致的。</li>
 * </ol>
 *
 * <p>退避：第 n 次失败后延迟 min(2^n, 3600) 秒，超过 maxAttempts 置 DEAD 并打 ERROR 日志，
 * 由 /admin/outbox 端点人工重放。<b>DEAD 绝不自动重试</b>，否则有毒消息会永久占用槽位。
 *
 * <p>本类在无 EventBridgeClient 时（本地/测试）不会注册，可用
 * {@link LocalOutboxRelay} 做同步投递验证。
 */
@CompileStatic
@Singleton
@Requires(beans = EventBridgeClient)
@Requires(property = 'shop.outbox.relay.enabled', value = 'true', defaultValue = 'true')
class OutboxRelay {

    private static final log = LoggerFactory.getLogger(OutboxRelay)

    private final OutboxRepository outbox
    private final EventBridgeClient eventBridge
    private final EventTypeRegistry registry
    private final ObservabilitySupport metrics
    private final String ownerId
    private final String busName
    private final String source
    private final int batchSize
    private final int maxAttempts
    private final int claimTimeoutSeconds

    OutboxRelay(OutboxRepository outbox,
                EventBridgeClient eventBridge,
                EventTypeRegistry registry,
                ObservabilitySupport metrics,
                @Nullable @io.micronaut.context.annotation.Property(name = 'shop.events.bus', defaultValue = 'shop-events') String busName,
                @Nullable @io.micronaut.context.annotation.Property(name = 'shop.events.source', defaultValue = 'com.acme.shop') String source,
                @Nullable @io.micronaut.context.annotation.Property(name = 'shop.outbox.batch-size', defaultValue = '50') Integer batch,
                @Nullable @io.micronaut.context.annotation.Property(name = 'shop.outbox.max-attempts', defaultValue = '8') Integer attempts,
                @Nullable @io.micronaut.context.annotation.Property(name = 'shop.outbox.claim-timeout', defaultValue = '120s') String claimTimeout) {
        this.outbox = outbox
        this.eventBridge = eventBridge
        this.registry = registry
        this.metrics = metrics
        this.busName = busName
        this.source = source
        this.batchSize = Math.max(1, batch)
        this.maxAttempts = Math.max(1, attempts)
        this.claimTimeoutSeconds = Math.max(10, parseSeconds(claimTimeout))
        this.ownerId = "${System.getenv('HOSTNAME') ?: 'local'}#${Long.toHexString(System.identityHashCode(this))}"
    }

    /** 主循环。fixedDelay 而非 fixedRate：慢一轮不会堆叠触发。 */
    @Timed('outbox.relay.tick')
    @Scheduled(fixedDelay = '${shop.outbox.poll-interval:1s}', initialDelay = '5s')
    int tick() {
        reclaimZombies()
        def batch = claimBatch()
        batch.each { OutboxEvent row -> deliver(row) }
        batch.size()
    }

    /** 僵尸回收：认领超过超时时间仍未结束，判定原实例已崩溃，归还 PENDING 让其重投。 */
    int reclaimZombies() {
        def deadline = Instant.now().minus(claimTimeoutSeconds, ChronoUnit.SECONDS)
        int n = outbox.reclaimZombies(deadline)
        if (n > 0) log.warn('reclaimed {} zombie outbox events (claimed_at < {})', n, deadline)
        n
    }

    /** 事务内认领一批。SELECT ... FOR UPDATE SKIP LOCKED 的行锁必须在事务内才有效，
     * 否则 JDBC auto-commit 在每条语句后立即释放锁，多实例会同时 claim 同一批 PENDING 行。 */
    @Transactional(rollbackOn = Throwable)
    List<OutboxEvent> claimBatch() {
        def ids = outbox.lockDueIds(Instant.now(), batchSize)
        if (ids.isEmpty()) return []
        int claimed = outbox.claim(ids, ownerId, Instant.now())
        if (claimed == 0) return []
        ids = ids.subList(0, Math.min(claimed, ids.size()))
        outbox.findAllById(ids)
    }

    /** 事务外投递。任何异常都不外抛 —— 一批里一条失败不应影响同批其余事件。 */
    void deliver(OutboxEvent row) {
        DomainEvent evt = registry.fromJson(row.eventType, row.payload)
        if (evt == null) {
            // 无法反序列化：重试也没用，直接 DEAD，避免毒消息占槽
            deadLetter(row, 'UNPARSEABLE_PAYLOAD')
            return
        }
        try {
            def resp = eventBridge.putEvents(PutEventsRequest.builder()
                    .entries(PutEventsRequestEntry.builder()
                            .eventBusName(busName)
                            .source(source)
                            .detailType(row.eventType)
                            .detail(row.payload)
                            .build())
                    .build())
            if (resp.failedEntryCount() > 0) {
                def entry = resp.entries().find { it.errorCode() }
                throw new IllegalStateException("EventBridge rejected: ${entry?.errorCode()} ${entry?.errorMessage()}")
            }
            outbox.markSent(row.id)
            metrics.outboxDelivered('SENT')
            log.debug('outbox {} sent id={} aggregate={}', row.eventType, row.id, row.aggregateId)
        } catch (Exception e) {
            retryOrDie(row, e)
        }
    }

    private void retryOrDie(OutboxEvent row, Exception e) {
        int next = row.attempts + 1          // attempts 已在认领时 +1
        if (next > maxAttempts) {
            deadLetter(row, truncate(e.message))
            return
        }
        long delaySec = Math.min(3600L, 1L << next)
        def status = OutboxEvent.Status.PENDING.name()
        def when = Instant.now().plus(delaySec, ChronoUnit.SECONDS)
        int n = outbox.markFailed(row.id, ownerId, status, when, truncate(e.message))
        metrics.outboxDelivered('RETRY')
        if (n != 1) {
            // 认领已被僵尸回收夺走（极端时序）：不要覆盖新认领者的状态
            log.warn('outbox deliver failed id={} attempt={}/{} but markFailed rows={}, skip (reclaimed by zombie sweep)',
                    row.id, next, maxAttempts, n)
            return
        }
        log.warn('outbox deliver failed id={} attempt={}/{} retry after {}s: {}',
                row.id, next, maxAttempts, delaySec, e.message)
    }

    private void deadLetter(OutboxEvent row, String reason) {
        outbox.markFailed(row.id, ownerId, OutboxEvent.Status.DEAD.name(),
                Instant.now().plus(1, ChronoUnit.HOURS), reason)
        metrics.outboxDelivered('DEAD')
        // ERROR 级：接入 CloudWatch Alarm → SNS，人工介入重放
        log.error('outbox DEAD id={} type={} aggregate={} tenant={} reason={}',
                row.id, row.eventType, row.aggregateId, row.tenantId, reason)
    }

    private static String truncate(@Nullable String s, int max = 500) {
        if (!s) return 'unknown'
        s.length() > max ? s.substring(0, max) : s
    }

    static int parseSeconds(@Nullable String v) {
        if (!v) return 120
        def m = v =~ /^\s*(\d+)\s*(s|sec|m|min|h)?\s*$/
        if (!m.matches()) return 120
        long n = m.group(1).toLong()
        switch (m.group(2)) {
            case 'h': return (int) Math.min(n * 3600, 24 * 3600)
            case 's': case 'sec': return (int) n
            default: return (int) Math.min(n * 60, 24 * 3600)
        }
    }
}
