package com.acme.shop.setting

import groovy.transform.CompileStatic
import jakarta.inject.Singleton

/**
 * 租户配额服务（v4.13 P1-9）。
 *
 * <p>提供配额查询与设置。实际限流计数由 {@link TenantQuotaFilter}
 * 在请求过滤器中用 Redis INCR 实现。
 */
@CompileStatic
@Singleton
class TenantQuotaService {

    private final TenantQuotaRepository repo

    TenantQuotaService(TenantQuotaRepository repo) {
        this.repo = repo
    }

    /** 获取配额（未设置返回 null）。 */
    TenantQuota getQuota(String tenantId, String quotaKey) {
        repo.findByKey(tenantId, quotaKey).orElse(null)
    }

    /** 设置配额。 */
    TenantQuota setQuota(String tenantId, String quotaKey, long quotaValue, int windowSeconds) {
        def existing = repo.findByKey(tenantId, quotaKey)
        TenantQuota q
        if (existing.present) {
            q = existing.get()
            q.quotaValue = quotaValue
            q.windowSeconds = windowSeconds
            q.updatedAt = java.time.Instant.now()
            repo.update(q)
        } else {
            q = new TenantQuota(tenantId: tenantId, quotaKey: quotaKey,
                    quotaValue: quotaValue, windowSeconds: windowSeconds)
            repo.save(q)
        }
        q
    }

    /** 某 key 在当前窗口是否已超限。 */
    boolean isOverQuota(String tenantId, String quotaKey, long currentCount) {
        def q = getQuota(tenantId, quotaKey)
        if (q == null) return false  // 未设置配额 = 不限
        currentCount >= q.quotaValue
    }
}
