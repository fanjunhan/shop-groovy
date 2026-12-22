package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.error.ApiException
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.OrderRepository
import com.acme.shop.setting.TenantSettingService
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.DateTimeException
import java.time.Instant

/**
 * 自动确认收货任务（v4.5 基础，v4.8 扩展租户级配置）。
 *
 * <p>全局配置（shop.order.auto-complete.*）作为默认值；
 * 租户可以在 tenant_setting 表中覆盖 auto_complete.enabled 和 auto_complete.after。
 *
 * <p>多实例并发安全：确认收货走条件 UPDATE，同一订单只有一个调用方能成功。
 * dry-run 模式只记录命中与指标，不修改订单或写审计/事件。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.order.auto-complete.enabled', value = 'true', defaultValue = 'true')
class OrderAutoCompleteJob {

    private static final log = LoggerFactory.getLogger(OrderAutoCompleteJob)

    private final OrderRepository orders
    private final OrderService orderService
    private final AuditService audit
    private final ObservabilitySupport metrics
    private final TenantSettingService settings
    private final TenantContext tenantContext
    private final long globalAfterSeconds
    private final int batchSize
    private final int tenantBatchSize
    private final boolean dryRun

    OrderAutoCompleteJob(OrderRepository orders,
                         OrderService orderService,
                         AuditService audit,
                         ObservabilitySupport metrics,
                         TenantSettingService settings,
                         TenantContext tenantContext,
                         @Nullable @Property(name = 'shop.order.auto-complete.after', defaultValue = '7d') String after,
                         @Nullable @Property(name = 'shop.order.auto-complete.batch-size', defaultValue = '100') Integer batch,
                         @Nullable @Property(name = 'shop.order.auto-complete.tenant-batch', defaultValue = '50') Integer tenantBatch,
                         @Nullable @Property(name = 'shop.order.auto-complete.dry-run', defaultValue = 'false') Boolean dryRun) {
        this.orders = orders
        this.orderService = orderService
        this.audit = audit
        this.metrics = metrics
        this.settings = settings
        this.tenantContext = tenantContext
        this.globalAfterSeconds = Math.max(0L, parseSeconds(after, 7L * 24 * 3600))
        this.batchSize = Math.max(1, batch ?: 100)
        this.tenantBatchSize = Math.max(1, tenantBatch ?: 50)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    /** 定时器入口。 */
    @Scheduled(fixedDelay = '${shop.order.auto-complete.interval:5m}', initialDelay = '5m')
    void run() { autoComplete() }

    /**
     * 主入口：遍历所有活跃租户，按各自配置扫描 FULFILLED 订单并自动确认收货。
     * 返回本次完成的订单总数。
     */
    int autoComplete() {
        List<String> tenants = orders.findTenantsWithFulfilledOrders(tenantBatchSize)
        if (tenants.isEmpty()) return 0
        int totalCompleted = 0
        for (def tenantId : tenants) {
            totalCompleted += autoCompleteForTenant(tenantId)
        }
        totalCompleted
    }

    /** 指定租户执行一次自动确认收货。 */
    int autoCompleteForTenant(String tenantId) {
        boolean enabled = settings.isAutoCompleteEnabled(tenantId, true)
        if (!enabled) {
            log.debug('auto-complete disabled for tenant={}', tenantId)
            return 0
        }
        long afterSeconds = settings.getAutoCompleteAfterSeconds(tenantId, globalAfterSeconds)
        autoCompleteForTenantBefore(tenantId, Instant.now().minusSeconds(afterSeconds))
    }

    /** 指定租户 + 指定 cutoff 执行一次。 */
    int autoCompleteForTenantBefore(String tenantId, Instant cutoff) {
        List<Order> candidates = tenantContext.runAs(tenantId) {
            orders.findFulfilledByTenantBefore(tenantId, cutoff, batchSize)
        }
        if (candidates.isEmpty()) return 0
        int completed = 0
        for (def o : candidates) {
            if (dryRun) {
                log.warn('[dry-run] would auto-complete order {} tenant={} fulfilledAt={}',
                        o.orderNo, o.tenantId, o.fulfilledAt)
                metrics.orderAutoCompleted('DRY_RUN')
                continue
            }
            try {
                tenantContext.runAs(tenantId) { orderService.confirmReceipt(tenantId, o.orderNo) }
                tenantContext.runAs(tenantId) {
                    audit.record(tenantId, 'system', 'system', 'SYSTEM', 'ORDER_COMPLETED',
                            'ORDER', o.orderNo,
                            "source=AUTO_CONFIRM; status=COMPLETED; customerId=${o.customerId}; fulfilledAt=${o.fulfilledAt}")
                }
                completed++
                metrics.orderAutoCompleted('COMPLETED')
                log.info('order {} auto-completed tenant={} fulfilledAt={}', o.orderNo, o.tenantId, o.fulfilledAt)
            } catch (ApiException e) {
                metrics.orderAutoCompleted('SKIPPED')
                log.debug('order {} skipped by auto-complete: {}', o.orderNo, e.code)
            } catch (Exception e) {
                metrics.orderAutoCompleted('FAILED')
                log.error('auto-complete failed order={} tenant={}: {}', o.orderNo, o.tenantId, e.message, e)
            }
        }
        if (completed > 0) log.info('auto-completed {} order(s) tenant={} cutoff={}', completed, tenantId, cutoff)
        completed
    }

    /**
     * 兼容原全租户扫描入口（供直接调用/测试）。
     * 使用全局配置的 afterSeconds，扫描所有租户。
     */
    int autoCompleteBefore(Instant cutoff) {
        def candidates = orders.findFulfilledBefore(cutoff, batchSize)
        if (candidates.isEmpty()) return 0
        int completed = 0
        for (var o : candidates) {
            if (dryRun) {
                log.warn('[dry-run] would auto-complete order {} tenant={} fulfilledAt={}',
                        o.orderNo, o.tenantId, o.fulfilledAt)
                metrics.orderAutoCompleted('DRY_RUN')
                continue
            }
            try {
                tenantContext.runAs(o.tenantId) { orderService.confirmReceipt(o.tenantId, o.orderNo) }
                tenantContext.runAs(o.tenantId) {
                    audit.record(o.tenantId, 'system', 'system', 'SYSTEM', 'ORDER_COMPLETED',
                            'ORDER', o.orderNo,
                            "source=AUTO_CONFIRM; status=COMPLETED; customerId=${o.customerId}; fulfilledAt=${o.fulfilledAt}")
                }
                completed++
                metrics.orderAutoCompleted('COMPLETED')
                log.info('order {} auto-completed tenant={} fulfilledAt={}', o.orderNo, o.tenantId, o.fulfilledAt)
            } catch (ApiException e) {
                metrics.orderAutoCompleted('SKIPPED')
                log.debug('order {} skipped by auto-complete: {}', o.orderNo, e.code)
            } catch (Exception e) {
                metrics.orderAutoCompleted('FAILED')
                log.error('auto-complete failed order={} tenant={}: {}', o.orderNo, o.tenantId, e.message, e)
            }
        }
        completed
    }

    long afterSeconds() { globalAfterSeconds }
    boolean isDryRun() { dryRun }

    /** 解析 s/sec/m/min/h/d/day/days 时长；缺失、非法、数值溢出或超出 Instant 范围时返回 fallback（秒）。 */
    static long parseSeconds(@Nullable String raw, long fallback) {
        if (!raw) return fallback
        def m = raw =~ /^\s*(\d+)\s*(s|sec|m|min|h|d|day|days)?\s*$/
        if (!m.matches()) return fallback
        long multiplier
        switch (m.group(2)) {
            case 's': case 'sec': multiplier = 1L; break
            case 'm': case 'min': multiplier = 60L; break
            case 'h': multiplier = 3600L; break
            case 'd': case 'day': case 'days': multiplier = 86400L; break
            default: multiplier = 60L
        }
        try {
            long n = m.group(1).toLong()
            long seconds = Math.multiplyExact(n, multiplier)
            Instant.now().minusSeconds(seconds)
            return seconds
        } catch (NumberFormatException ignored) {
            return fallback
        } catch (ArithmeticException ignored) {
            return fallback
        } catch (DateTimeException ignored) {
            return fallback
        }
    }
}
