package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.OrderRepository
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 对账任务（修复项 3 的收敛端）：扫「卡在 PENDING_STOCK 超过宽限期」的订单，
 * 按 stock_reservation 精确反向释放库存，并把订单置 EXPIRED + 写 order.expired 事件。
 *
 * <p>它兜住的是<b>进程崩溃</b>这类无法在本地补偿的故障：下单线程在「扣完库存」与
 * 「订单落库/提交」之间被 kill，事务回滚救不了库外副作用，只有外部扫描能发现。
 *
 * <p>安全性靠三处条件更新，任何并发都不会重复释放：
 * <ul>
 *   <li>{@code transition(PENDING_STOCK → EXPIRED)} 返回 0 → 别人已处理，跳过；</li>
 *   <li>{@code markReleased(id)} 返回 1 → 才允许 inventory.release；</li>
 *   <li>bucketIndex &lt; 0 的预留从未真正扣减，直接跳过，避免反向超卖。</li>
 * </ul>
 *
 * <p>dry-run 模式（shop.reconciliation.dry-run=true）只记录不放行，用于上线前观察
 * 到底有多少订单会命中、阈值是否合理，避免上线第一天就误放回真实库存。
 */
@CompileStatic
@Singleton
class OrderReconciliationJob {

    private static final log = LoggerFactory.getLogger(OrderReconciliationJob)

    private final OrderRepository orders
    private final OrderService orderService
    private final ObservabilitySupport metrics
    private final int graceSeconds
    private final int batchSize
    private final boolean dryRun

    OrderReconciliationJob(OrderRepository orders,
                           OrderService orderService,
                           ObservabilitySupport metrics,
                           @Nullable @io.micronaut.context.annotation.Property(name = 'shop.reconciliation.grace', defaultValue = '5m') String grace,
                           @Nullable @io.micronaut.context.annotation.Property(name = 'shop.reconciliation.batch-size', defaultValue = '200') Integer batch,
                           @Nullable @io.micronaut.context.annotation.Property(name = 'shop.reconciliation.dry-run', defaultValue = 'false') Boolean dryRun) {
        this.orders = orders
        this.orderService = orderService
        this.metrics = metrics
        this.graceSeconds = (int) Math.max(1L, OrderService.parseSeconds(grace, 300L))
        this.batchSize = Math.max(1, batch ?: 200)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    /** 定时器入口：单独包装，避免 @Scheduled 代理吞掉 reconcile() 的返回值。 */
    @Scheduled(fixedDelay = '${shop.reconciliation.interval:60s}', initialDelay = '30s')
    void run() { reconcile() }

    int reconcile() {
        def deadline = Instant.now().minusSeconds(graceSeconds)
        def stale = orders.findStalePendingOrders(deadline, batchSize)
        if (stale.isEmpty()) return 0

        log.warn('reconciliation: {} stale PENDING_STOCK orders (deadline={}, dryRun={})',
                stale.size(), deadline, dryRun)

        int expired = 0
        for (Order o : stale) {
            if (dryRun) {
                log.warn('[dry-run] would expire order {} tenant={} createdAt={}', o.orderNo, o.tenantId, o.createdAt)
                metrics.reconciliation('SKIPPED')
                continue
            }
            // 复用 OrderService 的事务方法：条件迁移 + 释放库存 + 事件同事务，
            // 任一步失败整体回滚，不会出现「状态已 EXPIRED 但库存永久泄漏」。
            boolean done = orderService.expirePendingOrder(o.tenantId, o.id, o.orderNo, o.customerId,
                    o.totalCents, 'RECONCILIATION_TIMEOUT')
            if (!done) {
                metrics.reconciliation('SKIPPED')
                continue
            }
            expired++
            metrics.reconciliation('RELEASED')
            log.info('order {} expired by reconciliation', o.orderNo)
        }
        if (expired > 0) log.warn('reconciliation expired {} orders', expired)
        expired
    }

    /** 兼容 v3 遗留的 CREATED 状态订单（存量数据收敛，跑一段时间后可删除）。 */
    @Scheduled(fixedDelay = '5m', initialDelay = '2m')
    int reconcileLegacy() {
        def legacy = orders.findExpiredCreatedOrders(Instant.now(), batchSize)
        for (Order o : legacy) {
            if (dryRun) {
                log.warn('[dry-run] would cancel legacy CREATED order {}', o.orderNo)
                continue
            }
            if (orderService.expireLegacyCreatedOrder(o.tenantId, o.id)) {
                log.warn('legacy order {} cancelled by reconciliation', o.orderNo)
            }
        }
        legacy.size()
    }

    int graceMinutes() { (int) Math.max(1L, Math.floorDiv(graceSeconds, 60L)) }
    boolean isDryRun() { dryRun }
}
