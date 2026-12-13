package com.acme.shop.payment

import com.acme.shop.domain.Order
import com.acme.shop.error.ApiException
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ThreadLocalRandom

/**
 * 支付单创建与查询（事务内部分）。从 OrderService 中剥离，避免订单服务直接依赖渠道实现。
 *
 * <p>只做本地落库，<b>不调渠道</b> —— 渠道预下单必须在事务外，见 {@link PaymentService#charge}。
 */
@CompileStatic
@Singleton
class PaymentChannelResolver {

    private static final log = LoggerFactory.getLogger(PaymentChannelResolver)

    private final PaymentRepository payments
    private final PaymentLedgerRepository ledger
    private final ChannelRouter router
    private final long payTtlMinutes

    PaymentChannelResolver(PaymentRepository payments,
                           PaymentLedgerRepository ledger,
                           ChannelRouter router,
                           @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.pay-ttl', defaultValue = '15m') String payTtl) {
        this.payments = payments
        this.ledger = ledger
        this.router = router
        this.payTtlMinutes = com.acme.shop.service.OrderService.parseMinutes(payTtl)
    }

    /** 默认渠道 = 白名单第一个，避免调用方到处硬编码 MOCK。 */
    String defaultChannel() {
        def all = router.available()
        if (all.isEmpty()) throw new ApiException.Conflict('未配置任何支付渠道', 'CHANNEL_DISABLED')
        all.first()
    }

    /**
     * 同事务创建 PENDING 支付单 + CREATED 台账。
     * 同一订单已有 PENDING 支付单时<b>复用</b>而不是新建 —— 用户连点两次「去支付」
     * 不应产生两笔待支付单，否则关单与对账都会错位。
     */
    @Timed('payment.create')
    Payment createPendingPayment(String tenantId, Order order, String channel) {
        def existing = payments.countPendingByOrder(tenantId, order.id)
        if (existing > 0) {
            def cur = payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, order.id).first()
            log.info('reuse pending payment tenant={} orderNo={} payNo={}', tenantId, order.orderNo, cur.payNo)
            return cur
        }
        String name = router.route(channel).name()
        def p = payments.save(new Payment(
                tenantId: tenantId,
                payNo: generatePayNo(),
                orderId: order.id,
                orderNo: order.orderNo,
                customerId: order.customerId,
                channel: name,
                status: Payment.Status.PENDING,
                payAmountCents: order.totalCents,      // 快照，之后不可变
                currency: order.currency,
                expiresAt: order.expiresAt ?: Instant.now().plus(payTtlMinutes, ChronoUnit.MINUTES),
                idempotencyKey: "${order.idempotencyKey}:${name}"))
        ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo, PaymentLedger.Action.CREATED,
                p.payAmountCents, p.currency, p.channel, null, 'ORDER_CREATE', null))
        p
    }

    /**
     * 订单取消/超时时关闭其名下所有 PENDING 支付单。
     * 返回关闭条数。已 PAID 的支付单<b>不会被关闭</b> —— 那种情况必须走退款，
     * 由 PaymentService.confirmPaid 的 ORDER_DEAD_NEEDS_REFUND 分支发现。
     */
    int closeByOrder(String tenantId, Long orderId, String reason) {
        int n = 0
        for (def p : payments.findByTenantIdAndOrderIdOrderByIdDesc(tenantId, orderId)) {
            if (p.status == Payment.Status.PENDING) {
                n += payments.markTerminal(tenantId, p.id, Payment.Status.CLOSED, 'CLOSED',
                        reason ?: 'ORDER_CANCELLED', java.time.Instant.now())
                ledger.save(new PaymentLedger(tenantId, p.id, p.payNo, p.orderNo,
                        PaymentLedger.Action.CLOSED, 0L, p.currency, p.channel, p.channelTradeNo,
                        'ORDER_CANCEL', reason))
            }
        }
        if (n > 0) log.info('closed {} pending payments orderId={} reason={}', n, orderId, reason)
        n
    }

    private static String generatePayNo() {
        "PAY${Instant.now().getEpochSecond()}${ThreadLocalRandom.current().nextInt(1000, 9999)}"
    }
}
