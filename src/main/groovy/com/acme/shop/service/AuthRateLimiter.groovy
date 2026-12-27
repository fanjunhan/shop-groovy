package com.acme.shop.service

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Primary
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 登录失败限流器——内存实现（默认）。
 * 按 key（tenantId|username）维护滑动窗口内的失败时间戳。
 *
 * <p>单实例内存实现：多实例部署时各实例独立计数。生产环境启用
 * {@link RedisAuthRateLimiter}（shop.auth.rate-limit.redis-enabled=true）做全局限流。
 */
@CompileStatic
@Singleton
@Primary
@Requires(property = 'shop.auth.rate-limit.redis-enabled', notEquals = 'true', defaultValue = 'false')
class AuthRateLimiter implements AuthRateLimitStrategy {

    private static final int MAX_TRACKED_KEYS = 100_000

    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<Long>> failures = new ConcurrentHashMap<>()

    @Override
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

    @Override
    long checkAndRecordAttempt(String key, int maxAttempts, long nowMillis, long windowMillis) {
        if (maxAttempts <= 0 || windowMillis <= 0) return 0L
        if (failures.size() >= MAX_TRACKED_KEYS && !failures.containsKey(key)) return 0L
        ConcurrentLinkedDeque<Long> q = failures.computeIfAbsent(key) { new ConcurrentLinkedDeque<Long>() }
        synchronized (q) {
            prune(q, nowMillis - windowMillis)
            if (q.size() >= maxAttempts) {
                Long oldest = q.peekFirst()
                if (oldest == null) return 0L
                long waitMs = oldest + windowMillis - nowMillis
                return Math.max(1L, (waitMs + 999L) / 1000L)
            }
            q.addLast(nowMillis)
            return 0L
        }
    }

    @Override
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

    @Override
    void reset(String key) { failures.remove(key) }

    @Override
    int trackedKeys() { failures.size() }

    @Override
    int failureCount(String key, long nowMillis, long windowMillis) {
        ConcurrentLinkedDeque<Long> q = failures.get(key)
        if (q == null) return 0
        synchronized (q) {
            prune(q, nowMillis - windowMillis)
            q.size()
        }
    }

    /** 窗口内未过期的失败时间戳快照，供 Redis 降级恢复时回放到全局限流器。 */
    Map<String, List<Long>> activeFailures(long nowMillis, long windowMillis) {
        if (windowMillis <= 0) return Collections.emptyMap()
        long cutoff = nowMillis - windowMillis
        Map<String, List<Long>> snapshot = new LinkedHashMap<>()
        failures.each { String key, ConcurrentLinkedDeque<Long> q ->
            synchronized (q) {
                List<Long> timestamps = q.findAll { Long ts -> ts > cutoff } as List<Long>
                if (!timestamps.isEmpty()) snapshot.put(key, timestamps)
            }
        }
        snapshot
    }

    /** 清空本地计数（仅在快照已成功回放至全局限流器后调用）。 */
    void clear() { failures.clear() }

    private static void prune(ConcurrentLinkedDeque<Long> q, long cutoff) {
        while (!q.isEmpty()) {
            Long first = q.peekFirst()
            if (first == null || first > cutoff) break
            q.pollFirst()
        }
    }
}
