package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.event.OrderExpired
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.outbox.OutboxAppender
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
    private final OutboxAppender outbox
    private final ObservabilitySupport metrics
    private final int graceMinutes
    private final int batchSize
    private final boolean dryRun

    OrderReconciliationJob(OrderRepository orders,
                           OrderService orderService,
                           OutboxAppender outbox,
                           ObservabilitySupport metrics,
                           @Nullable @io.micronaut.context.annotation.Property(name = 'shop.reconciliation.grace', defaultValue = '5m') String grace,
                           @Nullable @io.micronaut.context.annotation.Property(name = 'shop.reconciliation.batch-size', defaultValue = '200') Integer batch,
                           @Nullable @io.micronaut.context.annotation.Property(name = 'shop.reconciliation.dry-run', defaultValue = 'false') Boolean dryRun) {
        this.orders = orders
        this.orderService = orderService
        this.outbox = outbox
        this.metrics = metrics
        this.graceMinutes = (int) Math.max(1L, OrderService.parseMinutes(grace))
        this.batchSize = Math.max(1, batch ?: 200)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    /** 定时器入口：单独包装，避免 @Scheduled 代理吞掉 reconcile() 的返回值。 */
    @Scheduled(fixedDelay = '${shop.reconciliation.interval:60s}', initialDelay = '30s')
    void run() { reconcile() }

    int reconcile() {
        def deadline = Instant.now().minusSeconds(graceMinutes * 60L)
        def stale = orders.findStalePendingOrders(deadline, batchSize)
        if (stale.isEmpty()) return 0

        log.warn('reconciliation: {} stale PENDING_STOCK orders (deadline={}, dryRun={})',
                stale.size(), deadline, dryRun)

        int expired = 0, released = 0
        for (Order o : stale) {
            if (dryRun) {
                log.warn('[dry-run] would expire order {} tenant={} createdAt={}', o.orderNo, o.tenantId, o.createdAt)
                metrics.reconciliation('SKIPPED')
                continue
            }
            // 条件迁移：抢不到说明正常流程或对账已处理
            int moved = orders.transition(o.tenantId, o.id,
                    Order.Status.PENDING_STOCK, Order.Status.EXPIRED, 'RECONCILIATION_TIMEOUT')
            if (moved != 1) {
                metrics.reconciliation('SKIPPED')
                continue
            }
            // 恢复租户上下文，保证 release 与事件都带正确 tenant
            int n = orderService.releaseByOrder(o.tenantId, o.id, 'reconciliation')
            released += n
            outbox.append('ORDER', o.id, new OrderExpired(o.tenantId, o.orderNo, o.customerId, o.totalCents))
            expired++
            metrics.reconciliation(n > 0 ? 'RELEASED' : 'SKIPPED')
            log.info('order {} expired by reconciliation, released {} reservation(s)', o.orderNo, n)
        }
        if (expired > 0) log.warn('reconciliation expired {} orders, released {} reservations', expired, released)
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
            int moved = orders.transition(o.tenantId, o.id,
                    Order.Status.CREATED, Order.Status.CANCELLED, 'LEGACY_EXPIRED')
            if (moved == 1) {
                orderService.releaseByOrder(o.tenantId, o.id, 'legacy-reconciliation')
                log.warn('legacy order {} cancelled by reconciliation', o.orderNo)
            }
        }
        legacy.size()
    }

    int graceMinutes() { graceMinutes }
    boolean isDryRun() { dryRun }
}
