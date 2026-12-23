package com.acme.shop.service

import groovy.transform.CompileStatic
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.api.sync.RedisCommands
import io.micronaut.context.annotation.Requires
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * 登录失败限流器——Redis 全局限流实现（v4.9）。
 *
 * <p>用 Redis ZSET 实现滑动窗口：member=失败时间戳(毫秒)，score=时间戳。
 * 多实例共享 Redis，计数全局一致。过期记录靠 ZREMRANGEBYSCORE 清理。
 *
 * <p>启用：配置 {@code shop.auth.rate-limit.redis-enabled=true} 和 {@code redis.uri=redis://localhost:6379}。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.auth.rate-limit.redis-enabled', value = 'true')
class RedisAuthRateLimiter implements AuthRateLimitStrategy {

    private static final log = LoggerFactory.getLogger(RedisAuthRateLimiter)
    private static final String KEY_PREFIX = 'shop:auth:failures:'

    private final RedisCommands<String, String> redis
    private final RedisClient client
    private volatile boolean degraded = false   // 连接失败降级模式：所有方法直接放行

    RedisAuthRateLimiter(@io.micronaut.context.annotation.Value('${redis.uri:redis://localhost:6379}') String redisUri) {
        RedisCommands<String, String> conn = null
        RedisClient cli = null
        try {
            cli = RedisClient.create(RedisURI.create(redisUri))
            conn = cli.connect().sync()
            log.info('Auth rate limiter: Redis mode enabled, uri={}', redisUri)
        } catch (Exception e) {
            log.error('Auth rate limiter: Redis connection failed, degraded to allow-all mode: {}', e.message)
            this.degraded = true
            this.client = null
            this.redis = null
            return
        }
        this.client = cli
        this.redis = conn
    }

    @Override
    long retryAfterSeconds(String key, int maxAttempts, long nowMillis, long windowMillis) {
        if (degraded || redis == null) return 0L
        if (maxAttempts <= 0 || windowMillis <= 0) return 0L
        try {
            long cutoff = nowMillis - windowMillis
            String zkey = KEY_PREFIX + key
            redis.zremrangebyscore(zkey, 0, cutoff)
            Long count = redis.zcard(zkey)
            if (count == null || count < maxAttempts) return 0L
            def firstMember = redis.zrange(zkey, 0, 0, true)
            if (firstMember == null || firstMember.isEmpty()) return 0L
            Double oldestScore = firstMember[0].score
            if (oldestScore == null) return 0L
            long waitMs = oldestScore.longValue() + windowMillis - nowMillis
            return Math.max(1L, (waitMs + 999L) / 1000L)
        } catch (Exception e) {
            log.error('Redis rate limiter error on retryAfter: {}, fallback to allow', e.message)
            return 0L
        }
    }

    @Override
    void recordFailure(String key, long nowMillis, long windowMillis) {
        if (degraded || redis == null) return
        if (windowMillis <= 0) return
        try {
            long cutoff = nowMillis - windowMillis
            String zkey = KEY_PREFIX + key
            redis.zremrangebyscore(zkey, 0, cutoff)
            redis.zadd(zkey, nowMillis, String.valueOf(nowMillis))
            redis.expire(zkey, (windowMillis / 1000L as int) + 60)
        } catch (Exception e) {
            log.error('Redis rate limiter error on recordFailure: {}, ignore', e.message)
        }
    }

    @Override
    void reset(String key) {
        if (degraded || redis == null) return
        try { redis.del(KEY_PREFIX + key) } catch (Exception ignored) {}
    }

    @Override
    int trackedKeys() {
        if (degraded || redis == null) return 0
        try {
            redis.scan('0', KEY_PREFIX + '*', 1000)?.keys?.size() ?: 0
        } catch (Exception e) {
            log.warn('Redis trackedKeys scan failed: {}', e.message)
            0
        }
    }

    @Override
    int failureCount(String key, long nowMillis, long windowMillis) {
        if (degraded || redis == null) return 0
        try {
            long cutoff = nowMillis - windowMillis
            String zkey = KEY_PREFIX + key
            redis.zremrangebyscore(zkey, 0, cutoff)
            redis.zcard(zkey)?.intValue() ?: 0
        } catch (Exception e) {
            log.warn('Redis failureCount error: {}, fallback 0', e.message)
            0
        }
    }

    @PreDestroy
    void shutdown() {
        if (client == null) return
        try { client.shutdown() } catch (Exception ignored) {}
    }
}
