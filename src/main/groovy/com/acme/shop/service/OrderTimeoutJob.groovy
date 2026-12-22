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
 * 两处条件 UPDATE 保证多实例并发不重复：
 * <ul>
 *   <li>{@code transition(PENDING_STOCK → EXPIRED / CANCELLED)} 返回 0 → 别人已处理，跳过；</li>
 *   <li>{@code transition(PAID → CANCELLED)} 同理，抢到才能进入退款逻辑。</li>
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
        this.shipTimeoutSeconds = Math.max(60L, OrderAutoCompleteJob.parseSeconds(shipTimeout))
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
            int moved = orders.transition(o.tenantId, o.id,
                    Order.Status.PENDING_STOCK, Order.Status.EXPIRED, 'PAYMENT_TIMEOUT')
            if (moved != 1) {
                metrics.reconciliation('PAY_TIMEOUT_SKIP')
                continue
            }
            int n = orderService.releaseByOrder(o.tenantId, o.id, 'payment-timeout')
            outbox.append('ORDER', o.id, new OrderExpired(o.tenantId, o.orderNo, o.customerId, o.totalCents))
            expired++
            metrics.reconciliation('PAY_TIMEOUT_EXPIRED')
            log.info('order {} expired by payment-timeout, released {} reservation(s)', o.orderNo, n)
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
            // 先抢状态迁移，避免与正常发货/用户取消并发
            int moved = orders.transition(o.tenantId, o.id,
                    Order.Status.PAID, Order.Status.CANCELLED, 'SHIP_TIMEOUT')
            if (moved != 1) {
                metrics.reconciliation('SHIP_TIMEOUT_SKIP')
                continue
            }
            try {
                // 触发渠道全额退款（RefundService.refund 会推进 PAID→REFUNDING→REFUNDED
                // 并回补库存；但订单状态已被上面的 transition 改成 CANCELLED，这里需要
                // 注意 RefundService 内部 settleRefund 尝试把订单从 REFUNDING→REFUNDED 时
                // 会因为订单已是 CANCELLED 而竞争失败——这是安全的，最终订单停在 CANCELLED
                // 退款异步收敛靠 RefundReconciliationJob 继续推进）
                refundService.refund(o.tenantId, o.orderNo, 'SHIP_TIMEOUT_AUTO')
                metrics.reconciliation('SHIP_TIMEOUT_REFUNDING')
            } catch (Exception e) {
                // 退款调用失败不回滚订单取消——订单已 CANCELLED，退款会被
                // RefundReconciliationJob 扫到重试。这里只记日志和 outbox
                log.error('ship-timeout: refund failed for cancelled order {}, will retry via reconciliation: {}',
                        o.orderNo, e.message)
                metrics.reconciliation('SHIP_TIMEOUT_REFUND_FAIL')
            }
            outbox.append('ORDER', o.id, new OrderCancelled(o.tenantId, o.orderNo, o.customerId, 'SHIP_TIMEOUT'))
            cancelled++
        }
        if (cancelled > 0) log.warn('ship-timeout cancelled {} orders', cancelled)
        cancelled
    }
}
