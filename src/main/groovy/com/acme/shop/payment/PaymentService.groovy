package com.acme.shop.payment

import com.acme.shop.domain.Order
import com.acme.shop.dto.Page
import com.acme.shop.dto.PaymentView
import com.acme.shop.error.ApiException
import com.acme.shop.error.JdbcErrorClassifier
import com.acme.shop.event.OrderPlaced
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.payment.channel.ChannelQueryResult
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.ChargeResult
import com.acme.shop.payment.channel.CreateChargeRequest
import com.acme.shop.payment.channel.PaymentChannel
import com.acme.shop.payment.repo.CallbackReceiptRepository
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.repo.CartRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.StockReservationSupport
import com.acme.shop.service.outbox.OutboxAppender
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.transaction.TransactionOperations
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.Locale

/**
 * 支付域门面：预下单、回调入账、查单兜底、关单。
 *
 * <h3>三条铁律</h3>
 * <ol>
 *   <li><b>渠道调用永远在事务外</b>：{@link #charge} 先落库拿 payNo，提交后再调渠道。
 *       渠道慢不算长事务，不占数据库连接池。</li>
 *   <li><b>回调先插收据后处理</b>：{@link CallbackReceipt} 的唯一索引是重放屏障，
 *       并发重复投递只有一个线程能进入入账逻辑。</li>
 *   <li><b>order.placed 只在此处产出</b>：且必须与订单 PENDING_STOCK→PAID 同事务写 outbox，
 *       保证「下游看到事件时订单必然已是 PAID」。</li>
 * </ol>
 *
 * <h3>并发模型</h3>
 * 全部靠条件 UPDATE 的受影响行数裁决竞争，无分布式锁：
 * 回调线程 vs 查单任务 vs 关单任务同时作用于一张支付单，只有一个能拿到 1。
 */
@CompileStatic
@Singleton
class PaymentService {

    private static final log = LoggerFactory.getLogger(PaymentService)
    private static final String SRC_CALLBACK = 'CALLBACK'
    private static final String SRC_QUERY = 'QUERY_BACKFILL'
    private static final String SRC_EXPIRY = 'EXPIRY_JOB'

    private final PaymentRepository payments
    private final PaymentLedgerRepository ledger
    private final CallbackReceiptRepository receipts
    private final OrderRepository orders
    private final CartRepository cart
    private final ChannelRouter router
    private final OutboxAppender outbox
    private final StockReservationSupport stockReservations
    private final TenantContext tenantContext
    private final TransactionOperations transactionOperations
    private final int rawPayloadMax

    PaymentService(PaymentRepository payments,
                   PaymentLedgerRepository ledger,
                   CallbackReceiptRepository receipts,
                   OrderRepository orders,
                   CartRepository cart,
                   ChannelRouter router,
                   OutboxAppender outbox,
                   StockReservationSupport stockReservations,
                   TenantContext tenantContext,
                   TransactionOperations transactionOperations,
                   @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.payment.raw-payload-max', defaultValue = '2000') int rawPayloadMax) {
        this.payments = payments
        this.ledger = ledger
        this.receipts = receipts
        this.orders = orders
        this.cart = cart
        this.router = router
        this.outbox = outbox
        this.stockReservations = stockReservations
        this.tenantContext = tenantContext
        this.transactionOperations = transactionOperations
        this.rawPayloadMax = rawPayloadMax
    }

    // ==================== 1. 预下单 ====================

    /**
     * 向渠道发起预下单，返回客户端唤起支付所需凭据。
     * 支付单已终态时不允许重新预下单，必须走 {@link #retry} 换新单。
     */
    @Timed('payment.charge')
    ChargeResult charge(String tenantId, String payNo) {
        def p = require(tenantId, payNo)
        if (Payment.isTerminal(p.status)) {
            throw new ApiException.Conflict("支付单 ${payNo} 已${p.status}，请重新发起支付", 'PAYMENT_ALREADY_TERMINAL')
        }
        if (p.channelTradeNo && !Payment.isChargeClaim(p.channelTradeNo)) {
            // 已预下单过：幂等返回，不重复向渠道下单（防止用户连点产生多笔渠道交易）
            return idempotentCharge(p.channelTradeNo)
        }
        if (Payment.isChargeClaim(p.channelTradeNo)) {
            throw new ApiException.Conflict('支付单正在预下单中，请稍后重试', 'CHARGE_IN_PROGRESS')
        }

        // 先原子 CAS 占位，再在事务外调渠道：两个并发 charge 只有一个能进入渠道，
        // 从源头杜绝「双预下单 + 落选方渠道交易无记录也不 close」的孤儿扣款风险。
        String placeholder = Payment.newChargeClaim()
        int claimed = payments.claimCharge(tenantId, p.id, placeholder, Instant.now())
        if (claimed != 1) {
            def cur = payments.findByTenantIdAndId(tenantId, p.id).orElse(null)
            if (cur != null && !Payment.isTerminal(cur.status) && cur.channelTradeNo &&
                    !Payment.isChargeClaim(cur.channelTradeNo)) {
                return idempotentCharge(cur.channelTradeNo)
            }
            throw new ApiException.Conflict("支付单 ${payNo} 状态已变更，请刷新后重试", 'PAYMENT_STATE_CHANGED')
        }

        PaymentChannel ch = router.route(p.channel)
        def req = new CreateChargeRequest(tenantId: tenantId, payNo: p.payNo, orderNo: p.orderNo,
                customerId: p.customerId, amountCents: p.payAmountCents, currency: p.currency,
                subject: "订单 ${p.orderNo}", returnUrl: null, channelHint: null)

        // ---- 事务外网络调用 ----
        ChargeResult r
        try {
            r = ch.create(req)
        } catch (Exception e) {
            // 渠道调用失败：释放占位，允许后续重试
            payments.releaseChargeClaim(tenantId, p.id, placeholder, Instant.now())
            throw e
        }

        boolean orphanToClose = false
        try {
            ChargeResult finalized = transactionOperations.executeWrite { status ->
                int n = payments.finalizeChannelTradeNo(tenantId, p.id, placeholder, r.channelTradeNo, Instant.now())
                if (n != 1) {
                    // 占位已被并发回调入账或他路径改写：绝不盲目 close 已入账交易
                    def cur = payments.findByTenantIdAndId(tenantId, p.id).orElse(null)
                    if (cur != null && cur.status == Payment.Status.PAID) {
                        log.info('charge finalized after callback paid payNo={}', payNo)
                    } else if (cur != null && cur.channelTradeNo && !Payment.isChargeClaim(cur.channelTradeNo)) {
                        return idempotentCharge(cur.channelTradeNo)
                    } else {
                        orphanToClose = true
                        throw new ApiException.Conflict("支付单 ${payNo} 状态已变更，渠道交易已回收", 'PAYMENT_STATE_CHANGED')
                    }
                }
                ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo, PaymentLedger.Action.CHARGE_CREATED,
                        0L, p.currency, p.channel, r.channelTradeNo, 'CHARGE',
                        PaymentLedger.truncate(r.rawResponse, rawPayloadMax)))
                r
            }
            return finalized
        } catch (Exception e) {
            // finalize 与台账落库同事务：任一失败都回滚，channel_trade_no 回到占位态。
            // 主动关闭渠道孤儿交易并释放占位，避免支付单卡在占位态或残留已关闭交易号。
            if (orphanToClose || !(e instanceof ApiException)) {
                payments.releaseChargeClaim(tenantId, p.id, placeholder, Instant.now())
                closeOrphanCharge(ch, p.payNo, payNo)
            }
            throw e
        }
    }

    private static ChargeResult idempotentCharge(String tradeNo) {
        new ChargeResult(channelTradeNo: tradeNo, credential: "mock://pay/${tradeNo}",
                credentialType: 'URL', rawResponse: '{"idempotent":true}')
    }

    private void closeOrphanCharge(PaymentChannel ch, String outTradeNo, String payNo) {
        try {
            ch.close(outTradeNo)
            log.warn('closed orphan channel trade payNo={} outTradeNo={}', payNo, outTradeNo)
        } catch (Exception e) {
            log.warn('failed to close orphan channel trade payNo={}: {}', payNo, e.message)
        }
    }

    // ==================== 2. 渠道回调 ====================

    /**
     * 处理渠道异步通知。<b>验签已由调用方（Controller）完成</b>，这里只做业务裁决。
     *
     * @return 处理结果状态码，供 Controller 映射成渠道要求的响应体
     */
    @Timed('payment.callback')
    CallbackOutcome onCallback(String tenantId, CallbackResult cb) {
        def p = payments.findByTenantIdAndPayNo(tenantId, cb.outTradeNo).orElseThrow {
            new ApiException.NotFound("支付单 ${cb.outTradeNo} 不存在", 'PAYMENT_NOT_FOUND')
        }

        // 收据与入账必须在同一个本地事务：业务异常回滚时收据一起消失，
        // 渠道重投仍能重新进入；否则「先提交收据、后入账失败」会把通知永久吞掉。
        // PG 唯一键冲突会让事务进入 25P02 aborted 状态，必须在事务内立即抛信号异常退出，
        // 由事务框架回滚，绝不能在 aborted 事务中继续写 SQL 或把 COMMIT 当作成功。
        CallbackOutcome outcome
        try {
            outcome = transactionOperations.executeWrite { status ->
                // ① 重放屏障：先插收据。冲突 = 渠道重复通知，直接 ack，不重复入账
                try {
                    receipts.save(new CallbackReceipt(tenantId, p.id, p.channel, cb.eventId, cb.status))
                } catch (Exception e) {
                    JdbcErrorClassifier.rethrowUnlessDuplicateKey(e,
                            'payment callback receipt insert failed eventId={} payNo={}', cb.eventId, p.payNo)
                }

                // ② 金额校验：仅对成功回调以本地应付为准严格比对（防篡改）。
                //    FAILED/CLOSED 回调渠道通常不带金额（0 或缺省），不应参与金额比对，
                //    否则失败回调会被误判成 AMOUNT_MISMATCH，永远收敛不到 FAILED。
                //    这里是应用层 ApiException（未触碰 DB），事务未中止，可继续记差异台账
                if (cb.status == 'SUCCESS') {
                    try {
                        p.verifyAmount(cb.amountCents != null ? cb.amountCents : -1L)
                    } catch (ApiException e) {
                        log.error('AMOUNT MISMATCH payNo={} local={} channel={}', p.payNo, p.payAmountCents, cb.amountCents)
                        ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo,
                                PaymentLedger.Action.RECONCILE_MISMATCH, cb.amountCents ?: 0L, p.currency,
                                p.channel, cb.channelTradeNo, (cb.source ?: SRC_CALLBACK), "amount mismatch: ${e.message}"))
                        // 不抛异常：已插收据，避免渠道无限重投；但必须告警人工介入
                        return CallbackOutcome.AMOUNT_MISMATCH
                    }
                }

                // ③ 按渠道状态分派（confirmPaid / failPayment 的 @Transactional 加入当前事务）
                switch (cb.status) {
                    case 'SUCCESS': return confirmPaid(tenantId, p, cb.channelTradeNo,
                            Instant.ofEpochMilli(cb.paidAtEpochMilli ?: System.currentTimeMillis()), (cb.source ?: SRC_CALLBACK), cb.rawBody)
                    case 'FAILED':  return failPayment(tenantId, p, 'CHANNEL_REJECTED', '渠道返回支付失败', (cb.source ?: SRC_CALLBACK), cb.rawBody)
                    case 'CLOSED':  return failPayment(tenantId, p, 'CHANNEL_CLOSED', '渠道侧已关单', (cb.source ?: SRC_CALLBACK), cb.rawBody)
                    default:
                        log.warn('unknown callback status {} payNo={}', cb.status, p.payNo)
                        return CallbackOutcome.IGNORED
                }
            }
        } catch (JdbcErrorClassifier.DuplicateKeySignal ignored) {
            log.info('duplicate callback acked eventId={} payNo={}', cb.eventId, p.payNo)
            return CallbackOutcome.DUPLICATED
        }
        outcome
    }

    /**
     * 支付成功入账。<b>本方法是 order.placed 的唯一产出处。</b>
     * 支付单 PENDING→PAID 与订单 PENDING_STOCK→PAID 与 outbox 三条写入同事务。
     */
    @Timed('payment.confirm')
    @Transactional(rollbackOn = Throwable)
    protected CallbackOutcome confirmPaid(String tenantId, Payment p, String channelTradeNo,
                                          Instant paidAt, String source, String rawBody) {
        int moved = payments.markPaid(tenantId, p.id, channelTradeNo, paidAt, Instant.now())
        if (moved != 1) {
            // 已被查单兜底或另一条并发回调推进过 —— 幂等成功，不重复发事件
            log.info('payment already settled payNo={} (by {})', p.payNo, source)
            return CallbackOutcome.DUPLICATED
        }

        // 订单条件迁移：若订单已因超时被对账置为 EXPIRED / CANCELLED，这里会拿到 0。
        // 那是「钱收了但单已死」的严重场景，必须走退款而不是硬把订单拉成 PAID。
        int orderMoved = orders.transitionPaid(tenantId, p.orderId,
                Order.Status.PENDING_STOCK, Order.Status.PAID, paidAt ?: Instant.now())
        if (orderMoved != 1) {
            def cur = orders.findById(p.orderId).orElse(null)
            log.error('PAID-BUT-ORDER-DEAD payNo={} orderNo={} orderStatus={} → 需退款',
                    p.payNo, p.orderNo, cur?.status)
            ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo,
                    PaymentLedger.Action.RECONCILE_MISMATCH, p.payAmountCents, p.currency,
                    p.channel, channelTradeNo, source, 'order not in PENDING_STOCK, refund required'))
            // 支付单保持 PAID（钱确实到了），订单不动，交由对账+人工退款闭环
            return CallbackOutcome.ORDER_DEAD_NEEDS_REFUND
        }

        // 预留转正确认：之后对账不会再释放这批库存
        int committed = 0
        tenantContext.runAs(tenantId) {
            committed = stockReservations.commitByOrder(tenantId, p.orderId)
        }
        if (committed == 0) {
            log.error('NO RESERVATION TO COMMIT orderNo={} —— 库存可能已被对账释放，需人工核对', p.orderNo)
        }

        // 同事务写两条事件：支付成功 + 订单已支付（履约的唯一触发点）
        outbox.append('PAYMENT', p.id, new PaymentSucceeded(tenantId, p.payNo, p.orderNo, p.customerId,
                p.payAmountCents, p.currency, p.channel, channelTradeNo, source))
        outbox.append('ORDER', p.orderId, new OrderPlaced(tenantId, p.orderNo, p.customerId, p.payAmountCents, p.currency))

        ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo, PaymentLedger.Action.PAID,
                p.payAmountCents, p.currency, p.channel, channelTradeNo, source,
                PaymentLedger.truncate(rawBody, rawPayloadMax)))

        log.info('payment paid tenant={} payNo={} orderNo={} source={} committedResv={}',
                tenantId, p.payNo, p.orderNo, source, committed)
        CallbackOutcome.PAID
    }

    /** 支付失败/关单终态。订单保持 PENDING_STOCK，用户可换新支付单重试。 */
    @Transactional(rollbackOn = Throwable)
    protected CallbackOutcome failPayment(String tenantId, Payment p, String code, String msg,
                                          String source, String rawBody) {
        int n = payments.markTerminal(tenantId, p.id, Payment.Status.FAILED, code, msg, Instant.now())
        if (n != 1) {
            return CallbackOutcome.DUPLICATED
        }
        outbox.append('PAYMENT', p.id, new PaymentFailed(tenantId, p.payNo, p.orderNo, p.channel, code, msg, source))
        ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo, PaymentLedger.Action.FAILED,
                0L, p.currency, p.channel, p.channelTradeNo, source,
                PaymentLedger.truncate(rawBody, rawPayloadMax)))
        log.warn('payment failed tenant={} payNo={} code={} source={}', tenantId, p.payNo, code, source)
        CallbackOutcome.FAILED
    }

    // ==================== 3. 查单兜底（回调丢失） ====================

    /**
     * 主动查单。渠道回调不可靠（网络抖动、签名失败、队列积压），
     * 这是「钱付了但本地还显示待支付」的唯一自动收敛路径。
     * 由 PaymentBackfillJob 定时驱动，也可由用户点「我已支付」触发。
     */
    @Timed('payment.backfill')
    CallbackOutcome backfill(String tenantId, String payNo) {
        def p = require(tenantId, payNo)
        if (Payment.isTerminal(p.status)) return CallbackOutcome.DUPLICATED
        if (!p.channelTradeNo) return CallbackOutcome.NOT_READY   // 还没预下单，等 charge 完成

        ChannelQueryResult q = router.route(p.channel).query(p.payNo)
        if (q == null || q.status == 'NOT_FOUND') return CallbackOutcome.NOT_READY

        if (q.isPaid()) {
            // 走与回调完全相同的入账路径；eventId 用合成值，收据表靠 (tenant,channel,eventId) 去重
            def cb = new CallbackResult(eventId: "BACKFILL-${p.payNo}", outTradeNo: p.payNo,
                    channelTradeNo: q.channelTradeNo, status: 'SUCCESS',
                    amountCents: q.paidAmountCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: q.rawResponse, source: SRC_QUERY)
            return onCallback(tenantId, cb)
        }
        if (q.isFailed()) {
            def cb = new CallbackResult(eventId: "BACKFILL-${p.payNo}", outTradeNo: p.payNo,
                    channelTradeNo: q.channelTradeNo, status: 'FAILED', amountCents: 0L,
                    paidAtEpochMilli: null, rawBody: q.rawResponse, source: SRC_QUERY)
            return onCallback(tenantId, cb)
        }
        CallbackOutcome.STILL_PENDING
    }

    // ==================== 4. 关单与重试 ====================

    /** 关单：订单取消/过期时调用。
     *  设计：DB 写入（markTerminal + outbox + ledger）在 TransactionTemplate 内快速提交，
     *  渠道 close 在事务外调用，避免渠道 API 抖动拖长事务占连接池。
     *  已终态直接返回 false（幂等）。 */
    @Timed('payment.close')
    boolean close(String tenantId, String payNo, String reason) {
        def p = payments.findByTenantIdAndPayNo(tenantId, payNo).orElse(null)
        if (p == null) return false

        String channelToClose = null
        String finalReason = reason ?: 'USER_CLOSE'

        // ---- 事务内：DB 写入（极快，微秒级） ----
        boolean settled = transactionOperations.executeWrite { status ->
            int n = payments.markTerminal(tenantId, p.id, Payment.Status.CLOSED, 'CLOSED', finalReason, Instant.now())
            if (n != 1) return false
            outbox.append('PAYMENT', p.id, new PaymentFailed(tenantId, p.payNo, p.orderNo, p.channel,
                    'CLOSED', finalReason, SRC_EXPIRY))
            ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo, PaymentLedger.Action.CLOSED,
                    0L, p.currency, p.channel, p.channelTradeNo, SRC_EXPIRY, finalReason))
            channelToClose = p.channel
            true
        }
        if (!settled) return false

        // ---- 事务外：渠道关单（可能慢，不占连接池） ----
        try {
            router.route(channelToClose).close(p.payNo)
        } catch (Exception e) {
            // 渠道关单失败不阻断：本地已终态，渠道侧残留预占由渠道自身超时清理
            log.warn('channel close failed payNo={}: {}', p.payNo, e.message)
        }

        log.info('payment closed tenant={} payNo={} reason={}', tenantId, payNo, finalReason)
        true
    }

    /**
     * 失败后重试：把旧支付单关掉，为同一订单新建一张（可换渠道）。
     * 订单必须仍在 PENDING_STOCK 且未过期，否则拒绝 —— 不允许给已取消的订单付款。
     *
     * 设计：旧单 CLOSED + 新单 INSERT + outbox + ledger 在一个 TransactionTemplate 内，
     * 渠道 close 旧单在事务外（避免渠道抖动拖长事务）。
     */
    @Timed('payment.retry')
    Payment retry(String tenantId, String payNo, String newChannel) {
        def old = require(tenantId, payNo)

        String channelToClose = null
        String payNoToClose = null
        // 订单状态与旧单终态裁决全部在事务内以最新行完成，避免读到事务外旧快照后
        // 对已被并发回调推进 PAID 的订单新建待支付单导致重复付款。
        Payment result
        try {
            result = transactionOperations.executeWrite { status ->
                Payment curPay = payments.findByTenantIdAndId(tenantId, old.id).orElseThrow {
                    new ApiException.NotFound("支付单 $payNo 不存在", 'PAYMENT_NOT_FOUND')
                }
                def order = orders.findByTenantIdAndId(tenantId, curPay.orderId).orElseThrow {
                    new ApiException.NotFound('订单不存在', 'ORDER_NOT_FOUND')
                }
                if (order.status != Order.Status.PENDING_STOCK) {
                    throw new ApiException.Conflict("订单 ${order.orderNo} 状态 ${order.status} 不可重试支付", 'ORDER_STATE_INVALID')
                }
                if (order.expiresAt && Instant.now().isAfter(order.expiresAt)) {
                    throw new ApiException.Conflict('订单已过支付期限', 'ORDER_PAY_EXPIRED')
                }
                if (Payment.isTerminal(curPay.status)) {
                    // 旧单已终态（上轮 FAILED / CLOSED）：若订单已有可支付的 PENDING 单
                    // （并发双击 / 重复重试），直接复用，避免再次 INSERT 撞 uk_payment_order_active
                    Payment pending = payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id)
                            .find { it.status == Payment.Status.PENDING }
                    if (pending != null) return pending
                    // 无 PENDING 才为同一订单建新单，无需再关闭终态旧单
                    return newPaymentFor(tenantId, order, newChannel ?: curPay.channel)
                }

                int closed = payments.markTerminal(tenantId, curPay.id, Payment.Status.CLOSED,
                        'RETRY', '用户重试换新支付单', Instant.now())
                if (closed != 1) {
                    // 并发回调/关单已抢先改变旧单状态 —— 绝不 blindly 建新单
                    throw new ApiException.Conflict("支付单 ${curPay.payNo} 状态已变更，请刷新后重试", 'PAYMENT_STATE_CHANGED')
                }
                ledger.save(new PaymentLedger(tenantId, curPay.id, curPay.payNo, curPay.orderNo,
                        PaymentLedger.Action.CLOSED, 0L, curPay.currency, curPay.channel,
                        curPay.channelTradeNo, 'RETRY', "superseded by retry"))
                channelToClose = curPay.channel
                payNoToClose = curPay.payNo
                newPaymentFor(tenantId, order, newChannel ?: curPay.channel)
            }
        } catch (RuntimeException e) {
            // 并发重试竞态：对方已插入新的 PENDING 单，本事务因唯一索引冲突回滚后复用那张单
            if (JdbcErrorClassifier.isDuplicateKey(e)) {
                Payment pending = payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, old.orderId)
                        .find { it.status == Payment.Status.PENDING }
                if (pending != null) return pending
            }
            throw e
        }

        // ---- 事务外：渠道关旧单 ----
        if (channelToClose != null) {
            try {
                router.route(channelToClose).close(payNoToClose)
            } catch (Exception e) {
                log.warn('channel close on retry payNo={}: {}', payNoToClose, e.message)
            }
        }

        result
    }

    /** 为订单新建一张支付单（重试路径专用，绕过「已有 PENDING 就复用」之外的校验）。 */
    @Transactional(rollbackOn = Throwable)
    protected Payment newPaymentFor(String tenantId, Order order, String channel) {
        def name = router.route(channel).name()
        def p = payments.save(new Payment(
                tenantId: tenantId, payNo: generatePayNo(), orderId: order.id, orderNo: order.orderNo,
                customerId: order.customerId, channel: name, status: Payment.Status.PENDING,
                payAmountCents: order.totalCents, currency: order.currency,
                expiresAt: order.expiresAt, idempotencyKey: "${order.idempotencyKey}:${name}:${Instant.now().epochSecond}"))
        ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo, PaymentLedger.Action.CREATED,
                p.payAmountCents, p.currency, p.channel, null, 'RETRY', null))
        p
    }

    // ==================== 查询 ====================

    Payment require(String tenantId, String payNo) {
        payments.findByTenantIdAndPayNo(tenantId, payNo).orElseThrow {
            new ApiException.NotFound("支付单 $payNo 不存在", 'PAYMENT_NOT_FOUND')
        }
    }

    /** 按支付单号查询（测试/运维用的只读便捷方法）。 */
    Optional<Payment> findByTenantIdAndPayNo(String tenantId, String payNo) {
        payments.findByTenantIdAndPayNo(tenantId, payNo)
    }

    /**
     * 渠道回调租户反查：回调不带租户头，按 payNo 唯一解析租户。
     * 如果历史数据出现跨租户同号，直接拒绝而不是猜测，避免把通知记到错误租户。
     */
    String resolveTenantIdByPayNo(String payNo) {
        if (!payNo) {
            throw new ApiException.BadRequest('缺少支付单号', 'PAYMENT_NO_REQUIRED')
        }
        List<String> tenants = payments.findTenantIdsByPayNo(payNo)
        if (tenants.isEmpty()) {
            throw new ApiException.NotFound("支付单 ${payNo} 不存在", 'PAYMENT_NOT_FOUND')
        }
        if (tenants.size() > 1) {
            log.error('payNo {} exists in multiple tenants: {}', payNo, tenants)
            throw new ApiException.Conflict('支付单号对应多个租户，无法安全解析', 'PAYMENT_TENANT_AMBIGUOUS')
        }
        tenants.first()
    }

    List<Payment> listByOrder(String tenantId, Long orderId) {
        payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, orderId)
    }

    /** 支付单分页查询。customerId 为空表示 ADMIN 查看本租户全部。 */
    private static final int MAX_PAGE_SIZE = 100
    private static final int MAX_NO_QUERY = 64
    private static final int MAX_CHANNEL_LENGTH = 24
    private static final Instant MIN_TIME = Instant.EPOCH
    private static final Instant MAX_TIME = Instant.parse('9999-12-31T23:59:59Z')

    Page<PaymentView> list(String tenantId, @io.micronaut.core.annotation.Nullable String customerId,
                           int page, int size) {
        list(tenantId, customerId, null, null, null, null, null, null, page, size)
    }

    /**
     * 支付单分页筛选查询：状态、渠道、创建时间窗 [from, to)、支付单号/订单号模糊搜索组合过滤。
     * customerId 为空表示 ADMIN 查看本租户全部；普通用户的 customerId 由 Controller 通过 AccessControl 固定。
     */
    Page<PaymentView> list(String tenantId, @io.micronaut.core.annotation.Nullable String customerId,
                           @io.micronaut.core.annotation.Nullable Payment.Status status,
                           @io.micronaut.core.annotation.Nullable String channel,
                           @io.micronaut.core.annotation.Nullable Instant from,
                           @io.micronaut.core.annotation.Nullable Instant to,
                           @io.micronaut.core.annotation.Nullable String payNo,
                           @io.micronaut.core.annotation.Nullable String orderNo,
                           int page, int size) {
        int p = Math.max(0, page)
        int s = Math.min(Math.max(1, size), MAX_PAGE_SIZE)
        int offset = p * s
        String statusName = status?.name()
        String channelFilter = channel?.trim() ? channel.trim().toUpperCase(java.util.Locale.ROOT) : null
        if (channelFilter && channelFilter.length() > MAX_CHANNEL_LENGTH) {
            throw new ApiException.BadRequest("渠道标识不能超过 ${MAX_CHANNEL_LENGTH} 个字符", 'CHANNEL_QUERY_TOO_LONG')
        }
        String payNoPattern = com.acme.shop.web.QueryParams.likeContains(payNo, MAX_NO_QUERY, 'PAY_NO_QUERY_TOO_LONG', '支付单号搜索条件')
        String orderNoPattern = com.acme.shop.web.QueryParams.likeContains(orderNo, MAX_NO_QUERY, 'ORDER_NO_QUERY_TOO_LONG', '订单号搜索条件')
        Instant fromTime = from != null ? from : MIN_TIME
        Instant toTime = to != null ? to : MAX_TIME
        long total = payments.countSearch(tenantId, customerId, statusName, channelFilter, fromTime, toTime,
                payNoPattern, orderNoPattern)
        List<Payment> rows = total == 0 ? [] : payments.searchPage(tenantId, customerId, statusName,
                channelFilter, fromTime, toTime, payNoPattern, orderNoPattern, s, offset)
        Page.of(rows.collect { PaymentView.of(it) }, p, s, total)
    }

    List<PaymentLedger> ledgerOf(String tenantId, Long paymentId) {
        ledger.findByTenantIdAndPaymentIdOrderById(tenantId, paymentId)
    }

    // ==================== 工具 ====================

    /** 高熵支付单号：秒级时间戳 + 16 位大写十六进制随机（64 bit），与退款单号生成策略对齐。
     *  主下单链路（PaymentChannelResolver）与重试链路（newPaymentFor）共用此唯一生成器。 */
    static String generatePayNo() {
        "PAY${Instant.now().getEpochSecond()}${UUID.randomUUID().toString().replace('-', '').substring(0, 16).toUpperCase(Locale.ROOT)}"
    }

    /** 回调处理结论。Controller 据此映射 HTTP 状态与渠道要求的响应体。 */
    static enum CallbackOutcome {
        /** 已入账，订单已转 PAID */
        PAID,
        /** 渠道报告失败 */
        FAILED,
        /** 重复通知，已 ack */
        DUPLICATED,
        /** 金额与本地不符，已记差异台账，需人工处理 */
        AMOUNT_MISMATCH,
        /** <b>钱收了但订单已死</b>，必须退款，最高优先级告警 */
        ORDER_DEAD_NEEDS_REFUND,
        /** 尚未预下单，稍后再查 */
        NOT_READY,
        /** 渠道侧仍待支付 */
        STILL_PENDING,
        /** 未知状态，忽略 */
        IGNORED
    }
}
