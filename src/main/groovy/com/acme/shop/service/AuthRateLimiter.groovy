package com.acme.shop.service

import groovy.transform.CompileStatic
import jakarta.inject.Singleton

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 登录失败限流器（v4.2）：按 key（tenantId|username）维护滑动窗口内的失败时间戳。
 *
 * <p>单实例内存实现：多实例部署时各实例独立计数，需配合网关/Redis 等做全局限流；
 * 失败记录数上限防止恶意用户名枚举耗尽内存。线程安全（每 key 独立同步）。
 */
@CompileStatic
@Singleton
class AuthRateLimiter {

    private static final int MAX_TRACKED_KEYS = 100_000

    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<Long>> failures = new ConcurrentHashMap<>()

    /**
     * 判断 key 是否已被限流。返回 0 表示允许尝试；大于 0 表示需等待的秒数。
     */
    long retryAfterSeconds(String key, int maxAttempts, long nowMillis, long windowMillis) {
        if (maxAttempts <= 0 || windowMillis <= 0) return 0L
        ConcurrentLinkedDeque<Long> q = failures.get(key)
        if (q == null) return 0L
        synchronized (q) {
            prune(q, nowMillis - windowMillis)
            if (q.size() < maxAttempts) return 0L
            Long oldest = q.peekFirst()
            if (oldest == null) return 0L
            long waitMs = oldest + windowMillis - nowMillis
            return Math.max(1L, (waitMs + 999L) / 1000L)
        }
    }

    /** 记录一次登录失败；窗口外的旧失败记录会被清理。 */
    void recordFailure(String key, long nowMillis, long windowMillis) {
        if (windowMillis <= 0) return
        if (failures.size() >= MAX_TRACKED_KEYS && !failures.containsKey(key)) {
            return
        }
        ConcurrentLinkedDeque<Long> q = failures.computeIfAbsent(key) { new ConcurrentLinkedDeque<Long>() }
        synchronized (q) {
            q.addLast(nowMillis)
            prune(q, nowMillis - windowMillis)
        }
    }

    /** 登录成功后清零该 key 的失败记录。 */
    void reset(String key) {
        failures.remove(key)
    }

    /** 当前跟踪的 key 数（监控/测试用）。 */
    int trackedKeys() {
        failures.size()
    }

    /** 指定 key 在窗口内的失败次数（监控/测试用）。 */
    int failureCount(String key, long nowMillis, long windowMillis) {
        ConcurrentLinkedDeque<Long> q = failures.get(key)
        if (q == null) return 0
        synchronized (q) {
            prune(q, nowMillis - windowMillis)
            q.size()
        }
    }

    private static void prune(ConcurrentLinkedDeque<Long> q, long cutoff) {
        while (!q.isEmpty()) {
            Long first = q.peekFirst()
            if (first == null || first > cutoff) break
            q.pollFirst()
        }
    }
}
