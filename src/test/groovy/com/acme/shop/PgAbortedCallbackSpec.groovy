package com.acme.shop

import com.acme.shop.controller.RefundCallbackController
import com.acme.shop.payment.Payment
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.Refund
import com.acme.shop.payment.RefundService
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.PaymentChannel
import com.acme.shop.payment.channel.RefundCallbackResult
import com.acme.shop.payment.repo.CallbackReceiptRepository
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundCallbackReceiptRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.CartRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.StockReservationSupport
import com.acme.shop.service.outbox.OutboxAppender
import com.acme.shop.tenancy.TenantContext
import io.micronaut.http.HttpRequest
import io.micronaut.transaction.TransactionOperations
import spock.lang.Specification

import java.sql.SQLException

/**
 * PG aborted transaction 陷阱回归：
 * 唯一键冲突必须回滚事务并 ack 幂等；25P02 事务中止绝不能被吞成幂等成功。
 * 使用接口 Mock + 轻量真实协作者精确检验异常分类与返回语义（H2 不模拟 PG 25P02）。
 */
class PgAbortedCallbackSpec extends Specification {

    private static final String T = 't-pg-abort'
    private static final String PAY_NO = 'PAY-ABORT-1'
    private static final String REFUND_NO = 'RF-ABORT-1'

    /** 直接执行事务回调的轻量事务门面（异常自然向外冒泡，由被测代码决定是否捕获）。 */
    private TransactionOperations inlineTx() {
        Stub(TransactionOperations) {
            executeWrite(_) >> { args ->
                try {
                    args[0].call(null)
                } catch (java.lang.reflect.UndeclaredThrowableException e) {
                    // JDK Proxy 对受检异常的包装；事务框架实际按原异常传播
                    throw e.cause
                }
            }
        }
    }

    private PaymentService paymentService(PaymentRepository payments,
                                          CallbackReceiptRepository receipts,
                                          TransactionOperations tx) {
        new PaymentService(payments, Mock(PaymentLedgerRepository), receipts,
                Mock(OrderRepository), Mock(CartRepository), new ChannelRouter([], ['MOCK']),
                new OutboxAppender(null, null), new StockReservationSupport(null),
                new TenantContext(), tx, 2000)
    }

    private static CallbackResult successCallback() {
        new CallbackResult(eventId: 'EVT-1', outTradeNo: PAY_NO, channelTradeNo: 'MOCK-T1',
                status: 'SUCCESS', amountCents: 1000L, paidAtEpochMilli: System.currentTimeMillis())
    }

    def '支付回调收据唯一键冲突时回滚事务并返回 DUPLICATED，不继续入账'() {
        given:
        def p = new Payment(tenantId: T, payNo: PAY_NO, channel: 'MOCK',
                payAmountCents: 1000L, currency: 'CNY', status: Payment.Status.PENDING)
        def payments = Mock(PaymentRepository)
        payments.findByTenantIdAndPayNo(T, PAY_NO) >> Optional.of(p)
        def receipts = Mock(CallbackReceiptRepository)
        receipts.save(_) >> { throw new SQLException('duplicate key value violates unique constraint', '23505') }
        def service = paymentService(payments, receipts, inlineTx())

        when:
        def outcome = service.onCallback(T, successCallback())

        then:
        outcome == PaymentService.CallbackOutcome.DUPLICATED
        0 * payments.markPaid(_, _, _, _, _)
    }

    def '支付回调遇到 PG 25P02 aborted 事务时原样抛出，绝不吞成 DUPLICATED'() {
        given:
        def p = new Payment(tenantId: T, payNo: PAY_NO, channel: 'MOCK',
                payAmountCents: 1000L, currency: 'CNY', status: Payment.Status.PENDING)
        def payments = Mock(PaymentRepository)
        payments.findByTenantIdAndPayNo(T, PAY_NO) >> Optional.of(p)
        def receipts = Mock(CallbackReceiptRepository)
        receipts.save(_) >> { throw new SQLException('current transaction is aborted', '25P02') }
        def service = paymentService(payments, receipts, inlineTx())

        when:
        service.onCallback(T, successCallback())

        then: '25P02 不被吞成 DUPLICATED；JDK Proxy 对受检异常的包装内仍是原 SQLException'
        def e = thrown(java.lang.reflect.UndeclaredThrowableException)
        e.cause instanceof SQLException
        ((SQLException) e.cause).getSQLState() == '25P02'
    }

    private RefundCallbackController refundController(RefundCallbackReceiptRepository receipts,
                                                      boolean settleInvoked,
                                                      TransactionOperations tx) {
        def ch = Mock(PaymentChannel)
        ch.name() >> 'MOCK'
        ch.verifyRefundCallback(_, _) >> new RefundCallbackResult(
                eventId: 'EVT-R1', refundNo: REFUND_NO, payNo: PAY_NO,
                channelRefundNo: 'MOCK-R1', status: 'SUCCEEDED', amountCents: 500L)
        def refunds = Mock(RefundRepository)
        refunds.findByRefundNo(REFUND_NO) >> Optional.of(new Refund(tenantId: T, refundNo: REFUND_NO, amountCents: 500L))
        def refundService = new RefundService(null, null, null, null, null, null, null, null, null, null, 2000) {
            @Override
            boolean settleByCallback(String tenantId, RefundCallbackResult cb) {
                settleInvoked = true
                true
            }
        }
        new RefundCallbackController(refundService, refunds, receipts,
                new ChannelRouter([ch], ['MOCK']), new TenantContext(), tx)
    }

    def '退款回调收据唯一键冲突时返回 IDEMPOTENT，aborted 时返回 RETRY'() {
        given:
        def settleInvoked = false
        def failure = new java.util.concurrent.atomic.AtomicReference<SQLException>(
                new SQLException('duplicate key value violates unique constraint', '23505'))
        def receipts = Mock(RefundCallbackReceiptRepository)
        receipts.existsByTenantIdAndChannelAndEventId(_, _, _) >> false
        receipts.save(_) >> { throw failure.get() }
        def controller = refundController(receipts, settleInvoked, inlineTx())
        def req = HttpRequest.POST('/api/refunds/notify/MOCK', '{"refundNo":"' + REFUND_NO + '"}')

        when: '唯一键冲突：并发重复投递'
        def dupResp = controller.notify('MOCK', 'sig', req)

        then:
        dupResp.body().code == 'IDEMPOTENT'
        !settleInvoked

        when: 'PG aborted 事务：必须返回 RETRY，由渠道重投'
        failure.set(new SQLException('current transaction is aborted', '25P02'))
        def abortResp = controller.notify('MOCK', 'sig', req)

        then:
        abortResp.body().code == 'RETRY'
    }
}
