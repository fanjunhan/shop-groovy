package com.acme.shop.service.outbox

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.EventTypeRegistry
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.OutboxRepository
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 本地/测试用的 outbox 中继：把 outbox 里的事件同步转发到 DomainEventBus（内存），
 * 让存量测试可以继续断言「事件确实发出了」，同时验证 outbox 行确实被写成 SENT。
 *
 * <p>与 {@link OutboxRelay} 互斥：后者要求容器里有 EventBridgeClient，本类要求<b>没有</b>，
* 两者不会同时注册，因此不存在双通道重复投递。
 * 生产环境<b>不会</b>加载本类，因此不会出现双通道重复投递。
 *
 * <p>注意本类同样走「认领 → 事务外投递 → 标记」三段式，与生产实现保持同一套状态流转，
 * 这样测试覆盖到的才是真实逻辑，而不是另一条平行路径。
 */
@CompileStatic
@Singleton
@Requires(missingBeans = software.amazon.awssdk.services.eventbridge.EventBridgeClient)
class LocalOutboxRelay {

    private static final log = LoggerFactory.getLogger(LocalOutboxRelay)

    private final OutboxRepository outbox
    private final DomainEventBus eventBus
    private final EventTypeRegistry registry
    private final ObservabilitySupport metrics
    private final String ownerId = "local#${Long.toHexString(System.identityHashCode(this))}"

    LocalOutboxRelay(OutboxRepository outbox, DomainEventBus eventBus,
                     EventTypeRegistry registry, ObservabilitySupport metrics) {
        this.outbox = outbox
        this.eventBus = eventBus
        this.registry = registry
        this.metrics = metrics
    }

    /** 僵尸回收：认领超时未完成的事件归还 PENDING，返回回收条数。 */
    int reclaimZombies() {
        outbox.reclaimZombies(Instant.now().minusSeconds(120))
    }

    /** 与生产 relay 同语义：认领一条就投一条，返回本次投递条数。 */
    int drain(int limit = 100) {
        int sent = 0
        for (int i = 0; i < limit; i++) {
            def ids = outbox.lockDueIds(Instant.now(), 1)
            if (ids.isEmpty()) break
            if (outbox.claim(ids, ownerId, Instant.now()) == 0) break
            def row = outbox.findById(ids.first()).orElse(null)
            if (row == null) break
            def evt = registry.fromJson(row.eventType, row.payload)
            if (evt == null) {
                outbox.markFailed(row.id, ownerId, OutboxEvent.Status.DEAD.name(),
                        Instant.now().plusSeconds(3600), 'UNPARSEABLE_PAYLOAD')
                metrics.outboxDelivered('DEAD')
                continue
            }
            eventBus.publish(evt)
            outbox.markSent(row.id)
            metrics.outboxDelivered('SENT')
            sent++
            log.debug('local relay sent {} id={}', row.eventType, row.id)
        }
        sent
    }
}
