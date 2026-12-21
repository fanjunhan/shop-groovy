package com.acme.shop.service

import com.acme.shop.error.ApiException
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.OrderRepository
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
 * 自动确认收货任务（v4.5）：扫描发货超过配置时长的 FULFILLED 订单，
 * 调用 {@link OrderService#confirmReceipt} 条件迁移为 COMPLETED，写 order.completed outbox 事件，
 * 并以 SYSTEM 身份记录 ORDER_COMPLETED 审计日志。
 *
 * <p>多实例并发安全：确认收货走条件 UPDATE，同一订单只有一个调用方能成功；
 * 与用户手动确认竞争失败时捕获业务冲突并跳过，不中断后续订单处理。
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
    private final long afterSeconds
    private final int batchSize
    private final boolean dryRun

    OrderAutoCompleteJob(OrderRepository orders,
                         OrderService orderService,
                         AuditService audit,
                         ObservabilitySupport metrics,
                         @Nullable @Property(name = 'shop.order.auto-complete.after', defaultValue = '7d') String after,
                         @Nullable @Property(name = 'shop.order.auto-complete.batch-size', defaultValue = '100') Integer batch,
                         @Nullable @Property(name = 'shop.order.auto-complete.dry-run', defaultValue = 'false') Boolean dryRun) {
        this.orders = orders
        this.orderService = orderService
        this.audit = audit
        this.metrics = metrics
        this.afterSeconds = Math.max(0L, parseSeconds(after, 7L * 24 * 3600))
        this.batchSize = Math.max(1, batch ?: 100)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    /** 定时器入口：单独包装，避免 @Scheduled 代理吞掉 autoComplete() 的返回值。 */
    @Scheduled(fixedDelay = '${shop.order.auto-complete.interval:5m}', initialDelay = '5m')
    void run() { autoComplete() }

    /** 按配置的发货后时长扫描并自动确认收货，返回本次成功完成的订单数。 */
    int autoComplete() {
        autoCompleteBefore(Instant.now().minusSeconds(afterSeconds))
    }

    /** 指定截止时刻执行一次自动确认收货（便于运维手动触发与测试）。 */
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
                orderService.confirmReceipt(o.tenantId, o.orderNo)
                audit.record(o.tenantId, 'system', 'system', 'SYSTEM', 'ORDER_COMPLETED', 'ORDER', o.orderNo,
                        "source=AUTO_CONFIRM; status=COMPLETED; customerId=${o.customerId}; fulfilledAt=${o.fulfilledAt}")
                completed++
                metrics.orderAutoCompleted('COMPLETED')
                log.info('order {} auto-completed tenant={} fulfilledAt={}', o.orderNo, o.tenantId, o.fulfilledAt)
            } catch (ApiException e) {
                // 用户已确认、其他实例已处理或状态已变化：条件迁移失败，跳过该订单
                metrics.orderAutoCompleted('SKIPPED')
                log.debug('order {} skipped by auto-complete: {}', o.orderNo, e.code)
            } catch (Exception e) {
                metrics.orderAutoCompleted('FAILED')
                log.error('auto-complete failed order={} tenant={}: {}', o.orderNo, o.tenantId, e.message, e)
            }
        }
        if (completed > 0) log.info('auto-completed {} order(s), cutoff={}', completed, cutoff)
        completed
    }

    long afterSeconds() { afterSeconds }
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
