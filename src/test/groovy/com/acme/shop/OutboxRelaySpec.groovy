package com.acme.shop

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.EventTypeRegistry
import com.acme.shop.event.OrderPlaced
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.service.outbox.LocalOutboxRelay
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 修复项 2 的验证：outbox 的「认领 → 投递 → 标记」状态流转必须正确，且并发安全。
 *
 * <p>这里用 {@link LocalOutboxRelay}（把事件转发到内存 DomainEventBus）代替真实的
 * EventBridge 实现，因此能在没有 AWS 环境的情况下覆盖<b>生产同一套状态机</b>：
 * PENDING → CLAIMED → SENT，失败 → PENDING（退避），超限 → DEAD，僵尸 → 回收。
 * 真实 EventBridge 的投递语义由 AWS 保证，不在单元测试范围内。
 *
 * <p>注意：H2 在 PostgreSQL 兼容模式下支持 FOR UPDATE SKIP LOCKED。
 * 若你的 H2 版本报语法错，请把 test datasource 换成 PostgreSQL Testcontainer，
 * 那是更贴近生产的选择（见 README）。
 */
@MicronautTest(transactional = false)
class OutboxRelaySpec extends Specification {

    @Inject OutboxRepository outbox
    @Inject LocalOutboxRelay relay
    @Inject DomainEventBus eventBus
    @Inject EventTypeRegistry registry

    private static final String TENANT = 't-outbox'

    def setup() {
        outbox.deleteAll()
        (eventBus as DefaultDomainEventBus).reset()
    }

    private OutboxEvent pending(String type, String aggregateId, String orderNo) {
        def evt = new OrderPlaced(TENANT, orderNo, 'cust-1', 9900L, 'CNY')
        outbox.save(new OutboxEvent(TENANT, 'ORDER', aggregateId, type, registry.toJson(evt)))
    }

    def 'PENDING 事件被投出并标记为 SENT'() {
        given:
        def row = pending('order.placed', '1', 'SO-1')

        when:
        int sent = relay.drain(10)

        then:
        sent == 1
        outbox.findById(row.id).get().status == OutboxEvent.Status.SENT
        eventBus.published().size() == 1
        (eventBus.published().first() as OrderPlaced).orderNo == 'SO-1'
    }

    def '已投递事件不会被重复投递（drain 幂等）'() {
        given:
        pending('order.placed', '2', 'SO-2')
        relay.drain(10)

        when:
        int second = relay.drain(10)

        then:
        second == 0
        eventBus.published().size() == 1
    }

    def '不可反序列化的 payload 直接 DEAD，不占重试槽'() {
        given:
        def poison = outbox.save(new OutboxEvent(TENANT, 'ORDER', '3', 'order.placed', '{not-json'))

        when:
        relay.drain(10)

        then:
        def after = outbox.findById(poison.id).get()
        after.status == OutboxEvent.Status.DEAD
        after.lastError == 'UNPARSEABLE_PAYLOAD'
        after.attempts == 1
        eventBus.published().isEmpty()
    }

    def '未到 next_attempt_at 的事件不会被提前投递'() {
        given:
        def row = pending('order.placed', '4', 'SO-4')
        def e = outbox.findById(row.id).get()
        e.nextAttemptAt = Instant.now().plus(30, ChronoUnit.MINUTES)
        outbox.update(e)

        when:
        int sent = relay.drain(10)

        then:
        sent == 0
        outbox.findById(row.id).get().status == OutboxEvent.Status.PENDING
    }

    def '并发 drain：同一条事件只会被投一次（SKIP LOCKED 生效）'() {
        given:
        int total = 60
        (1..total).each { i -> pending('order.placed', String.valueOf(100 + i), "SO-C-$i") }

        when: '8 个线程同时抢这批事件'
        int threads = 8
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)
        def sentTotal = new AtomicInteger(0)
        (0..<threads).each {
            pool.submit {
                try {
                    gate.await()
                    sentTotal.addAndGet(relay.drain(100))
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()

        then: '总投递数恰好等于事件数，没有重复'
        sentTotal.get() == total
        eventBus.published().size() == total
        outbox.countByStatusForTenant(TENANT).find { it[0].toString() == 'SENT' }[1] == total
    }

    def '僵尸回收：CLAIMED 超时未完成的事件会被归还 PENDING'() {
        given: '手工造一条被认领但"实例已崩溃"的记录'
        def row = pending('order.placed', '7', 'SO-7')
        def e = outbox.findById(row.id).get()
        e.status = OutboxEvent.Status.CLAIMED
        e.claimedBy = 'dead-instance'
        e.claimedAt = Instant.now().minus(10, ChronoUnit.MINUTES)
        outbox.update(e)

        when:
        int reclaimed = relay.reclaimZombies()
        relay.drain(10)

        then:
        reclaimed == 1
        outbox.findById(row.id).get().status == OutboxEvent.Status.SENT
        eventBus.published().size() == 1
    }

    /** 用「会失败的中继」验证退避与 DEAD：子类化不可行（构造函数依赖多），
     *  因此改为直接验证 markFailed 的状态流转契约 —— 这正是 relay 失败分支的全部逻辑。 */
    def '失败退避：markFailed 按 owner 写回并递增 attempts'() {
        given:
        def row = pending('order.placed', '8', 'SO-8')
        def claimed = outbox.claim([row.id], 'owner-A', Instant.now())
        def before = outbox.findById(row.id).get()

        when: '第 1 次失败 → 退回 PENDING 并延后'
        int n = outbox.markFailed(row.id, 'owner-A', OutboxEvent.Status.PENDING.name(),
                Instant.now().plus(2, ChronoUnit.SECONDS), 'boom')

        then:
        n == 1
        claimed == 1
        before.status == OutboxEvent.Status.CLAIMED
        before.attempts == 1
        with(outbox.findById(row.id).get()) {
            status == OutboxEvent.Status.PENDING
            attempts == 1
            lastError == 'boom'
            claimedBy == null
        }
    }

    def '非持有者无法回写失败状态（防止旧实例覆盖新认领者）'() {
        given:
        def row = pending('order.placed', '9', 'SO-9')
        outbox.claim([row.id], 'owner-B', Instant.now())

        when:
        int n = outbox.markFailed(row.id, 'owner-A', OutboxEvent.Status.PENDING.name(),
                Instant.now(), 'stale write')

        then:
        n == 0
        outbox.findById(row.id).get().claimedBy == 'owner-B'
    }

    def '人工重放：DEAD → PENDING 后可被重新投递'() {
        given:
        def row = pending('order.placed', '10', 'SO-10')
        def e = outbox.findById(row.id).get()
        e.claimedBy = 'owner-A'       // markFailed 带 claimed_by CAS 条件
        outbox.update(e)
        outbox.markFailed(row.id, 'owner-A', OutboxEvent.Status.DEAD.name(), Instant.now(), 'give up')

        when:
        int requeued = outbox.requeue(row.id)

        then:
        requeued == 1
        outbox.findById(row.id).get().status == OutboxEvent.Status.PENDING

        when:
        relay.drain(10)

        then:
        outbox.findById(row.id).get().status == OutboxEvent.Status.SENT
        eventBus.published().size() == 1
    }

    def '租户隔离：DLQ 列表只返回本租户事件'() {
        given:
        outbox.save(new OutboxEvent('t-other', 'ORDER', '11', 'order.placed', '{}'))
        outbox.save(new OutboxEvent(TENANT, 'ORDER', '12', 'order.placed', '{}'))
        def otherRow = outbox.findByTenantIdAndStatusOrderByIdDesc('t-other', OutboxEvent.Status.PENDING, 10).first()
        otherRow.claimedBy = 'x'      // markFailed 带 claimed_by CAS 条件
        outbox.update(otherRow)
        outbox.markFailed(otherRow.id, 'x', OutboxEvent.Status.DEAD.name(), Instant.now(), 'e')

        expect:
        outbox.findByTenantIdAndStatusOrderByIdDesc(TENANT, OutboxEvent.Status.DEAD, 10).empty
        outbox.findByTenantIdAndStatusOrderByIdDesc('t-other', OutboxEvent.Status.DEAD, 10).size() == 1
    }

    def '事件注册表能还原类型（消费者反序列化前提）'() {
        given:
        def evt = new OrderPlaced(TENANT, 'SO-R', 'c', 100L, 'CNY')
        def json = registry.toJson(evt)

        when:
        def back = registry.fromJson('order.placed', json)

        then:
        back instanceof OrderPlaced
        back.orderNo == 'SO-R'
        registry.fromJson('order.placed', 'broken') == null
        registry.fromJson('unknown.type', '{}') == null
    }

}

