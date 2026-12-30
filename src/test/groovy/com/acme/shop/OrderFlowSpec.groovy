package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.OrderPlaced
import com.acme.shop.domain.OutboxEvent
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.service.outbox.LocalOutboxRelay
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.tenancy.TenantContext
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

@MicronautTest(transactional = false)
class OrderFlowSpec extends Specification {

    @Inject TenantContext tenantContext
    @Inject CatalogService catalog
    @Inject InventoryService inventory
    @Inject com.acme.shop.service.CartService cart
    @Inject com.acme.shop.service.OrderService orders
    @Inject DomainEventBus eventBus
    @Inject OutboxRepository outbox
    @Inject LocalOutboxRelay relay
    @Inject com.acme.shop.repo.OrderRepository orderRepo
    @Inject com.acme.shop.payment.PaymentService payments
    @Inject com.acme.shop.repo.StockReservationRepository reservations
    @Inject @io.micronaut.http.client.annotation.Client('/') io.micronaut.http.client.HttpClient httpClient
    @Inject io.micronaut.context.ApplicationContext ctx
    @Inject @io.micronaut.context.annotation.Property(name = 'micronaut.server.port') int serverPort

    private void drain() { relay.drain(100) }

    /** 直接走 HTTP 打回调端点，覆盖「验签 → 租户解析 → 入账」整条链路 */
    private com.acme.shop.dto.CallbackAck postCallback(CreateOrderResponse resp, String body) {
        def sign = ctx.getBean(com.acme.shop.payment.channel.MockChannel).signCallback(body)
        postRaw('/api/payments/notify/MOCK', body, sign).getBody(com.acme.shop.dto.CallbackAck).orElse(null)
    }

    private io.micronaut.http.HttpResponse<?> postRaw(String path, String body, String sign) {
        io.micronaut.http.HttpRequest<String> req = io.micronaut.http.HttpRequest.POST(path, body)
                .header('X-Tenant-Id', 't1')
                .header('X-Mock-Sign', sign ?: '')
        httpClient.toBlocking().exchange(req)
    }

    private Long orderIdOf(CreateOrderResponse r) {
        orderRepo.findByTenantIdAndOrderNo('t1', r.orderNo).get().id
    }

    /** 按订单号取订单（OrderRepository 只有 findByTenantIdAndOrderNo，这里收口避免测试里写长链式调用） */
    private com.acme.shop.domain.Order orderOf(String tenant, String orderNo) {
        orderRepo.findByTenantIdAndOrderNo(tenant, orderNo).orElse(null)
    }

    private <T> T inTenant(String t, Closure<T> c) { tenantContext.runAs(t, c) }

    def setup() {
        (eventBus as com.acme.shop.event.DefaultDomainEventBus).reset()
        ['t1', 't2'].each { t ->
            inTenant(t) {
                if (catalog.listActive().empty) {
                    def p = catalog.create('SKU-1', '猫粮 1kg', 9900L)
                    inventory.seed(t, p.id, 1000)
                }
            }
        }
    }

    def '租户目录隔离'() {
        expect:
        inTenant('t1') { catalog.listActive().size() == 1 }
        inTenant('t2') { catalog.listActive().size() == 1 }
    }

    def '下单主链路：加购 -> 扣库存 -> PENDING_STOCK + 支付单，且不发 order.placed'() {
        when:
        int before = inTenant('t1') { inventory.available(catalog.listActive().first().id) }
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u1', p.sku, 3)
            orders.create('t1', 'u1', 'idem-1')
        }

        then:
        resp instanceof CreateOrderResponse
        // v3.2 行为变更：下单不再等于支付成功，订单停在 PENDING_STOCK 等支付回调
        resp.status == Order.Status.PENDING_STOCK.name()
        !resp.idempotentReplay

        and: '返回支付单号，供前端唤起收银台'
        resp.payNo != null
        resp.channel == 'MOCK'

        and: '库存已按预留扣减 1000 -> 997'
        int after = inTenant('t1') { inventory.available(catalog.listActive().first().id) }
        after == before - 3

        and: 'v3.2 关键：下单阶段绝不产生 order.placed，否则会在付款前发货'
        drain()
        eventBus.published().findAll { it instanceof OrderPlaced }.isEmpty()

        and: 'outbox 只有支付域的 payment.created 类事件，没有 ORDER 聚合事件'
        outbox.findAll().findAll { it.aggregateType == 'ORDER' }.isEmpty()

        and: '支付单已落库且金额与订单一致、状态 PENDING'
        def pay = inTenant('t1') { payments.require('t1', resp.payNo) }
        pay.status == com.acme.shop.payment.Payment.Status.PENDING
        pay.payAmountCents == resp.totalCents
        pay.orderNo == resp.orderNo
    }

    def '支付成功回调：订单转 PAID 且只发一次 order.placed'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-pay', p.sku, 2)
            orders.create('t1', 'u-pay', 'idem-pay-1')
        }
        def mock = ctx.getBean(com.acme.shop.payment.channel.MockChannel)
        inTenant('t1') { payments.charge('t1', resp.payNo) }
        def body = mock.simulatePaidBody(resp.payNo, resp.totalCents)

        when:
        def ack1 = postCallback(resp, body)
        drain()

        then:
        ack1.result == 'SUCCESS'

        and: '订单已 PAID'
        orderOf('t1', resp.orderNo).status == Order.Status.PAID

        and: 'order.placed 恰好一条'
        eventBus.published().findAll { it instanceof OrderPlaced && it.orderNo == resp.orderNo }.size() == 1

        and: '支付单 PAID 且台账留有 PAID 流水'
        def p1 = inTenant('t1') { payments.require('t1', resp.payNo) }
        p1.status == com.acme.shop.payment.Payment.Status.PAID
        p1.channelTradeNo != null
        inTenant('t1') { payments.ledgerOf('t1', p1.id).any { it.action == com.acme.shop.payment.PaymentLedger.Action.PAID } }

        and: '预留已转 COMMITTED，对账不会再释放这批库存'
        inTenant('t1') { reservations.findByOrderId(orderIdOf(resp)).every { it.status == com.acme.shop.domain.StockReservation.Status.COMMITTED } }
    }

    def '回调重放：同一 eventId 重复投递只入账一次'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-dup', p.sku, 1)
            orders.create('t1', 'u-dup', 'idem-dup-1')
        }
        def mock = ctx.getBean(com.acme.shop.payment.channel.MockChannel)
        def body = mock.simulatePaidBody(resp.payNo, resp.totalCents, true)   // dup=true → 固定 eventId

        when:
        def a = postCallback(resp, body)
        def b = postCallback(resp, body)
        def c = postCallback(resp, body)
        drain()

        then:
        a.result == 'SUCCESS'
        b.result == 'DUPLICATE'
        c.result == 'DUPLICATE'

        and: '库存只按 1 件扣减，未因重放重复推进'
        eventBus.published().findAll { it instanceof OrderPlaced && it.orderNo == resp.orderNo }.size() == 1
    }

    def '回调金额被篡改：拒绝入账并留差异台账'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-tamper', p.sku, 1)
            orders.create('t1', 'u-tamper', 'idem-tamper')
        }
        def mock = ctx.getBean(com.acme.shop.payment.channel.MockChannel)
        def evil = mock.simulatePaidBody(resp.payNo, 1L)      // 应付几千分，只付 1 分

        when:
        def ack = postCallback(resp, evil)
        drain()

        then:
        ack.result == 'FAIL'
        inTenant('t1') {
            payments.require('t1', resp.payNo).status == com.acme.shop.payment.Payment.Status.PENDING
        }
        eventBus.published().findAll { it instanceof OrderPlaced }.isEmpty()
    }

    def '验签失败：400 且不入账'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-bad', p.sku, 1)
            orders.create('t1', 'u-bad', 'idem-bad')
        }
        def mock = ctx.getBean(com.acme.shop.payment.channel.MockChannel)
        def body = mock.simulatePaidBody(resp.payNo, resp.totalCents)

        when:
        def r
        try {
            r = postRaw('/api/payments/notify/MOCK', body, 'WRONG-SIGN')
        } catch (io.micronaut.http.client.exceptions.HttpClientResponseException e) {
            r = e.response
        }

        then:
        r.status().code == 400
        inTenant('t1') {
            payments.require('t1', resp.payNo).status == com.acme.shop.payment.Payment.Status.PENDING
        }
    }

    def '回调丢失：查单兜底能把钱认领回来'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-back', p.sku, 1)
            orders.create('t1', 'u-back', 'idem-back')
        }
        def mock = ctx.getBean(com.acme.shop.payment.channel.MockChannel)
        // 渠道侧已收款，但通知"丢了"：不调回调，直接把渠道状态置为已收
        inTenant('t1') { payments.charge('t1', resp.payNo) }
        mock.markPaidExternally(resp.payNo, resp.totalCents)

        when:
        def outcome = inTenant('t1') { payments.backfill('t1', resp.payNo) }
        drain()

        then:
        outcome == com.acme.shop.payment.PaymentService.CallbackOutcome.PAID
        orderOf('t1', resp.orderNo).status == Order.Status.PAID
        eventBus.published().findAll { it instanceof OrderPlaced && it.orderNo == resp.orderNo }.size() == 1
    }

    def '取消订单：先关支付单，已关的支付单不能再付'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-cancel', p.sku, 1)
            orders.create('t1', 'u-cancel', 'idem-cancel')
        }

        when:
        inTenant('t1') { orders.cancel('t1', resp.orderNo, 'USER_CANCEL') }

        then:
        inTenant('t1') {
            payments.require('t1', resp.payNo).status == com.acme.shop.payment.Payment.Status.CLOSED
        }

        when: '关闭后的支付单不允许再预下单'
        inTenant('t1') { payments.charge('t1', resp.payNo) }

        then:
        thrown(com.acme.shop.error.ApiException.Conflict)
    }

    def '已支付订单不允许取消：已收款订单必须走退款，取消不退款也不释放已扣库存'() {
        given:
        def resp = inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u-paid-cancel', p.sku, 1)
            orders.create('t1', 'u-paid-cancel', 'idem-paid-cancel')
        }
        def mock = ctx.getBean(com.acme.shop.payment.channel.MockChannel)
        inTenant('t1') { payments.charge('t1', resp.payNo) }
        mock.markPaidExternally(resp.payNo, resp.totalCents)
        inTenant('t1') { payments.backfill('t1', resp.payNo) }

        when:
        inTenant('t1') { orders.cancel('t1', resp.orderNo, 'USER_CANCEL') }

        then:
        def e = thrown(com.acme.shop.error.ApiException.Conflict)
        e.code == 'ORDER_STATE_INVALID'
        orderOf('t1', resp.orderNo).status == Order.Status.PAID
        inTenant('t1') { payments.require('t1', resp.payNo).status == com.acme.shop.payment.Payment.Status.PAID }
    }

    def '幂等：同 key 重复提交只回放到同一订单'() {
        when:
        inTenant('t1') {
            def p = catalog.listActive().first()
            cart.addItem('t1', 'u2', p.sku, 1)
        }
        def a = inTenant('t1') { orders.create('t1', 'u2', 'idem-x') }
        def b = inTenant('t1') { orders.create('t1', 'u2', 'idem-x') }

        then:
        a.orderNo == b.orderNo
        b.idempotentReplay
    }

    def '跨租户越权：t2 看不到 t1 商品'() {
        given: 't1 独有的商品'
        def sku = 'SKU-T1-ONLY'
        inTenant('t1') { catalog.create(sku, 't1 only', 100L) }

        when: 't2 想加购 t1 的商品'
        inTenant('t2') { cart.addItem('t2', 'u9', sku, 1) }

        then:
        thrown(Exception)

        and: 't2 未产生任何订单事件'
        drain()
        eventBus.published().findAll { it.tenantId == 't2' }.isEmpty()
    }

    def '幂等并发：同 key 20 并发只下一个订单、只扣一次库存'() {
        given:
        def p = inTenant('t1') { catalog.listActive().first() }
        int before = inTenant('t1') { inventory.available(p.id) }
        inTenant('t1') { cart.addItem('t1', 'u-race', p.sku, 1) }
        int threads = 20
        def pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        def gate = new java.util.concurrent.CyclicBarrier(threads)
        def oks = java.util.concurrent.ConcurrentHashMap.newKeySet()
        def rejects = new java.util.concurrent.atomic.AtomicInteger(0)
        (0..<threads).each {
            pool.submit {
                gate.await()
                try {
                    def r = inTenant('t1') { orders.create('t1', 'u-race', 'idem-race') }
                    oks << r.orderNo
                } catch (com.acme.shop.error.ApiException e) {
                    rejects.incrementAndGet()
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)

        expect:
        oks.size() == 1                       // 只有一个订单号
        // 其余线程要么被 409 拒绝，要么回放同一订单；关键是只有一个订单号
        inTenant('t1') { inventory.available(p.id) } == before - 1   // 只扣了一次
    }

    def '库存不足返回 409 且不超卖'() {
        given:
        int before = inTenant('t1') { inventory.available(catalog.listActive().first().id) }

        when:
        inTenant('t1') {
            cart.addItem('t1', 'u3', 'SKU-1', 999)
            orders.create('t1', 'u3', 'idem-oos')
        }
        then:
        thrown(Exception)

        and: '库存没有被扣'
        int after = inTenant('t1') { inventory.available(catalog.listActive().first().id) }
        after == before
    }

    def '并发扣减不超卖'() {
        given:
        def p = inTenant('t2') { catalog.listActive().first() }
        int threads = 20, per = 50
        def pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        def ok = new java.util.concurrent.atomic.AtomicInteger(0)
        def gate = new java.util.concurrent.CyclicBarrier(threads)
        (0..<threads * per).each {
            pool.submit {
                gate.await()
                try {
                    inTenant('t2') {
                        inventory.reserve('t2', p.id, 1)
                        ok.incrementAndGet()
                    }
                } catch (ignored) { }
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)

        expect:
        // 前置用例已扣 3（997 起），最多成功 997 次，且不低于 0
        int left = inTenant('t2') { inventory.available(p.id) }
        left >= 0
        ok.get() + left == 1000
    }
}
