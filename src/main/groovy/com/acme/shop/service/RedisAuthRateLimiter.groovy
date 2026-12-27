package com.acme.shop.service

import groovy.transform.CompileStatic
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.sync.RedisCommands
import io.micronaut.context.annotation.Requires
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Duration
import java.util.UUID

/**
 * 登录失败限流器——Redis 全局限流实现（v4.9）。
 *
 * <p>用 Redis ZSET 实现滑动窗口：member=唯一随机串（避免同毫秒多次尝试被去重），score=毫秒时间戳。
 * 「检查 + 预记」由 Lua 脚本原子执行，杜绝多实例并发 TOCTOU；
 * Redis 不可用时不放行，而是降级到进程内 {@link AuthRateLimiter} 继续限流。
 *
 * <p><b>降级恢复（v5.0）</b>：降级期间按 {@code shop.auth.rate-limit.redis-recovery-cooldown-ms}
 * （默认 30s）单飞探针 Redis；恢复前将本地窗口内的失败记录回放至 ZSET，避免切换瞬间全局计数丢失，
 * 防止「Redis 抖动 → 降级 → 长时间各实例独立计数」造成防暴破强度退化。
 *
 * <p>启用：配置 {@code shop.auth.rate-limit.redis-enabled=true} 和 {@code redis.uri=redis://localhost:6379}。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.auth.rate-limit.redis-enabled', value = 'true')
class RedisAuthRateLimiter implements AuthRateLimitStrategy {

    private static final log = LoggerFactory.getLogger(RedisAuthRateLimiter)
    private static final String KEY_PREFIX = 'shop:auth:failures:'
    private static final long DEFAULT_RECOVERY_COOLDOWN_MS = 30_000L
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(2)

    // 原子滑动窗口：清理过期 -> 达上限则返回等待秒数 -> 否则记入本次尝试
    private static final String CHECK_AND_RECORD_LUA = '''
local key = KEYS[1]
local cutoff = tonumber(ARGV[1])
local now = tonumber(ARGV[2])
local maxAttempts = tonumber(ARGV[3])
local window = tonumber(ARGV[4])
local member = ARGV[5]
local ttl = tonumber(ARGV[6])
redis.call('ZREMRANGEBYSCORE', key, 0, cutoff)
local count = redis.call('ZCARD', key)
if count >= maxAttempts then
  local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
  local waitMs = tonumber(oldest[2]) + window - now
  if waitMs < 1000 then waitMs = 1000 end
  return math.ceil(waitMs / 1000)
end
redis.call('ZADD', key, now, member)
redis.call('EXPIRE', key, ttl)
return 0
'''

    private final String redisUri
    private final long recoveryCooldownMs
    private final Closure<RedisCommands<String, String>> connector  // 仅测试注入；生产为 null
    private final AuthRateLimiter localFallback = new AuthRateLimiter()
    private final Object recoveryLock = new Object()

    private volatile RedisClient client
    private volatile RedisCommands<String, String> redis
    private volatile boolean degraded = false   // 连接失败降级到本地内存限流（绝不放行）
    private volatile long nextProbeAt = 0L
    private volatile long lastWindowMillis = 60_000L

    RedisAuthRateLimiter(@io.micronaut.context.annotation.Value('${redis.uri:redis://localhost:6379}') String redisUri,
                         @io.micronaut.context.annotation.Value('${shop.auth.rate-limit.redis-recovery-cooldown-ms:30000}') long recoveryCooldownMs) {
        this.redisUri = redisUri
        this.recoveryCooldownMs = recoveryCooldownMs > 0 ? recoveryCooldownMs : DEFAULT_RECOVERY_COOLDOWN_MS
        this.connector = null
        RedisClient cli = null
        try {
            cli = RedisClient.create(newRedisUri(redisUri))
            this.redis = cli.connect().sync()
            this.client = cli
            log.info('Auth rate limiter: Redis mode enabled, uri={}', redisUri)
        } catch (Exception e) {
            shutdownClient(cli)
            this.client = null
            this.redis = null
            enterDegraded("initial connect failed: ${e.message}")
        }
    }

    /** 供单测注入受控连接工厂，验证降级、本地限流与冷却恢复全流程（cooldown=0 表示每次立即探针）。 */
    protected RedisAuthRateLimiter(Closure<RedisCommands<String, String>> connector, long recoveryCooldownMs) {
        this.redisUri = 'redis://test'
        this.recoveryCooldownMs = Math.max(0L, recoveryCooldownMs)
        this.connector = connector
        this.client = null
        try {
            this.redis = connector.call()
        } catch (Exception e) {
            this.redis = null
            enterDegraded("initial connect failed: ${e.message}")
        }
    }

    @Override
    long checkAndRecordAttempt(String key, int maxAttempts, long nowMillis, long windowMillis) {
        if (windowMillis > 0) lastWindowMillis = windowMillis
        if (degraded) tryRecover(nowMillis, windowMillis > 0 ? windowMillis : lastWindowMillis)
        if (degraded || redis == null) {
            return fallback { localFallback.checkAndRecordAttempt(key, maxAttempts, nowMillis, windowMillis) }
        }
        if (maxAttempts <= 0 || windowMillis <= 0) return 0L
        try {
            long cutoff = nowMillis - windowMillis
            String zkey = KEY_PREFIX + key
            String member = nowMillis + ':' + UUID.randomUUID().toString()
            int ttl = (int) (windowMillis / 1000L) + 60
            def result = redis.eval(CHECK_AND_RECORD_LUA, ScriptOutputType.INTEGER,
                    [zkey] as String[], String.valueOf(cutoff), String.valueOf(nowMillis),
                    String.valueOf(maxAttempts), String.valueOf(windowMillis), member, String.valueOf(ttl))
            return result == null ? 0L : ((Number) result).longValue()
        } catch (Exception e) {
            enterDegraded("checkAndRecordAttempt failed: ${e.message}")
            invalidateConnection()
            return fallback { localFallback.checkAndRecordAttempt(key, maxAttempts, nowMillis, windowMillis) }
        }
    }

    @Override
    long retryAfterSeconds(String key, int maxAttempts, long nowMillis, long windowMillis) {
        if (windowMillis > 0) lastWindowMillis = windowMillis
        if (degraded) tryRecover(nowMillis, windowMillis > 0 ? windowMillis : lastWindowMillis)
        if (degraded || redis == null) return fallback { localFallback.retryAfterSeconds(key, maxAttempts, nowMillis, windowMillis) }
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
            enterDegraded("retryAfterSeconds failed: ${e.message}")
            invalidateConnection()
            return fallback { localFallback.retryAfterSeconds(key, maxAttempts, nowMillis, windowMillis) }
        }
    }

    @Override
    void recordFailure(String key, long nowMillis, long windowMillis) {
        if (windowMillis > 0) lastWindowMillis = windowMillis
        if (degraded) tryRecover(nowMillis, windowMillis > 0 ? windowMillis : lastWindowMillis)
        if (degraded || redis == null) {
            fallback { localFallback.recordFailure(key, nowMillis, windowMillis); null }
            return
        }
        if (windowMillis <= 0) return
        try {
            long cutoff = nowMillis - windowMillis
            String zkey = KEY_PREFIX + key
            redis.zremrangebyscore(zkey, 0, cutoff)
            // member 唯一：同毫秒多次失败不会被 ZSET 去重吞掉
            redis.zadd(zkey, nowMillis, nowMillis + ':' + UUID.randomUUID().toString())
            redis.expire(zkey, (windowMillis / 1000L as int) + 60)
        } catch (Exception e) {
            enterDegraded("recordFailure failed: ${e.message}")
            invalidateConnection()
            fallback { localFallback.recordFailure(key, nowMillis, windowMillis); null }
        }
    }

    @Override
    void reset(String key) {
        long now = System.currentTimeMillis()
        if (degraded) tryRecover(now, lastWindowMillis)
        if (degraded || redis == null) {
            fallback { localFallback.reset(key); null }
            return
        }
        try { redis.del(KEY_PREFIX + key) }
        catch (Exception e) {
            enterDegraded("reset failed: ${e.message}")
            invalidateConnection()
            fallback { localFallback.reset(key); null }
        }
    }

    @Override
    int trackedKeys() {
        long now = System.currentTimeMillis()
        if (degraded) tryRecover(now, lastWindowMillis)
        if (degraded || redis == null) return fallback { localFallback.trackedKeys() }
        try {
            redis.scan('0', KEY_PREFIX + '*', 1000)?.keys?.size() ?: 0
        } catch (Exception e) {
            enterDegraded("trackedKeys scan failed: ${e.message}")
            invalidateConnection()
            return fallback { localFallback.trackedKeys() }
        }
    }

    @Override
    int failureCount(String key, long nowMillis, long windowMillis) {
        if (windowMillis > 0) lastWindowMillis = windowMillis
        if (degraded) tryRecover(nowMillis, windowMillis > 0 ? windowMillis : lastWindowMillis)
        if (degraded || redis == null) return fallback { localFallback.failureCount(key, nowMillis, windowMillis) }
        try {
            long cutoff = nowMillis - windowMillis
            String zkey = KEY_PREFIX + key
            redis.zremrangebyscore(zkey, 0, cutoff)
            redis.zcard(zkey)?.intValue() ?: 0
        } catch (Exception e) {
            enterDegraded("failureCount failed: ${e.message}")
            invalidateConnection()
            return fallback { localFallback.failureCount(key, nowMillis, windowMillis) }
        }
    }

    /** 降级状态仅供监控/诊断使用。 */
    boolean isDegraded() { degraded }

    /** 降级期间本地写入与恢复回放互斥，避免回放窗口内丢失失败计数。 */
    private <T> T fallback(Closure<T> action) {
        synchronized (recoveryLock) {
            (T) action.call()
        }
    }

    /**
     * 冷却到点后单飞探测 Redis：PING 成功 → 回放本地快照 → 切回 Redis 全局模式。
     * 任何一步失败都继续保持降级并把下次探针时间再推后一个冷却周期。
     */
    private void tryRecover(long nowMillis, long windowMillis) {
        // 冷却判断统一用墙钟时间；业务 nowMillis 仅用于回放窗口计算（单测可注入逻辑时间）
        long wallNow = System.currentTimeMillis()
        if (!degraded || wallNow < nextProbeAt) return
        synchronized (recoveryLock) {
            wallNow = System.currentTimeMillis()
            if (!degraded || wallNow < nextProbeAt) return
            nextProbeAt = wallNow + recoveryCooldownMs
            try {
                RedisCommands<String, String> conn = ensureConnection()
                String pong = conn.ping()
                if (!'PONG'.equalsIgnoreCase(pong)) {
                    throw new IllegalStateException("unexpected PING response: ${pong}")
                }
                // 回放本地窗口内失败记录（含刚过去窗口的旧值，交给 Redis Lua 再清理）
                replayLocalFailures(conn, localFallback.activeFailures(nowMillis, windowMillis), windowMillis)
                localFallback.clear()
                this.redis = conn
                degraded = false
                log.info('Auth rate limiter: Redis recovered, local failure snapshots replayed, cooldown={}ms', recoveryCooldownMs)
            } catch (Exception e) {
                invalidateConnection()
                log.warn('Auth rate limiter: Redis recovery probe failed, stay degraded for {}ms: {}',
                        recoveryCooldownMs, e.message)
            }
        }
    }

    private void replayLocalFailures(RedisCommands<String, String> conn,
                                     Map<String, List<Long>> snapshot, long windowMillis) {
        if (snapshot.isEmpty()) return
        int ttl = (int) (Math.max(windowMillis, 1000L) / 1000L) + 60
        snapshot.each { String key, List<Long> timestamps ->
            String zkey = KEY_PREFIX + key
            timestamps.each { Long ts ->
                conn.zadd(zkey, ts, ts + ':' + UUID.randomUUID().toString())
            }
            conn.expire(zkey, ttl)
        }
    }

    private RedisCommands<String, String> ensureConnection() {
        if (connector != null) {
            RedisCommands<String, String> conn = connector.call()
            this.redis = conn
            return conn
        }
        if (redis != null && client != null) return redis
        RedisClient cli = RedisClient.create(newRedisUri(redisUri))
        try {
            RedisCommands<String, String> conn = cli.connect().sync()
            this.client = cli
            this.redis = conn
            conn
        } catch (Exception e) {
            shutdownClient(cli)
            throw e
        }
    }

    private void enterDegraded(String reason) {
        long now = System.currentTimeMillis()
        boolean first = !degraded || now >= nextProbeAt
        degraded = true
        nextProbeAt = now + recoveryCooldownMs
        if (first) {
            log.error('Auth rate limiter: Redis unavailable ({}), degraded to local in-memory limiter (still enforced); next recovery probe in {}ms',
                    reason, recoveryCooldownMs)
        }
    }

    private void invalidateConnection() {
        RedisClient cli = client
        client = null
        redis = null
        shutdownClient(cli)
    }

    private static RedisURI newRedisUri(String uri) {
        RedisURI r = RedisURI.create(uri)
        if (r.timeout == null || r.timeout.isZero() || r.timeout.compareTo(COMMAND_TIMEOUT) > 0) {
            r.setTimeout(COMMAND_TIMEOUT)
        }
        if (r.connectTimeout == null || r.connectTimeout.isZero() || r.connectTimeout.compareTo(COMMAND_TIMEOUT) > 0) {
            r.setConnectTimeout(COMMAND_TIMEOUT)
        }
        r
    }

    private static void shutdownClient(RedisClient cli) {
        if (cli == null) return
        try { cli.shutdown() } catch (Exception ignored) {}
    }

    @PreDestroy
    void shutdown() {
        invalidateConnection()
    }
}
