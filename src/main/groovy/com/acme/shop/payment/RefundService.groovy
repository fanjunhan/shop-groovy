package com.acme.shop.payment

import com.acme.shop.domain.Order
import com.acme.shop.domain.OrderReturn
import com.acme.shop.dto.RefundView
import com.acme.shop.error.ApiException
import com.acme.shop.event.OrderCancelled
import com.acme.shop.event.ReturnReceived
import com.acme.shop.event.ReturnRefunded
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.RefundRequest
import com.acme.shop.payment.channel.RefundResult
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OrderReturnRepository
import com.acme.shop.service.InventoryService
import com.acme.shop.service.StockReservationSupport
import com.acme.shop.service.outbox.OutboxAppender
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.core.annotation.Nullable
import io.micronaut.transaction.TransactionOperations
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.Locale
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
    private final OrderReturnRepository returns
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
                  OrderReturnRepository returns,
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
        this.returns = returns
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
     * 售后退货退款（v4.7）：对 APPROVED 退货单首次收货，或对 RECEIVED 退货单重试退款。
     * 事务 A 同步推进订单（RETURN_APPROVED/RETURN_RECEIVED → REFUNDING）与退货单（→ REFUNDING），
     * 落 PENDING 退款单与 REFUND_REQUESTED 台账；事务外调渠道；事务 B 按结果推进订单/退货单/库存/台账/事件。
     */
    @Timed('return.refund')
    RefundView refundForReturn(String tenantId, String returnNo, @Nullable String returnTrackingNo) {
        OrderReturn ret = returns.findByTenantIdAndReturnNo(tenantId, returnNo).orElseThrow {
            new ApiException.NotFound("退货单 $returnNo 不存在", 'RETURN_NOT_FOUND')
        }
        Order order = orders.findByTenantIdAndId(tenantId, ret.orderId).orElseThrow {
            new ApiException.NotFound("订单 ${ret.orderNo} 不存在", 'ORDER_NOT_FOUND')
        }
        if (ret.status == OrderReturn.Status.REFUNDED) {
            return latestReturnSucceeded(tenantId, order, returnNo)
        }
        if (ret.status == OrderReturn.Status.REFUNDING) {
            throw new ApiException.Conflict("退货单 $returnNo 正在退款处理中", 'RETURN_REFUND_IN_PROGRESS')
        }
        Order.Status expectedOrderStatus
        OrderReturn.Status fromReturnStatus
        if (ret.status == OrderReturn.Status.APPROVED) {
            expectedOrderStatus = Order.Status.RETURN_APPROVED
            fromReturnStatus = OrderReturn.Status.APPROVED
        } else if (ret.status == OrderReturn.Status.RECEIVED) {
            expectedOrderStatus = Order.Status.RETURN_RECEIVED
            fromReturnStatus = OrderReturn.Status.RECEIVED
        } else {
            throw new ApiException.Conflict("退货单 $returnNo 状态 ${ret.status} 不可收货退款", 'RETURN_NOT_RECEIVABLE')
        }
        if (order.status != expectedOrderStatus) {
            throw new ApiException.Conflict("订单 ${order.orderNo} 状态 ${order.status} 不可执行退货退款",
                    'RETURN_ORDER_STATE_INVALID')
        }
        Payment paid = payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id)
                .find { it.status == Payment.Status.PAID }
        if (paid == null) {
            throw new ApiException.Conflict("订单 ${order.orderNo} 未找到已支付的支付单，无法退货退款",
                    'PAID_PAYMENT_NOT_FOUND')
        }
        String why = ret.reason?.trim() ? ret.reason.trim() : 'RETURN_REFUND'
        if (why.length() > MAX_REASON_LENGTH) {
            throw new ApiException.BadRequest("退货原因不能超过 ${MAX_REASON_LENGTH} 个字符", 'RETURN_REASON_TOO_LONG')
        }
        // 部分退款：用退货单的 refundAmountCents，否则全额
        long refundAmount = (ret.refundAmountCents != null && ret.refundAmountCents > 0)
                ? ret.refundAmountCents : paid.payAmountCents
        String refundNo = generateRefundNo()
        Instant now = Instant.now()
        final Refund[] createdRef = new Refund[1]
        boolean claimed = transactionOperations.executeWrite { status ->
            if (orders.transition(tenantId, order.id, expectedOrderStatus, Order.Status.REFUNDING, null) != 1) {
                return false
            }
            if (returns.markRefunding(tenantId, ret.id, fromReturnStatus, refundNo, returnTrackingNo, now) != 1) {
                throw new ApiException.Conflict("退货单 $returnNo 状态已变化，无法开始退款", 'RETURN_STATE_CHANGED')
            }
            Refund r = refunds.save(new Refund(
                    tenantId: tenantId, refundNo: refundNo, orderId: order.id, orderNo: order.orderNo,
                    paymentId: paid.id, payNo: paid.payNo, customerId: order.customerId,
                    amountCents: refundAmount, currency: paid.currency, channel: paid.channel,
                    status: Refund.Status.PENDING, reason: why, returnNo: returnNo))
            ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                    PaymentLedger.Action.REFUND_REQUESTED, r.amountCents, r.currency,
                    paid.channel, paid.channelTradeNo, 'RETURN', why))
            if (fromReturnStatus == OrderReturn.Status.APPROVED) {
                outbox.append('RETURN', returnNo, new ReturnReceived(tenantId, returnNo, order.orderNo,
                        order.customerId, returnTrackingNo, now))
            }
            createdRef[0] = r
            true
        }
        if (!claimed) {
            Order cur = orders.findByTenantIdAndId(tenantId, order.id).orElse(order)
            OrderReturn curRet = returns.findById(ret.id).orElse(ret)
            if (curRet.status == OrderReturn.Status.REFUNDED) {
                return latestReturnSucceeded(tenantId, cur, returnNo)
            }
            throw new ApiException.Conflict("退货单 $returnNo 正在退款处理中或状态已变化", 'RETURN_REFUND_IN_PROGRESS')
        }

        Refund created = createdRef[0]
        ChannelOutcome outcome = invokeChannel(created, paid)
        settleRefund(created, paid, outcome)
        Refund finalR = refunds.findById(created.id).orElse(created)
        log.info('return refund finished tenant={} returnNo={} orderNo={} refundNo={} status={}',
                tenantId, returnNo, order.orderNo, finalR.refundNo, finalR.status)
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

    /**
     * 退款回调收敛入口（v4.8）：渠道异步通知退款结果时调用。
     * 流程：插入回调收据（幂等屏障）→ 查找退款单 → 直接用回调结果落地，跳过同步调渠道。
     *
     * @return 本次是否真正推进了退款单状态（false = 重复回调或退款单已非 PENDING）
     */
    boolean settleByCallback(String tenantId, com.acme.shop.payment.channel.RefundCallbackResult cb) {
        if (!cb?.refundNo || !cb?.status) {
            log.warn('refund callback ignored: missing refundNo or status')
            return false
        }
        Refund refund = refunds.findByTenantIdAndRefundNo(tenantId, cb.refundNo).orElse(null)
        if (refund == null) {
            log.warn('refund callback ignored: refund not found refundNo={}', cb.refundNo)
            return false
        }
        if (refund.status != Refund.Status.PENDING) {
            log.info('refund callback idempotent: refund already settled refundNo={} status={}', refund.refundNo, refund.status)
            return false
        }
        Payment paid = payments.findById(refund.paymentId).orElse(null)
        if (paid == null) {
            log.error('refund callback: payment missing refundNo={} paymentId={}', refund.refundNo, refund.paymentId)
            return false
        }
        // 金额校验：与支付回调 verifyAmount 对称，以本地退款单应付为准；
        // 回调缺失金额同样视为不符，否则可被省略金额绕过核对。
        // 不符时拒绝入账，写 RECONCILE_MISMATCH 台账留证并告警人工介入；
        // 不抛异常，避免回调收据回滚导致渠道无限重投。
        long callbackAmount = cb.amountCents != null ? cb.amountCents.longValue() : -1L
        if (callbackAmount != refund.amountCents) {
            log.error('REFUND AMOUNT MISMATCH refundNo={} local={} channel={}',
                    refund.refundNo, refund.amountCents, cb.amountCents)
            ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                    PaymentLedger.Action.RECONCILE_MISMATCH, cb.amountCents != null ? cb.amountCents.longValue() : 0L,
                    refund.currency, refund.channel, cb.channelRefundNo, 'REFUND_CALLBACK',
                    "refund amount mismatch: local=${refund.amountCents} channel=${cb.amountCents}"))
            return false
        }
        boolean ok = cb.status == 'SUCCEEDED'
        String raw = cb.rawBody?.take(Math.max(1, rawPayloadMax))
        String failure = ok ? null : (cb.message ?: 'REFUND_FAILED')
        ChannelOutcome outcome = new ChannelOutcome(
                new RefundResult(refundNo: refund.refundNo, channelRefundNo: cb.channelRefundNo,
                        status: ok ? 'SUCCEEDED' : 'FAILED', message: cb.message, rawResponse: raw),
                null)
        settleRefund(refund, paid, outcome)
        Refund after = refunds.findById(refund.id).orElse(refund)
        if (after.status != Refund.Status.PENDING) {
            log.warn('refund callback settled refundNo={} status={}', after.refundNo, after.status)
            return true
        }
        log.info('refund callback no-op (already settled by concurrent process) refundNo={}', refund.refundNo)
        false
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
        final Instant now = Instant.now()

        transactionOperations.executeWrite { status ->
            Refund cur = refunds.findById(refundId).orElse(null)
            if (cur == null || cur.status != Refund.Status.PENDING) {
                return false
            }
            final boolean isReturn = cur.returnNo != null
            // 是否「部分退款」必须看本单加上此前所有已成功退款后是否仍未覆盖实付金额，
            // 不能用「本单金额 < 实付金额」推断：多笔部分退款的最后一笔会因此被误判为部分退款，
            // 导致库存不回补且订单永远停在 RETURN_RECEIVED。
            long refundedBefore = 0L
            for (Refund prev : refunds.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, orderId)) {
                if (prev.id != cur.id && prev.status == Refund.Status.SUCCEEDED) {
                    refundedBefore += prev.amountCents
                }
            }
            final boolean isPartial = (refundedBefore + cur.amountCents) < paid.payAmountCents
            final String ledgerSource = isReturn ? 'RETURN' : 'REFUND'
            if (ok) {
                if (refunds.markSucceeded(tenantId, cur.id, channelRefundNo, now) != 1) {
                    return false
                }
                if (isReturn) {
                    if (returns.markRefunded(tenantId, cur.returnNo, cur.refundNo, now) != 1) {
                        throw new ApiException.Conflict("退货单 ${cur.returnNo} 状态已变化，无法完成退款", 'RETURN_STATE_CHANGED')
                    }
                    outbox.append('RETURN', cur.returnNo, new ReturnRefunded(tenantId, cur.returnNo, cur.orderNo,
                            cur.customerId, cur.refundNo, cur.amountCents, cur.currency))
                }
                // 全额退款：订单 → REFUNDED + 库存回补；部分退款：订单保持 RETURN_RECEIVED，不自动回补库存
                if (!isPartial) {
                    if (orders.transition(tenantId, orderId, Order.Status.REFUNDING, Order.Status.REFUNDED, null) != 1) {
                        throw new ApiException.Conflict("订单 ${cur.orderNo} 状态已变化，无法完成退款", 'RETURN_STATE_CHANGED')
                    }
                    stockSupport.restockByOrder(tenantId, orderId, inventory, 'refund')
                } else {
                    if (orders.transition(tenantId, orderId, Order.Status.REFUNDING, Order.Status.RETURN_RECEIVED, null) != 1) {
                        throw new ApiException.Conflict("订单 ${cur.orderNo} 状态已变化，无法记录退款", 'RETURN_STATE_CHANGED')
                    }
                }
                ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                        PaymentLedger.Action.REFUNDED, cur.amountCents, cur.currency,
                        paid.channel, channelRefundNo, ledgerSource, raw))
                outbox.append('ORDER', orderId, new RefundSucceeded(tenantId, cur.refundNo, cur.orderNo,
                        cur.payNo, cur.customerId, cur.amountCents, cur.currency, cur.channel,
                        channelRefundNo, cur.reason))
                // 发货超时自动取消：OrderCancelled 与 REFUNDED/outbox 同事务原子落地，
                // 杜绝「退款已成功、事务外补写事件失败」导致下游永远收不到取消通知。
                // reason 存在退款单上，使 recoverPending 补偿重试同样能补发该事件。
                if (!isPartial && !isReturn && cur.reason == 'SHIP_TIMEOUT_AUTO') {
                    outbox.append('ORDER', orderId, new OrderCancelled(tenantId, cur.orderNo, cur.customerId, 'SHIP_TIMEOUT'))
                }
                true
            } else {
                if (refunds.markFailed(tenantId, cur.id, failure, now) != 1) {
                    return false
                }
                if (isReturn) {
                    if (returns.markRefundFailed(tenantId, cur.returnNo, cur.refundNo, failure, now) != 1) {
                        throw new ApiException.Conflict("退货单 ${cur.returnNo} 状态已变化，无法记录退款失败", 'RETURN_STATE_CHANGED')
                    }
                    if (orders.transition(tenantId, orderId, Order.Status.REFUNDING, Order.Status.RETURN_RECEIVED, null) != 1) {
                        throw new ApiException.Conflict("订单 ${cur.orderNo} 状态已变化，无法记录退款失败", 'RETURN_STATE_CHANGED')
                    }
                } else {
                    if (orders.transition(tenantId, orderId, Order.Status.REFUNDING, Order.Status.PAID, null) != 1) {
                        throw new ApiException.Conflict("订单 ${cur.orderNo} 状态已变化，无法回滚退款", 'RETURN_STATE_CHANGED')
                    }
                }
                ledger.save(new PaymentLedger(tenantId, paid.id, paid.payNo, paid.orderNo,
                        PaymentLedger.Action.REFUND_FAILED, 0L, cur.currency,
                        paid.channel, paid.channelTradeNo, ledgerSource, failure))
                outbox.append('PAYMENT', paid.id, new RefundFailed(tenantId, cur.refundNo, cur.orderNo,
                        cur.payNo, cur.customerId, cur.amountCents, cur.currency, cur.channel,
                        'REFUND_FAILED', failure))
                false
            }
        }
    }

    private RefundView latestReturnSucceeded(String tenantId, Order order, String returnNo) {
        Refund existing = refunds.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id)
                .find { it.status == Refund.Status.SUCCEEDED && it.returnNo == returnNo }
        if (existing == null) {
            throw new ApiException.Conflict("退货单 $returnNo 已退款但未找到成功退款单，请人工排查", 'RETURN_STATE_INVALID')
        }
        RefundView.of(existing)
    }

    private RefundView latestSucceeded(String tenantId, Order order) {
        Refund existing = refunds.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id)
                .find { it.status == Refund.Status.SUCCEEDED }
        if (existing == null) {
            throw new ApiException.Conflict("订单 ${order.orderNo} 已退款但未找到成功退款单，请人工排查", 'REFUND_STATE_INVALID')
        }
        RefundView.of(existing)
    }

    /** 高熵退款单号：秒级时间戳 + 16 位大写十六进制随机（64 bit），避免同秒批量退款碰撞。 */
    private static String generateRefundNo() {
        "RF${Instant.now().getEpochSecond()}${UUID.randomUUID().toString().replace('-', '').substring(0, 16).toUpperCase(Locale.ROOT)}"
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
