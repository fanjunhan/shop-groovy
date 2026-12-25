package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.event.OrderCancelled
import com.acme.shop.event.OrderExpired
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.payment.RefundService
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.outbox.OutboxAppender
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 订单超时清理 Job（v4.11）。
 *
 * <p>{@link OrderReconciliationJob} 只兜进程崩溃这类孤儿单；本 Job 处理<b>真实业务超时</b>：
 * <ol>
 *   <li><b>支付超时</b>：PENDING_STOCK 且 expires_at 已过 —— 用户下单后超过支付窗口未付款，
 *       预留库存应自动释放，订单置 EXPIRED。</li>
 *   <li><b>发货超时</b>：PAID 超过发货窗口仍未发货 —— 商家在 N 天内未将订单推进到 FULFILLED，
 *       自动取消订单并触发渠道全额退款（调用 {@link RefundService#refund}）。</li>
 * </ol>
 *
 * <h3>安全性</h3>
 * 多实例并发安全策略：
 * <ul>
 *   <li>支付超时：单笔经 {@link OrderService#expirePendingOrder} 在同一事务内完成
 *       {@code transition(PENDING_STOCK → EXPIRED)} + 释放库存 + outbox，失败整体回滚下轮重试；</li>
 *   <li>发货超时：先调 {@link RefundService#refund}（内部条件迁移推进 REFUNDED），成功后写事件；
 *       退款失败的订单保持 PAID，下一轮扫描自动重试。</li>
 * </ul>
 *
 * <h3>配置</h3>
 * <table>
 *   <tr><td>{@code shop.order.payment-timeout-enabled}</td><td>{@code true}</td><td>是否启用支付超时清理</td></tr>
 *   <tr><td>{@code shop.order.payment-timeout-batch}</td><td>{@code 200}</td><td>每轮最多清理的 PENDING_STOCK 订单数</td></tr>
 *   <tr><td>{@code shop.order.ship-timeout-enabled}</td><td>{@code true}</td><td>是否启用发货超时清理</td></tr>
 *   <tr><td>{@code shop.order.ship-timeout}</td><td>{@code 7d}</td><td>PAID 订单超过此时长未发货则自动取消退款</td></tr>
 *   <tr><td>{@code shop.order.ship-timeout-batch}</td><td>{@code 50}</td><td>每轮最多清理的 PAID 订单数（退款涉及渠道调用，批量要小）</td></tr>
 *   <tr><td>{@code shop.order.timeout-dry-run}</td><td>{@code false}</td><td>只记录命中，不执行迁移/退款</td></tr>
 * </table>
 */
@CompileStatic
@Singleton
class OrderTimeoutJob {

    private static final log = LoggerFactory.getLogger(OrderTimeoutJob)

    private final OrderRepository orders
    private final OrderService orderService
    private final RefundService refundService
    private final OutboxAppender outbox
    private final ObservabilitySupport metrics

    private final boolean paymentTimeoutEnabled
    private final int paymentBatchSize
    private final boolean shipTimeoutEnabled
    private final long shipTimeoutSeconds
    private final int shipBatchSize
    private final boolean dryRun

    OrderTimeoutJob(OrderRepository orders,
                    OrderService orderService,
                    RefundService refundService,
                    OutboxAppender outbox,
                    ObservabilitySupport metrics,
                    @Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.payment-timeout-enabled', defaultValue = 'true') Boolean paymentEnabled,
                    @Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.payment-timeout-batch', defaultValue = '200') Integer paymentBatch,
                    @Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.ship-timeout-enabled', defaultValue = 'true') Boolean shipEnabled,
                    @Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.ship-timeout', defaultValue = '7d') String shipTimeout,
                    @Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.ship-timeout-batch', defaultValue = '50') Integer shipBatch,
                    @Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.timeout-dry-run', defaultValue = 'false') Boolean dryRun) {
        this.orders = orders
        this.orderService = orderService
        this.refundService = refundService
        this.outbox = outbox
        this.metrics = metrics
        this.paymentTimeoutEnabled = Boolean.TRUE.equals(paymentEnabled)
        this.paymentBatchSize = Math.max(1, paymentBatch ?: 200)
        this.shipTimeoutEnabled = Boolean.TRUE.equals(shipEnabled)
        // parseSeconds 是 (String, long) 两参数签名：shipTimeout 在某些环境下 @Property defaultValue 不生效会是 null，
        // 必须传 fallback（7d），否则 MissingMethodException 让整个 bean 实例化失败
        this.shipTimeoutSeconds = Math.max(60L, OrderAutoCompleteJob.parseSeconds(shipTimeout, 7L * 24 * 3600))
        this.shipBatchSize = Math.max(1, shipBatch ?: 50)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    /** 定时器入口：每 60 秒执行一次（与 OrderReconciliationJob 同节奏）。 */
    @Scheduled(fixedDelay = '${shop.order.timeout-interval:60s}', initialDelay = '30s')
    void run() {
        runPaymentTimeout()
        runShipTimeout()
    }

    // ============== 支付超时：PENDING_STOCK 超过 expiresAt ==============

    int runPaymentTimeout() {
        if (!paymentTimeoutEnabled) return 0
        Instant now = Instant.now()
        def stale = orders.findExpiredPendingOrders(now, paymentBatchSize)
        if (stale.isEmpty()) return 0

        log.warn('order-timeout: {} PENDING_STOCK orders past expiresAt (dryRun={})', stale.size(), dryRun)
        int expired = 0
        for (Order o : stale) {
            if (dryRun) {
                log.warn('[dry-run] payment-timeout would expire {} tenant={} expiresAt={}',
                        o.orderNo, o.tenantId, o.expiresAt)
                metrics.reconciliation('PAY_TIMEOUT_DRY')
                continue
            }
            try {
                // 必须经由外部 bean orderService 调用（避免 this 自调用绕过 Micronaut 事务代理）
                boolean done = orderService.expirePendingOrder(o.tenantId, o.id, o.orderNo, o.customerId, o.totalCents)
                if (!done) {
                    metrics.reconciliation('PAY_TIMEOUT_SKIP')
                    continue
                }
                expired++
                metrics.reconciliation('PAY_TIMEOUT_EXPIRED')
                log.info('order {} expired by payment-timeout', o.orderNo)
            } catch (Exception e) {
                // 事务已回滚：订单仍是 PENDING_STOCK、库存未动，下一轮自动重试；不中断本批其它订单
                log.error('payment-timeout failed for order {} (rolled back, will retry): {}', o.orderNo, e.message, e)
                metrics.reconciliation('PAY_TIMEOUT_FAIL')
            }
        }
        if (expired > 0) log.warn('payment-timeout expired {} orders', expired)
        expired
    }

    // ============== 发货超时：PAID 超过发货窗口 ==============

    int runShipTimeout() {
        if (!shipTimeoutEnabled) return 0
        Instant deadline = Instant.now().minusSeconds(shipTimeoutSeconds)
        def stale = orders.findStalePaidOrders(deadline, shipBatchSize)
        if (stale.isEmpty()) return 0

        log.warn('order-timeout: {} PAID orders past ship-window ({}s, dryRun={})',
                stale.size(), shipTimeoutSeconds, dryRun)
        int cancelled = 0
        for (Order o : stale) {
            if (dryRun) {
                log.warn('[dry-run] ship-timeout would cancel {} tenant={} created={}',
                        o.orderNo, o.tenantId, o.createdAt)
                metrics.reconciliation('SHIP_TIMEOUT_DRY')
                continue
            }
            // 先调用退款（订单此时仍是 PAID，refund() 前置检查能通过）。
            // refund() 内部会推进 PAID→REFUNDING→REFUNDED 并回补库存。
            // 退款成功后订单已是 REFUNDED，不需要再手动置 CANCELLED。
            // 退款失败时订单仍为 PAID，下一轮 Job 会再次扫描重试。
            try {
                refundService.refund(o.tenantId, o.orderNo, 'SHIP_TIMEOUT_AUTO')
            } catch (Exception e) {
                // 退款失败：订单仍为 PAID，下一轮 Job 会再次扫描。
                log.error('ship-timeout: refund failed for order {}, will retry next round: {}',
                        o.orderNo, e.message)
                metrics.reconciliation('SHIP_TIMEOUT_REFUND_FAIL')
                continue
            }
            metrics.reconciliation('SHIP_TIMEOUT_REFUNDED')
            try {
                // 退款成功后才发 cancelled 事件（下游据此判断取消+退款已完成）
                outbox.append('ORDER', o.id, new OrderCancelled(o.tenantId, o.orderNo, o.customerId, 'SHIP_TIMEOUT'))
            } catch (Exception e) {
                // 退款已成功，此处失败绝不能再误报「退款失败」诱导人工重复退款
                log.error('ship-timeout: refund SUCCEEDED but OrderCancelled outbox append failed for {}: {}',
                        o.orderNo, e.message, e)
                metrics.reconciliation('SHIP_TIMEOUT_EVENT_FAIL')
                continue
            }
            cancelled++
            log.info('order {} cancelled by ship-timeout, refund succeeded', o.orderNo)
        }
        if (cancelled > 0) log.warn('ship-timeout cancelled {} orders', cancelled)
        cancelled
    }
}
