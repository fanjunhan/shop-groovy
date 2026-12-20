package com.acme.shop.payment

import com.acme.shop.domain.Order
import com.acme.shop.dto.RefundView
import com.acme.shop.error.ApiException
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.RefundRequest
import com.acme.shop.payment.channel.RefundResult
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.InventoryService
import com.acme.shop.service.StockReservationSupport
import com.acme.shop.service.outbox.OutboxAppender
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.transaction.TransactionOperations
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.UUID

/**
 * 退款门面（订单全额退款 v1，含超时 PENDING 退款收敛）。
 *
 * <h3>状态机与并发</h3>
 * <ol>
 *   <li>事务 A：订单 PAID→REFUNDING 条件迁移是唯一抢占点；成功后落 PENDING 退款单 +
 *       REFUND_REQUESTED 台账。</li>
 *   <li>事务外：调渠道退款（慢、可能失败，不占数据库连接）。</li>
 *   <li>事务 B：渠道成功 → 退款单 SUCCEEDED、订单 REFUNDED、库存回补、REFUNDED 台账、
 *       outbox 写 refund.succeeded；渠道失败 → 退款单 FAILED、订单回滚 PAID、写 refund.failed。</li>
 * </ol>
 *
 * <p>幂等：订单已 REFUNDED 时重复退款直接返回最近成功的退款单；REFUNDING 中返回 409。
 * 渠道退款按 refundNo 幂等，重试不会重复退款。
 *
 * <p>异常收敛：若事务 B 失败或进程在事务 A 与 B 之间崩溃，退款单会停在 PENDING、订单停在
 * REFUNDING；{@link RefundReconciliationJob} 会定时调用 {@link #recoverPending(Instant, int)}，
 * 按同一 refundNo 幂等重试渠道并按相同事务 B 逻辑收尾。
 */
@CompileStatic
@Singleton
class RefundService {

    private static final log = LoggerFactory.getLogger(RefundService)
    private static final int MAX_REASON_LENGTH = 200

    private final RefundRepository refunds
    private final OrderRepository orders
    private final PaymentRepository payments
    private final PaymentLedgerRepository ledger
    private final ChannelRouter router
    private final StockReservationSupport stockSupport
    private final InventoryService inventory
    private final OutboxAppender outbox
    private final TransactionOperations transactionOperations
    private final int rawPayloadMax

    RefundService(RefundRepository refunds,
                  OrderRepository orders,
                  PaymentRepository payments,
                  PaymentLedgerRepository ledger,
                  ChannelRouter router,
                  StockReservationSupport stockSupport,
                  InventoryService inventory,
                  OutboxAppender outbox,
                  TransactionOperations transactionOperations,
                  @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.payment.raw-payload-max', defaultValue = '2000') int rawPayloadMax) {
        this.refunds = refunds
        this.orders = orders
        this.payments = payments
        this.ledger = ledger
        this.router = router
        this.stockSupport = stockSupport
        this.inventory = inventory
        this.outbox = outbox
        this.transactionOperations = transactionOperations
        this.rawPayloadMax = Math.max(1, rawPayloadMax)
    }

    /** 对订单发起全额退款（幂等：已退款返回最近成功退款单）。 */
    @Timed('refund.create')
    RefundView refund(String tenantId, String orderNo, String reason) {
        Order order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        String why = reason?.trim() ? reason.trim() : 'USER_REFUND'
        if (why.length() > MAX_REASON_LENGTH) {
            throw new ApiException.BadRequest("退款原因不能超过 ${MAX_REASON_LENGTH} 个字符", 'REFUND_REASON_TOO_LONG')
        }
        if (order.status == Order.Status.REFUNDED) {
            return latestSucceeded(tenantId, order)
        }
        if (order.status == Order.Status.REFUNDING) {
            throw new ApiException.Conflict("订单 $orderNo 正在退款处理中", 'REFUND_IN_PROGRESS')
        }
        if (order.status != Order.Status.PAID) {
            throw new ApiException.Conflict("订单 $orderNo 状态 ${order.status} 不可退款", 'ORDER_STATE_INVALID')
        }
        Payment paid = payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id)
                .find { it.status == Payment.Status.PAID }
        if (paid == null) {
            throw new ApiException.Conflict("订单 $orderNo 未找到已支付的支付单，无法退款", 'PAID_PAYMENT_NOT_FOUND')
        }
        String finalReason = why
        final Refund[] createdRef = new Refund[1]
        boolean claimed = transactionOperations.executeWrite { status ->
            if (orders.transition(tenantId, order.id, Order.Status.PAID, Order.Status.REFUNDING, null) != 1) {
                return false
            }
            Refund r = refunds.save(new Refund(
                    tenantId: tenantId, refundNo: generateRefundNo(), orderId: order.id, orderNo: order.orderNo,
                    paymentId: paid.id, payNo: paid.payNo, customerId: order.customerId,
                    amountCents: paid.payAmountCents, currency: paid.currency, channel: paid.channel,
                    status: Refund.Status.PENDING, reason: finalReason))
            ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                    PaymentLedger.Action.REFUND_REQUESTED, r.amountCents, r.currency,
                    paid.channel, paid.channelTradeNo, 'REFUND', finalReason))
            createdRef[0] = r
            true
        }
        if (!claimed) {
            Order cur = orders.findById(order.id).orElse(order)
            if (cur.status == Order.Status.REFUNDED) {
                return latestSucceeded(tenantId, cur)
            }
            throw new ApiException.Conflict("订单 $orderNo 正在退款处理中或状态已变化", 'REFUND_IN_PROGRESS')
        }

        Refund created = createdRef[0]
        ChannelOutcome outcome = invokeChannel(created, paid)
        settleRefund(created, paid, outcome)
        Refund finalR = refunds.findById(created.id).orElse(created)
        log.info('refund finished tenant={} orderNo={} refundNo={} status={}',
                tenantId, orderNo, finalR.refundNo, finalR.status)
        RefundView.of(finalR)
    }

    /**
     * 补偿入口：扫描创建时间早于 cutoff 的 PENDING 退款单，按同一 refundNo 幂等重试渠道并落终态。
     * 多实例并发执行由退款单条件 UPDATE 与渠道幂等共同兜底；单条失败不影响其余记录。
     */
    int recoverPending(Instant cutoff, int batchSize = 100) {
        List<Refund> pending = refunds.findPendingCreatedBefore(cutoff, Math.max(1, batchSize))
        if (pending.isEmpty()) return 0
        log.warn('refund recovery scanning {} PENDING refund(s) older than {}', pending.size(), cutoff)
        int settled = 0
        for (Refund r : pending) {
            try {
                Payment paid = payments.findById(r.paymentId).orElse(null)
                if (paid == null) {
                    log.error('refund recovery: payment missing refundNo={} paymentId={}', r.refundNo, r.paymentId)
                    continue
                }
                ChannelOutcome outcome = invokeChannel(r, paid)
                settleRefund(r, paid, outcome)
                Refund after = refunds.findById(r.id).orElse(r)
                if (after.status != Refund.Status.PENDING) {
                    settled++
                    log.warn('refund recovered refundNo={} orderNo={} status={}',
                            after.refundNo, after.orderNo, after.status)
                }
            } catch (Exception e) {
                // 单条失败不能中断整批，留给下一轮继续收敛
                log.error('refund recovery failed refundNo={}: {}', r.refundNo, e.message, e)
            }
        }
        settled
    }

    List<RefundView> listByOrder(String tenantId, String orderNo) {
        refunds.findByTenantIdAndOrderNoOrderByIdDesc(tenantId, orderNo).collect { RefundView.of(it) }
    }

    /** 事务外调用渠道退款；异常收敛为 error 字段，不向上抛（由事务 B 落 FAILED 并回滚订单）。 */
    private ChannelOutcome invokeChannel(Refund refund, Payment paid) {
        try {
            RefundResult result = router.route(refund.channel).refund(new RefundRequest(
                    tenantId: refund.tenantId, refundNo: refund.refundNo, payNo: refund.payNo,
                    orderNo: refund.orderNo, channelTradeNo: paid?.channelTradeNo,
                    amountCents: refund.amountCents, currency: refund.currency, reason: refund.reason))
            new ChannelOutcome(result, null)
        } catch (Exception e) {
            String msg = e.message ?: e.class.simpleName
            log.error('channel refund exception tenant={} refundNo={} orderNo={}: {}',
                    refund.tenantId, refund.refundNo, refund.orderNo, msg)
            new ChannelOutcome(null, msg)
        }
    }

    /**
     * 事务 B：根据渠道结果落退款单终态、订单状态、库存回补、台账与 outbox。
     * 条件 UPDATE 保证同一退款单只会被收尾一次（正常流程与补偿任务复用同一逻辑）。
     */
    private void settleRefund(Refund refund, Payment paid, ChannelOutcome outcome) {
        final String tenantId = refund.tenantId
        final Long orderId = refund.orderId
        final Long refundId = refund.id
        final RefundResult result = outcome.result
        final boolean ok = result != null && result.isSucceeded()
        final String channelRefundNo = result?.channelRefundNo
        final String failure = outcome.error ?: (result?.message ?: 'REFUND_FAILED')
        final String raw = PaymentLedger.truncate(result?.rawResponse, rawPayloadMax)

        transactionOperations.executeWrite { status ->
            Refund cur = refunds.findById(refundId).orElse(null)
            if (cur == null || cur.status != Refund.Status.PENDING) {
                return false
            }
            if (ok) {
                if (refunds.markSucceeded(tenantId, cur.id, channelRefundNo, Instant.now()) != 1) {
                    return false
                }
                orders.transition(tenantId, orderId, Order.Status.REFUNDING, Order.Status.REFUNDED, null)
                stockSupport.restockByOrder(tenantId, orderId, inventory, 'refund')
                ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                        PaymentLedger.Action.REFUNDED, cur.amountCents, cur.currency,
                        paid.channel, channelRefundNo, 'REFUND', raw))
                outbox.append('ORDER', orderId, new RefundSucceeded(tenantId, cur.refundNo, cur.orderNo,
                        cur.payNo, cur.customerId, cur.amountCents, cur.currency, cur.channel,
                        channelRefundNo, cur.reason))
                true
            } else {
                if (refunds.markFailed(tenantId, cur.id, failure, Instant.now()) != 1) {
                    return false
                }
                orders.transition(tenantId, orderId, Order.Status.REFUNDING, Order.Status.PAID, null)
                ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                        PaymentLedger.Action.REFUND_FAILED, 0L, cur.currency,
                        paid.channel, paid.channelTradeNo, 'REFUND', failure))
                outbox.append('PAYMENT', paid.id, new RefundFailed(tenantId, cur.refundNo, cur.orderNo,
                        cur.payNo, cur.customerId, cur.amountCents, cur.currency, cur.channel,
                        'REFUND_FAILED', failure))
                false
            }
        }
    }

    private RefundView latestSucceeded(String tenantId, Order order) {
        Refund existing = refunds.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id)
                .find { it.status == Refund.Status.SUCCEEDED }
        if (existing == null) {
            throw new ApiException.Conflict("订单 ${order.orderNo} 已退款但未找到成功退款单，请人工排查", 'REFUND_STATE_INVALID')
        }
        RefundView.of(existing)
    }

    /** 高熵退款单号：秒级时间戳 + 16 位十六进制随机（64 bit），避免同秒批量退款碰撞。 */
    private static String generateRefundNo() {
        "RF${Instant.now().getEpochSecond()}${UUID.randomUUID().toString().replace('-', '').substring(0, 16)}"
    }

    private static final class ChannelOutcome {
        final RefundResult result
        final String error

        ChannelOutcome(RefundResult result, String error) {
            this.result = result
            this.error = error
        }
    }
}
