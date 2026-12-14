package com.acme.shop

import com.acme.shop.service.IdempotencyDynamoStore
import com.acme.shop.service.IdempotencyJdbcStore
import com.acme.shop.service.IdempotencyService
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 修复项 1 的验证：幂等抢占必须「无竞态」。
 *
 * <p>核心不是「同一个 key 第二次调用返回什么」，而是
 * <b>并发场景下有且只有一个调用方能进入业务</b>。v3 的先查后写在这里会挂 ——
 * 20 个线程会全部读到「不存在」并各自扣一次库存。
 *
 * <p>本 Spec 跑在关系库实现（IdempotencyJdbcStore，靠 ON CONFLICT + 唯一索引）上，
 * 语义与 DynamoDB 条件写等价；DynamoDB 版本的差异只在传输层，
 * 需要真机验证请跑 IdempotencyDynamoSpec（@Requires(beans = DynamoDbEnhancedClient)）。
 */
@MicronautTest
class IdempotencyServiceSpec extends Specification {

    @Inject IdempotencyService idempotency
    @Inject IdempotencyJdbcStore jdbcStore

    private static final String TENANT = 't-idem'

    def '抢占成功者可以完结，回放拿到首次响应体'() {
        given:
        def key = 'key-replay'
        def pk = IdempotencyService.pkOf(TENANT, key)

        when: '第一次抢占'
        def c1 = idempotency.claim(TENANT, key, 'hash-A')

        then:
        c1.acquired
        c1.owner

        when: '业务完成并写入响应'
        idempotency.complete(pk, c1.owner, 202, '{"orderNo":"SO-1"}')
        def c2 = idempotency.claim(TENANT, key, 'hash-A')

        then: '第二次不再是抢占者，而是回放'
        !c2.acquired
        c2.replayStatus == 202
        c2.replayBody == '{"orderNo":"SO-1"}'
        c2.errorCode == null          // null = 正常回放
    }

    def '并发抢占：N 个线程只有一个 acquired'() {
        given:
        def key = 'key-race'
        int threads = 20
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)
        def acquired = new AtomicInteger(0)
        def replayed = new AtomicInteger(0)

        when: '20 个线程同时抢同一个 key'
        (0..<threads).each {
            pool.submit {
                try {
                    gate.await()
                    def c = idempotency.claim(TENANT, key, 'hash-race')
                    if (c.acquired) {
                        acquired.incrementAndGet()
                        // 模拟业务耗时，放大竞态窗口
                        Thread.sleep(50)
                        idempotency.complete(IdempotencyService.pkOf(TENANT, key), c.owner, 202, '{"orderNo":"SO-RACE"}')
                    } else if (c.errorCode == 'IN_PROGRESS') {
                        replayed.incrementAndGet()
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()

        then: '有且只有一个线程进入业务'
        acquired.get() == 1

        and: '其余要么等到了回放，要么被判为进行中；绝不允许第二个 acquired'
        acquired.get() + replayed.get() <= threads   // 其余可能被回放/拒绝，关键是没有第二个 acquired
    }

    def '同一个 key 复用不同请求体 → 422 KEY_REUSED'() {
        given:
        def key = 'key-reuse'
        def c1 = idempotency.claim(TENANT, key, 'hash-1')
        idempotency.complete(IdempotencyService.pkOf(TENANT, key), c1.owner, 202, '{}')

        when:
        def c2 = idempotency.claim(TENANT, key, 'hash-2-DIFFERENT')

        then:
        !c2.acquired
        c2.errorCode == 'KEY_REUSED'
    }

    def '租约过期后由其他请求 CAS 接管，不会永久卡死'() {
        given: '一条租约已过期的 IN_PROGRESS 记录（模拟持有者进程崩溃）'
        def key = 'key-stale'
        def pk = IdempotencyService.pkOf(TENANT, key)
        jdbcStore.insertForTest(pk, 'hash-stale', 'dead-owner', Instant.now().epochSecond - 600)

        when:
        def c = idempotency.claim(TENANT, key, 'hash-stale')

        then: '新请求成功接管'
        c.acquired
        c.owner != 'dead-owner'

        when: '原持有者"复活"后尝试完结'
        idempotency.complete(pk, 'dead-owner', 202, '{"orderNo":"STALE"}')
        def after = idempotency.claim(TENANT, key, 'hash-stale')

        then: '旧持有者写不进去，接管者的结果没被覆盖'
        !after.acquired
        after.replayBody != '{"orderNo":"STALE"}'
    }

    def '非持有者无法改写记录（CAS 生效）'() {
        given:
        def key = 'key-cas'
        def c = idempotency.claim(TENANT, key, 'h')
        def pk = IdempotencyService.pkOf(TENANT, key)

        when:
        idempotency.complete(pk, 'someone-else', 202, '{"orderNo":"HACK"}')
        def again = idempotency.claim(TENANT, key, 'h')

        then: '冒充者写不进去，记录仍是 IN_PROGRESS'
        !again.acquired
        again.errorCode == 'IN_PROGRESS'

        cleanup:
        idempotency.complete(pk, c.owner, 202, '{"orderNo":"OK"}')
    }

    def 'fail 之后允许用同一个 key 重试'() {
        given:
        def key = 'key-fail'
        def c1 = idempotency.claim(TENANT, key, 'h')
        def pk = IdempotencyService.pkOf(TENANT, key)

        when: '业务失败'
        idempotency.fail(pk, c1.owner)
        def c2 = idempotency.claim(TENANT, key, 'h')

        then: '可以重新抢占，不需要客户端换 key'
        c2.acquired
    }

    def 'sweepExpired 把僵死记录置为 FAILED'() {
        given:
        def key = 'key-sweep'
        jdbcStore.insertForTest(IdempotencyService.pkOf(TENANT, key), 'h', 'ghost', Instant.now().epochSecond - 999)

        when:
        int n = idempotency.sweepExpired()

        then:
        n >= 1
        idempotency.claim(TENANT, key, 'h').acquired
    }

    def '租户隔离：不同租户可用相同 clientKey 互不影响'() {
        given:
        def c1 = idempotency.claim('tenant-A', 'same-key', 'h')
        idempotency.complete(IdempotencyService.pkOf('tenant-A', 'same-key'), c1.owner, 202, '{"orderNo":"A"}')

        when:
        def c2 = idempotency.claim('tenant-B', 'same-key', 'h')

        then: 'B 完全不受 A 的记录影响'
        c2.acquired
    }

    def '续租成功可延长租约，失败返回 false'() {
        given:
        def key = 'key-renew'
        def c = idempotency.claim(TENANT, key, 'h')
        def pk = IdempotencyService.pkOf(TENANT, key)

        expect:
        idempotency.renew(pk, c.owner)
        !idempotency.renew(pk, 'impostor')

        cleanup:
        idempotency.complete(pk, c.owner, 202, '{}')
    }

    def 'TTL 配置解析容错'() {
        expect:
        IdempotencyService.parseTtlSeconds(null) == 24 * 3600
        IdempotencyService.parseTtlSeconds('30m') == 30 * 60
        IdempotencyService.parseTtlSeconds('2h') == 2 * 3600
        IdempotencyService.parseTtlSeconds('45s') == 45
        IdempotencyService.parseTtlSeconds('garbage') == 24 * 3600
        IdempotencyService.parseTtlSeconds('999h') == 7 * 24 * 3600   // 上限收敛，防误配
    }

    /** 防止静态编译把 Dynamo 实现裁掉：确认两个 Store 实现类都在（互斥由 @Requires 决定，不会同时生效）。 */
    def '两个 Store 实现均可用（运行时按配置二选一）'() {
        expect:
        jdbcStore instanceof IdempotencyJdbcStore
        IdempotencyDynamoStore.name == 'com.acme.shop.service.IdempotencyDynamoStore'
    }

    /** 并发下 map 的 value 统计：确保没有同一 pk 被两次抢占（双保险断言）。 */
    def '高并发不同 key 各自独立，互不串扰'() {
        given:
        def threads = 16
        def perKey = 5
        def pool = Executors.newFixedThreadPool(threads)
        def results = new ConcurrentHashMap<String, AtomicInteger>()
        def latch = new CountDownLatch(threads * perKey)

        when:
        (0..<threads).each { t ->
            (0..<perKey).each { i ->
                pool.submit {
                    try {
                        def key = "key-multi-$i"
                        def c = idempotency.claim(TENANT, key, "h-$i")
                        if (c.acquired) {
                            results.computeIfAbsent(key, { new AtomicInteger() }).incrementAndGet()
                            idempotency.complete(IdempotencyService.pkOf(TENANT, key), c.owner, 202, '{}')
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
        }
        latch.await()
        pool.shutdown()

        then: '每个 key 恰好被抢占一次'
        results.size() == perKey
        results.values().every { it.get() == 1 }
    }
}
