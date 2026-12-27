package com.acme.shop.service

import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.sync.RedisCommands
import spock.lang.Specification

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Redis 登录限流降级恢复回归：
 * 故障期间本地限流绝不放行；冷却到点探针成功后回放本地失败快照并切回 Redis 全局模式。
 */
class RedisAuthRateLimiterRecoverySpec extends Specification {

    private static final String KEY = 'acme|bob'
    private static final int MAX = 3
    private static final long WINDOW = 60_000L
    private static final long T0 = 1_000_000L

    def 'Redis 故障降级后本地仍限流，恢复时回放本地快照并切回 Redis 全局模式'() {
        given:
        def healthy = new AtomicBoolean(true)
        def conn = Mock(RedisCommands)
        def limiter = new RedisAuthRateLimiter({ ->
            if (!healthy.get()) throw new RuntimeException('redis down')
            conn
        } as Closure<RedisCommands>, 0L)
        conn.eval(_, _, _, _) >> { args ->
            if (!healthy.get()) throw new RuntimeException('redis down')
            0L
        }

        when: 'Redis 不可用，连续 3 次尝试走本地兜底'
        healthy.set(false)
        def firstThree = (1..3).collect { limiter.checkAndRecordAttempt(KEY, MAX, T0 + it, WINDOW) }

        then: '已降级且 3 次都放行（未达上限）'
        limiter.degraded
        firstThree.every { it == 0L }
        limiter.failureCount(KEY, T0 + 10, WINDOW) == 3

        when: '第 4 次仍处降级态'
        long blockedLocally = limiter.checkAndRecordAttempt(KEY, MAX, T0 + 4, WINDOW)

        then: '本地限流生效，绝不放行'
        blockedLocally > 0L
        limiter.degraded

        when: 'Redis 恢复健康，下一次请求触发冷却探针'
        healthy.set(true)
        long afterRecovery = limiter.checkAndRecordAttempt(KEY, MAX, T0 + 5, WINDOW)

        then: '探针成功、降级解除、本次请求走 Redis Lua'
        !limiter.degraded
        afterRecovery == 0L
        1 * conn.ping() >> 'PONG'

        and: '降级期间的 3 条本地失败记录已回放至 Redis ZSET'
        3 * conn.zadd('shop:auth:failures:' + KEY, _, _)
        1 * conn.expire('shop:auth:failures:' + KEY, _ as long)
    }

    def '恢复探针失败时保持降级并继续本地限流'() {
        given:
        def healthy = new AtomicBoolean(false)
        def conn = Mock(RedisCommands)
        def limiter = new RedisAuthRateLimiter({ ->
            if (!healthy.get()) throw new RuntimeException('redis still down')
            conn
        } as Closure<RedisCommands>, 0L)
        conn.eval(_, _, _, _) >> { throw new RuntimeException('redis still down') }
        conn.ping() >> { throw new RuntimeException('ping failed') }

        when:
        (1..MAX).each { limiter.checkAndRecordAttempt(KEY, MAX, T0 + it, WINDOW) }
        long retry = limiter.checkAndRecordAttempt(KEY, MAX, T0 + MAX + 1, WINDOW)

        then:
        limiter.degraded
        retry > 0L
    }
}
