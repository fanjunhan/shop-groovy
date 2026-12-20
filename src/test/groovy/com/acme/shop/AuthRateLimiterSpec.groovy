package com.acme.shop

import com.acme.shop.service.AuthRateLimiter
import spock.lang.Specification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 登录失败限流器单元测试（不启动 Micronaut 容器）：
 * 达到窗口上限后限流、滑动窗口过期恢复、成功登录重置、并发记录安全、非法配置直接放行。
 */
class AuthRateLimiterSpec extends Specification {

    private static final String KEY = 'acme-corp|customer'
    private static final int MAX = 5
    private static final long WINDOW = 60_000L

    def '窗口内连续失败达到上限后被限流并返回等待秒数'() {
        given:
        def limiter = new AuthRateLimiter()
        long t0 = 1_000_000L

        when:
        (1..MAX).each { limiter.recordFailure(KEY, t0 + it, WINDOW) }
        long retry = limiter.retryAfterSeconds(KEY, MAX, t0 + 10, WINDOW)

        then:
        limiter.trackedKeys() == 1
        limiter.failureCount(KEY, t0 + 10, WINDOW) == MAX
        retry == 60L
    }

    def '达到上限前仍允许尝试，且未知 key 不受限'() {
        given:
        def limiter = new AuthRateLimiter()
        long t0 = 2_000_000L

        when:
        (1..(MAX - 1)).each { limiter.recordFailure(KEY, t0 + it, WINDOW) }

        then:
        limiter.retryAfterSeconds(KEY, MAX, t0 + 10, WINDOW) == 0L
        limiter.retryAfterSeconds('other|nobody', MAX, t0 + 10, WINDOW) == 0L
    }

    def '窗口滑动后旧失败记录过期自动恢复'() {
        given:
        def limiter = new AuthRateLimiter()
        long t0 = 3_000_000L
        (1..MAX).each { limiter.recordFailure(KEY, t0 + it, WINDOW) }

        expect: '上限刚达到时被限流'
        limiter.retryAfterSeconds(KEY, MAX, t0 + 10, WINDOW) > 0

        when: '时间推进到第一条失败记录刚好滑出窗口'
        long atExpiry = t0 + 1 + WINDOW
        long retry = limiter.retryAfterSeconds(KEY, MAX, atExpiry, WINDOW)

        then:
        retry == 0L
        limiter.failureCount(KEY, atExpiry, WINDOW) == MAX - 1
    }

    def '成功登录 reset 后清空失败计数'() {
        given:
        def limiter = new AuthRateLimiter()
        long t0 = 4_000_000L
        (1..(MAX - 1)).each { limiter.recordFailure(KEY, t0 + it, WINDOW) }

        when:
        limiter.reset(KEY)

        then:
        limiter.failureCount(KEY, t0 + 10, WINDOW) == 0
        limiter.trackedKeys() == 0
        limiter.retryAfterSeconds(KEY, MAX, t0 + 10, WINDOW) == 0L
    }

    def '并发记录同一 key 不丢失计数且线程安全'() {
        given:
        def limiter = new AuthRateLimiter()
        int threads = 8
        int perThread = 50
        long t0 = 5_000_000L
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)

        when:
        threads.times {
            pool.submit {
                try {
                    gate.await()
                    perThread.times { i -> limiter.recordFailure(KEY, t0 + i, WINDOW) }
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()

        then:
        limiter.failureCount(KEY, t0 + perThread, WINDOW) == threads * perThread
        limiter.retryAfterSeconds(KEY, MAX, t0 + perThread, WINDOW) > 0
    }

    def 'maxAttempts 或 window 非正数时直接放行'() {
        given:
        def limiter = new AuthRateLimiter()
        long t0 = 6_000_000L
        limiter.recordFailure(KEY, t0, 0L)

        expect:
        limiter.retryAfterSeconds(KEY, 0, t0, WINDOW) == 0L
        limiter.retryAfterSeconds(KEY, MAX, t0, 0L) == 0L
        limiter.failureCount(KEY, t0, WINDOW) == 0
    }
}
