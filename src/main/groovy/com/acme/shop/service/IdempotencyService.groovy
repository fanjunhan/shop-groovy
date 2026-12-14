package com.acme.shop.service

import com.acme.shop.observability.ObservabilitySupport
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory

import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * 幂等守卫（修复项 1）。
 *
 * <p><b>问题</b>：v3 的做法是先 {@code findByTenantIdAndIdempotencyKey} 查一次，没有才继续下单。
 * 这是典型 check-then-act：两个同 key 的并发请求会同时读到「不存在」，各自扣一次库存，
 * 唯一索引只在最后 INSERT 时才报错 —— 此时库存已经被扣了两份，靠回滚兜底极不可靠。
 *
 * <p><b>做法</b>：把幂等键提前「抢占」—— 用条件写（DynamoDB 走
 * {@code attribute_not_exists(pk)}，关系库走唯一索引 + 保存点）先插一行 IN_PROGRESS。
 * 只有抢占成功的一方才被允许执行业务，其余请求转为回放或 409。
 *
 * <p>三态语义：
 * <ul>
 *   <li>{@code IN_PROGRESS} 且租约未过期 → 409（客户端可重试，不要换新 key）；</li>
 *   <li>{@code IN_PROGRESS} 但租约已过期 → 认为原执行者已崩溃，CAS 接管；</li>
 *   <li>{@code COMPLETED} → 回放首次响应体（202 + 原 orderNo）；</li>
 *   <li>{@code FAILED} → 允许原 key 重试（CAS 抢回 IN_PROGRESS）。</li>
 * </ul>
 * 接管与完结都用「带 ownerToken 的条件更新」，两个并发接管者只会有一个成功。
 */
@CompileStatic
@Singleton
class IdempotencyService {

    /** 一个后端实现：DynamoDB（生产，跨实例抢占）或关系库（本地/测试/无 AWS 环境）。 */
    interface Store {
        /** @return true 表示本次调用抢占成功；owner 由调用方生成并落库，便于后续 CAS */
        boolean tryAcquire(String pk, String requestHash, String owner, long leaseUntil, long expiresAt)

        @Nullable IdemRecord load(String pk)

        /** 租约过期接管：仅当旧 owner 仍持有时，把 owner 换成新 owner 并续租 */
        boolean takeoverIfOwner(String pk, String oldOwner, String newOwner, long leaseUntil)

        /** 仅当 owner 仍持有租约时才改写，返回是否成功 */
        boolean completeIfOwner(String pk, String owner, String status, @Nullable String responseJson, @Nullable Integer responseStatus)

        /** 仅当租约属于给定 owner 时才续租，用于长事务防被误判为崩溃 */
        boolean renewIfOwner(String pk, String owner, long leaseUntil)

        /** 后台兜底：把租约过期的 IN_PROGRESS 记录置为 FAILED，允许重试 */
        int expireLeases(long now)
    }

    static final class IdemRecord {
        String pk
        String status
        String requestHash
        String ownerToken
        String responseJson
        Integer responseStatus
        long leaseUntil
    }

    /** 抢占结果。 */
    static final class Claim {
        final boolean acquired
        final String owner
        final int replayStatus
        final String replayBody
        final String errorCode      // KEY_REUSED / IN_PROGRESS
        final String orderNo

        private Claim(boolean acquired, String owner, int replayStatus, String replayBody, String errorCode, String orderNo) {
            this.acquired = acquired
            this.owner = owner
            this.replayStatus = replayStatus
            this.replayBody = replayBody
            this.errorCode = errorCode
            this.orderNo = orderNo
        }

        static Claim acquired(String owner) { new Claim(true, owner, 0, null, null, null) }
        static Claim replay(int status, String body) {
            // errorCode 复用为回放标记：null 表示正常 202 回放，'CART_EMPTY' 表示业务空结果回放
            String mark = (status == 400) ? 'CART_EMPTY' : null
            new Claim(false, null, status, body, mark, null)
        }
        static Claim inProgress() { new Claim(false, null, 409, null, 'IN_PROGRESS', null) }
        static Claim reused() { new Claim(false, null, 422, null, 'KEY_REUSED', null) }
    }

    private static final int LEASE_SECONDS = 60
    private static final int TTL_SECONDS = 24 * 3600
    private static final log = LoggerFactory.getLogger(IdempotencyService)

    private final Store store
    private final ObservabilitySupport metrics

    IdempotencyService(Store store, ObservabilitySupport metrics) {
        this.store = store
        this.metrics = metrics
    }

    static String pkOf(String tenantId, String clientKey) { "IDEM#${tenantId}#${clientKey}" }

    /** 业务入口：抢占失败时按 claim 的语义直接返回，<b>不得</b>继续执行下单。 */
    Claim claim(String tenantId, String clientKey, String requestHash) {
        def pk = pkOf(tenantId, clientKey)
        def now = Instant.now().epochSecond
        def owner = UUID.randomUUID().toString()

        if (store.tryAcquire(pk, requestHash, owner, now + LEASE_SECONDS, now + TTL_SECONDS)) {
            metrics.idempotency('ACQUIRED')
            log.debug('idempotency acquired pk={}', pk)
            return Claim.acquired(owner)
        }
        def outcome = resolve(pk, requestHash, now)
        metrics.idempotency(outcome.errorCode ?: 'REPLAY')
        outcome
    }

    private Claim resolve(String pk, String hash, long now) {
        def cur = store.load(pk)
        if (cur == null) {
            // TTL 刚好清理掉的窄窗口：重试一次抢占，失败就按进行中处理
            def retryOwner = UUID.randomUUID().toString()
            if (store.tryAcquire(pk, hash, retryOwner, now + LEASE_SECONDS, now + TTL_SECONDS)) {
                metrics.idempotency('ACQUIRED')
                return Claim.acquired(retryOwner)
            }
            return Claim.inProgress()
        }
        if (hash && cur.requestHash && cur.requestHash != hash) {
            log.warn('idempotency key reused with different payload pk={}', pk)
            return Claim.reused()          // 同一个 key 被复用到不同请求体，属于客户端 bug
        }
        switch (cur.status) {
            case 'COMPLETED':
                return Claim.replay(cur.responseStatus ?: 202, cur.responseJson)
            case 'IN_PROGRESS':
                if (cur.leaseUntil > now) return Claim.inProgress()
                return takeOver(cur, now) ?: Claim.inProgress()
            default:                       // FAILED：原执行失败，允许重试
                return takeOver(cur, now) ?: Claim.inProgress()
        }
    }

    private Claim takeOver(IdemRecord stale, long now) {
        // 用 stale.ownerToken 作为 CAS 条件：只有仍持有旧租约的记录才会被接管
        def newOwner = UUID.randomUUID().toString()
        if (!store.takeoverIfOwner(stale.pk, stale.ownerToken, newOwner, now + LEASE_SECONDS)) {
            return null
        }
        log.warn('idempotency lease expired, taken over pk={}', stale.pk)
        Claim.acquired(newOwner)
    }

    /** 完结：只有抢占者本人能写，防止被接管的旧执行者覆盖新结果。 */
    void complete(String pk, String owner, int status, String bodyJson) {
        if (!store.completeIfOwner(pk, owner, 'COMPLETED', bodyJson, status)) {
            log.warn('complete rejected (not owner or already finished) pk={}', pk)
        }
    }

    /** 业务失败：置 FAILED 并释放租约，客户端可用原 key 重试。 */
    void fail(String pk, String owner) {
        if (!store.completeIfOwner(pk, owner, 'FAILED', null, null)) {
            log.warn('fail rejected (not owner) pk={}', pk)
        }
    }

    /**
     * 长事务续租。业务段预计超过 lease 时调用，避免被误判为崩溃而遭接管。
     * @return false 表示租约已被接管/完结，调用方应中止业务
     */
    boolean renew(String pk, String owner) {
        store.renewIfOwner(pk, owner, Instant.now().epochSecond + LEASE_SECONDS)
    }

    /** 兜底扫描：租约过期的 IN_PROGRESS 置 FAILED。多实例下重复执行无副作用。 */
    int sweepExpired() {
        int n = store.expireLeases(Instant.now().epochSecond)
        if (n > 0) log.warn('idempotency swept {} stale IN_PROGRESS records', n)
        n
    }

    static long ttlSeconds() { TTL_SECONDS }

    /** 解析 TTL 配置，非法值回退 24h。 */
    static int parseTtlSeconds(@Nullable String v) {
        if (!v) return TTL_SECONDS
        try {
            def m = v =~ /^\s*(\d+)\s*(s|sec|m|min|h)?\s*$/
            if (!m.matches()) return TTL_SECONDS
            long n = m.group(1).toLong()
            switch (m.group(2)) {
                case 'h': return (int) Math.min(n * 3600, 7L * 24 * 3600)
                case 's': case 'sec': return (int) n
                default: return (int) Math.min(n * 60, 7L * 24 * 3600)
            }
        } catch (DateTimeParseException | NumberFormatException ignored) {
            return TTL_SECONDS
        }
    }
}
