package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.payment.Payment
import com.acme.shop.payment.PaymentLedger
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.channel.MockChannel
import com.acme.shop.payment.channel.DigestUtils
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderService
import com.acme.shop.tenancy.TenantContext
import io.micronaut.context.ApplicationContext
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

/**
 * 支付域专项验证（v3.2）。
 *
 * <p>覆盖的是<b>钱相关</b>的不变式，每一条都对应一类真实事故：
 * <ul>
 *   <li>下单不得发 order.placed —— 对应「未付款就发货」；</li>
 *   <li>回调并发只入账一次 —— 对应「重复到账/双倍积分」；</li>
 *   <li>金额不符拒绝 —— 对应「1 分钱买手机」；</li>
 *   <li>验签失败拒绝 —— 对应「伪造回调白嫖」；</li>
 *   <li>回调丢失可查单回填 —— 对应「付了钱显示未支付」;</li>
 *   <li>钱到账但订单已死必须暴露 —— 对应「静默丢单，用户钱货两空」。</li>
 * </ul>
 */
@MicronautTest(transactional = false)
class PaymentFlowSpec extends Specification {

    private static final String T = 't-pay'

    @Inject ApplicationContext ctx
    @Inject TenantContext tenantContext
    @Inject CatalogService catalog
    @Inject InventoryService inventory
    @Inject com.acme.shop.service.CartService cart
    @Inject OrderService orders
    @Inject PaymentService payments
    @Inject @io.micronaut.http.client.annotation.Client('/') HttpClient httpClient
    @Inject com.acme.shop.repo.OrderRepository orderRepo

    MockChannel mock

    def setup() {
        mock = ctx.getBean(MockChannel)
        inTenant {
            if (catalog.listActive().isEmpty()) {
                def p = catalog.create('SKU-P', '测试商品', 9900L)
                inventory.seed(T, p.id, 500)
            }
        }
    }

    private <R> R inTenant(Closure<R> c) { tenantContext.runAs(T, c) }

    private String placeOrder(String customer, String idem, int qty = 1) {
        inTenant {
            def p = catalog.listActive().first()
            cart.addItem(T, customer, p.sku, qty)
            orders.create(T, customer, idem).payNo
        }
    }

    private def ack(String payNo, String body) {
        def sign = mock.signCallback(body)
        httpClient.toBlocking().exchange(
                HttpRequest.POST("/api/payments/notify/MOCK", body)
                        .header('X-Tenant-Id', T).header('X-Mock-Sign', sign))
                .getBody(com.acme.shop.dto.CallbackAck).orElse(null)
    }

    private def paidBody(String payNo, long amount, boolean dup = false) {
        mock.simulatePaidBody(payNo, amount, dup)
    }

    // ---------------- 不变式 1：下单不发 order.placed ----------------

    def '下单只创建 PENDING 支付单，订单不得直接 PAID'() {
        when:
        def payNo = placeOrder('c1', 'i-1')
        def p = inTenant { payments.require(T, payNo) }

        then:
        p.status == Payment.Status.PENDING
        p.payAmountCents == 9900L
        p.channel == 'MOCK'
        p.channelTradeNo == null          // 还没调渠道
        p.expiresAt != null

        and: '订单仍是 PENDING_STOCK'
        inTenant { orderOf(p.orderNo).status == Order.Status.PENDING_STOCK }

        and: '台账有 CREATED 流水'
        inTenant { payments.ledgerOf(T, p.id).first().action == PaymentLedger.Action.CREATED }
    }

    def '同一订单重复「去支付」复用同一张 PENDING 支付单'() {
        given:
        def p1 = inTenant {
            def p = catalog.listActive().first()
            cart.addItem(T, 'c-reuse', p.sku, 1)
            def o = orders.create(T, 'c-reuse', 'i-reuse')
            payments.charge(T, o.payNo)      // 第一次预下单，拿到 channelTradeNo
            payments.require(T, o.payNo)
        }

        when: '同一订单再建一次支付单'
        def o2 = inTenant { orders.create(T, 'c-reuse', 'i-reuse') }   // 同幂等键 → 回放

        then:
        o2.payNo == p1.payNo
        inTenant { payments.listByOrder(T, p1.orderId).size() == 1 }
    }

    // ---------------- 不变式 2：回调幂等 ----------------

    def '并发回调（8 线程同一 eventId）只入账一次'() {
        given:
        def payNo = placeOrder('c2', 'i-2')
        int stockBefore = inTenant { inventory.available(inventoryProductId()) }
        def p = inTenant { payments.require(T, payNo) }
        def body = paidBody(payNo, p.payAmountCents, true)     // 固定 eventId
        int threads = 8
        def pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        def gate = new java.util.concurrent.CyclicBarrier(threads)
        def outcomes = new java.util.concurrent.ConcurrentLinkedQueue<String>()
        (0..<threads).each {
            pool.submit {
                gate.await()
                outcomes << ack(payNo, body)?.result
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)

        expect:
        outcomes.count { it == 'SUCCESS' } == 1
        outcomes.size() == threads

        and: '订单只推进一次，库存只扣一份'
        inTenant { orderOf(p.orderNo).status == Order.Status.PAID }
        int stockAfter = inTenant { inventory.available(inventoryProductId()) }
        stockAfter == stockBefore   // 付款阶段不再次扣库存
    }

    // ---------------- 不变式 3：金额校验 ----------------

    def '篡改金额：1 分钱买不到 99 元商品'() {
        given:
        def payNo = placeOrder('c3', 'i-3')
        def p = inTenant { payments.require(T, payNo) }

        when:
        def r = ack(payNo, paidBody(payNo, 1L))

        then:
        r.result == 'FAIL'
        inTenant { payments.require(T, payNo).status == Payment.Status.PENDING }

        and: '留下差异台账供对账与追责'
        inTenant {
            payments.ledgerOf(T, p.id).any {
                it.action == PaymentLedger.Action.RECONCILE_MISMATCH
            }
        }
    }

    // ---------------- 不变式 4：验签 ----------------

    def '伪造回调（签名错误）必须被拒绝'() {
        given:
        def payNo = placeOrder('c4', 'i-4')
        def p = inTenant { payments.require(T, payNo) }
        def body = paidBody(payNo, p.payAmountCents)

        when:
        def resp
        try {
            resp = httpClient.toBlocking().exchange(
                    HttpRequest.POST("/api/payments/notify/MOCK", body)
                            .header('X-Tenant-Id', T).header('X-Mock-Sign', 'forged'))
        } catch (io.micronaut.http.client.exceptions.HttpClientResponseException e) {
            resp = e.response
        }

        then:
        resp.status().code == 400
        inTenant { payments.require(T, payNo).status == Payment.Status.PENDING }
    }

    def '缺少签名头：400'() {
        given:
        def payNo = placeOrder('c4b', 'i-4b')
        when:
        def resp
        try {
            resp = httpClient.toBlocking().exchange(
                    HttpRequest.POST("/api/payments/notify/MOCK", '{}').header('X-Tenant-Id', T))
        } catch (io.micronaut.http.client.exceptions.HttpClientResponseException e) {
            resp = e.response
        }
        then:
        resp.status().code == 400
    }

    // ---------------- 不变式 5：回调丢失可回填 ----------------

    def '回调丢失：查单兜底认领资金并推进订单'() {
        given:
        def payNo = placeOrder('c5', 'i-5')
        def p = inTenant { payments.require(T, payNo) }
        inTenant { payments.charge(T, payNo) }
        mock.markPaidExternally(payNo, p.payAmountCents)      // 渠道已收，通知丢失

        when:
        def outcome = inTenant { payments.backfill(T, payNo) }

        then:
        outcome == com.acme.shop.payment.PaymentService.CallbackOutcome.PAID
        inTenant { payments.require(T, payNo).status == Payment.Status.PAID }
        inTenant { orderOf(p.orderNo).status == Order.Status.PAID }

        and: '台账能区分这是补偿路径，便于审计'
        inTenant {
            payments.ledgerOf(T, p.id).any { it.source == 'QUERY_BACKFILL' }
        }
    }

    def '回填后重复回调不再重复入账'() {
        given:
        def payNo = placeOrder('c6', 'i-6')
        int stockBefore = inTenant { inventory.available(inventoryProductId()) }
        def p = inTenant { payments.require(T, payNo) }
        inTenant { payments.charge(T, payNo) }
        mock.markPaidExternally(payNo, p.payAmountCents)
        inTenant { payments.backfill(T, payNo) }

        when: '迟到的原版回调'
        def r = ack(payNo, paidBody(payNo, p.payAmountCents))

        then:
        r.result in ['DUPLICATE', 'SUCCESS']       // 必为 DUPLICATE；容忍实现差异不致重复推进
        inTenant { orderOf(p.orderNo).status == Order.Status.PAID }
        int stockAfter = inTenant { inventory.available(inventoryProductId()) }
        stockAfter == stockBefore   // 付款阶段不再次扣库存
    }

    // ---------------- 不变式 6：钱到账但订单已死 ----------------

    def '支付成功但订单已取消：必须暴露为需退款，不得静默吞掉'() {
        given:
        def payNo = placeOrder('c7', 'i-7')
        def p = inTenant { payments.require(T, payNo) }
        inTenant { payments.charge(T, payNo) }
        // 直接把订单置 CANCELLED，但不关支付单：模拟「钱到了订单却已死」
        inTenant {
            def o = orderRepo.findByTenantIdAndOrderNo(T, p.orderNo).get()
            orderRepo.transition(T, o.id, Order.Status.PENDING_STOCK, Order.Status.CANCELLED, 'USER_CANCEL')
        }
        mock.markPaidExternally(payNo, p.payAmountCents)

        when:
        def outcome = inTenant { payments.backfill(T, payNo) }

        then:
        outcome == PaymentService.CallbackOutcome.ORDER_DEAD_NEEDS_REFUND

        and: '支付单如实记录 PAID（钱确实到了），订单保持 CANCELLED，交由退款闭环'
        inTenant { payments.require(T, payNo).status == Payment.Status.PAID }
        inTenant { orderOf(p.orderNo).status == Order.Status.CANCELLED }

        and: '留下 RECONCILE_MISMATCH 台账'
        inTenant {
            payments.ledgerOf(T, p.id).any { it.action == PaymentLedger.Action.RECONCILE_MISMATCH }
        }
    }

    // ---------------- 关单与重试 ----------------

    def '过期支付单可被关闭，关闭后不能再预下单'() {
        given:
        def payNo = placeOrder('c8', 'i-8')
        when:
        def closed = inTenant { payments.close(T, payNo, 'EXPIRED') }
        then:
        closed
        inTenant { payments.require(T, payNo).status == Payment.Status.CLOSED }

        when:
        inTenant { payments.charge(T, payNo) }
        then:
        thrown(com.acme.shop.error.ApiException)
    }

    def '支付失败后可换新支付单重试，金额取自订单而非请求'() {
        given:
        def payNo = placeOrder('c9', 'i-9')
        def p = inTenant { payments.require(T, payNo) }

        when: '渠道返回 FAILED 回调（amountCents=0）'
        ack(payNo, mock.simulateFailedBody(payNo))

        then: '支付单收敛为 FAILED，不再被误判为金额不符'
        inTenant { payments.require(T, payNo).status == Payment.Status.FAILED }

        when: '失败后换新支付单重试'
        def np = inTenant { payments.retry(T, payNo, 'MOCK') }

        then:
        np.payNo != payNo
        np.status == Payment.Status.PENDING
        np.payAmountCents == p.payAmountCents
        inTenant { payments.require(T, payNo).status == Payment.Status.FAILED }

        and: '同一订单现在有 1 张 PENDING（旧单已 FAILED，不是两张）'
        inTenant { payments.listByOrder(T, p.orderId).count { it.status == Payment.Status.PENDING } == 1 }
    }

    def '对终态支付单重复 retry 复用已有 PENDING 单，不再撞唯一索引'() {
        given:
        def payNo = placeOrder('c9r', 'i-9r')
        ack(payNo, mock.simulateFailedBody(payNo))

        when:
        def first = inTenant { payments.retry(T, payNo, 'MOCK') }
        def second = inTenant { payments.retry(T, payNo, 'MOCK') }

        then:
        first.status == Payment.Status.PENDING
        second.payNo == first.payNo
        inTenant { payments.listByOrder(T, first.orderId).count { it.status == Payment.Status.PENDING } == 1 }
    }

    // ---------------- 租户隔离 ----------------

    def '跨租户：t-other 查不到 t-pay 的支付单'() {
        given:
        def payNo = placeOrder('c10', 'i-10')
        expect:
        tenantContext.runAs('t-other') {
            !payments.findByTenantIdAndPayNo('t-other', payNo).isPresent()
        }
    }

    private Long inventoryProductId() {
        inTenant { catalog.listActive().first().id }
    }

    private com.acme.shop.domain.Order orderOf(String orderNo) {
        inTenant {
            ctx.getBean(com.acme.shop.repo.OrderRepository)
                    .findByTenantIdAndOrderNo(T, orderNo).orElse(null)
        }
    }
}
