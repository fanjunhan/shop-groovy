package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.error.ApiException
import com.acme.shop.payment.Payment
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.Refund
import com.acme.shop.payment.channel.MockChannel
import com.acme.shop.payment.channel.RefundRequest
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.StockReservationRepository
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderService
import com.acme.shop.tenancy.TenantContext
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 本轮 5 个 Blocker 的定向回归：
 *  1) 匿名退款回调鉴权放行；2) 主链路支付单号高熵；
 *  3) charge 并发 CAS 占位；4) retry 已支付保护；5) 库存跨桶预留。
 */
@MicronautTest(transactional = false)
class BlockerFixSpec extends Specification {

    private static final String T = 't-blkr'
    private static final String SKU = 'BLKR-SKU'
    private static final long PRICE = 1000L

    @Inject TenantContext tenantContext
    @Inject CatalogService catalog
    @Inject InventoryService inventory
    @Inject com.acme.shop.service.CartService cart
    @Inject OrderService orders
    @Inject PaymentService payments
    @Inject MockChannel mockChannel
    @Inject PaymentRepository paymentRepo
    @Inject RefundRepository refundRepo
    @Inject OrderRepository orderRepo
    @Inject StockReservationRepository reservationRepo
    @Inject @Client('/') HttpClient httpClient

    def setup() {
        tenantContext.runAs(T) {
            def p = catalog.listActive().find { it.sku == SKU }
            if (p == null) p = catalog.create(SKU, 'Blocker 回归商品', PRICE)
            // 10 桶 × 5 件 = 50，专门覆盖「总量足、单桶不足」
            inventory.seed(T, p.id, 50)
        }
    }

    private <R> R inTenant(Closure<R> c) { tenantContext.runAs(T, c) }

    private Long productId() {
        inTenant { catalog.listActive().find { it.sku == SKU }.id }
    }

    private CreateOrderResponse newOrder(String uid, int qty, String key) {
        inTenant {
            cart.addItem(T, uid, SKU, qty)
            orders.create(T, uid, key)
        }
    }

    private Long orderIdOf(CreateOrderResponse r) {
        orderRepo.findByTenantIdAndOrderNo(T, r.orderNo).get().id
    }

    private void paySuccessfully(CreateOrderResponse r, long amountCents) {
        String body = groovy.json.JsonOutput.toJson([
                eventId: 'EVT-' + UUID.randomUUID(), outTradeNo: r.payNo,
                status: 'SUCCESS', amountCents: amountCents,
                paidAt: System.currentTimeMillis()])
        def resp = httpClient.toBlocking().exchange(
                HttpRequest.POST('/api/payments/notify/MOCK', body)
                        .header('X-Mock-Sign', mockChannel.signCallback(body)))
        assert resp.status.code == 200
    }

    def 'Blocker2：主下单链路与重试链路共用高熵支付单号，同秒无碰撞'() {
        when:
        def nos = (1..50).collect { PaymentService.generatePayNo() }
        def order = newOrder('u-b2', 1, 'idem-b2-' + UUID.randomUUID())

        then:
        nos.unique().size() == 50
        nos.every { it ==~ /^PAY\d{10}[0-9A-F]{16}$/ }
        order.payNo ==~ /^PAY\d{10}[0-9A-F]{16}$/
    }

    def 'Blocker1：匿名退款回调不带租户头也能验签、反查租户并完成入账'() {
        given:
        def order = newOrder('u-b1', 1, 'idem-b1-' + UUID.randomUUID())
        paySuccessfully(order, PRICE)

        String refundNo = 'RF-B1-' + UUID.randomUUID().toString().replace('-', '').take(12)
        // 渠道侧登记该退款单，模拟渠道先受理、异步通知回平台
        def chRefund = mockChannel.refund(new RefundRequest(tenantId: T, refundNo: refundNo,
                payNo: order.payNo, amountCents: PRICE, currency: 'CNY', reason: 'test'))

        inTenant {
            def o = orderRepo.findByTenantIdAndOrderNo(T, order.orderNo).get()
            def p = paymentRepo.findByTenantIdAndPayNo(T, order.payNo).get()
            assert orderRepo.transition(T, o.id, Order.Status.PAID, Order.Status.REFUNDING, null) == 1
            refundRepo.save(new Refund(tenantId: T, refundNo: refundNo, orderId: o.id,
                    orderNo: o.orderNo, paymentId: p.id, payNo: p.payNo, customerId: 'u-b1',
                    amountCents: p.payAmountCents, currency: p.currency, channel: p.channel,
                    status: Refund.Status.PENDING, reason: 'test'))
        }
        String body = groovy.json.JsonOutput.toJson([
                refundNo: refundNo, status: 'SUCCEEDED', channelRefundNo: chRefund.channelRefundNo,
                amountCents: PRICE])
        String sign = mockChannel.signCallback(body)

        when: '刻意不带 X-Tenant-Id 与 Authorization'
        def resp = httpClient.toBlocking().exchange(
                HttpRequest.POST('/api/refunds/notify/MOCK', body).header('X-Mock-Sign', sign))

        then: '不再是 401，且按 refundNo 反查租户后成功收敛退款单'
        resp.status.code == 200
        resp.getBody(Map).get().code == 'OK'
        refundRepo.findByRefundNo(refundNo).get().status == Refund.Status.SUCCEEDED
    }

    def 'Blocker4：订单已支付后 retry 被拒绝，不产生新的待支付单'() {
        given:
        def order = newOrder('u-b4', 1, 'idem-b4-' + UUID.randomUUID())
        paySuccessfully(order, PRICE)
        Long oid = orderIdOf(order)

        when:
        payments.retry(T, order.payNo, null)

        then:
        def e = thrown(ApiException.Conflict)
        e.code == 'ORDER_STATE_INVALID'
        paymentRepo.countPendingByOrder(T, oid) == 0
    }

    def 'Blocker3：并发 charge 只有一个请求进入渠道，交易号唯一且无占位残留'() {
        given:
        def order = newOrder('u-b3', 1, 'idem-b3-' + UUID.randomUUID())
        def pool = Executors.newFixedThreadPool(2)
        def latch = new CountDownLatch(1)
        def tasks = (1..2).collect {
            pool.submit({ ->
                latch.await()
                try { payments.charge(T, order.payNo) } catch (ApiException.Conflict ignored) { null }
            } as Callable)
        }

        when:
        latch.countDown()
        def results = tasks.collect { it.get(15, TimeUnit.SECONDS) }
        pool.shutdown()

        then:
        def ok = results.findAll { it != null }
        ok.size() >= 1
        ok*.channelTradeNo.unique().size() == 1
        ok[0].channelTradeNo.startsWith('MOCK-T')
        def p = paymentRepo.findByTenantIdAndPayNo(T, order.payNo).get()
        p.channelTradeNo == ok[0].channelTradeNo
        !Payment.isChargeClaim(p.channelTradeNo)
        // 冲突方重试应幂等返回同一个渠道交易号，不重复调渠道
        payments.charge(T, order.payNo).channelTradeNo == ok[0].channelTradeNo
    }

    def 'Blocker5：单桶不足但总量足够时跨桶预留，预留记录按桶可完整释放与拦截超量'() {
        given:
        Long pid = productId()

        when: '每桶 5 件，一次买 8 件'
        def slices = inventory.reserveBuckets(T, pid, 8)

        then:
        slices.size() >= 2
        slices*.qty.sum() == 8
        slices.every { it.qty <= 5 }
        inventory.available(T, pid) == 42

        when: '按切片释放'
        slices.each { inventory.release(T, pid, it.bucket, it.qty) }

        then:
        inventory.available(T, pid) == 50

        when: '真实下单 8 件，生成多条按桶预留'
        def order = newOrder('u-b5', 8, 'idem-b5-' + UUID.randomUUID())

        then:
        def rs = reservationRepo.findByTenantIdAndOrderId(T, orderIdOf(order))
        rs.size() >= 2
        rs*.qty.sum() == 8
        inventory.available(T, pid) == 42

        when: '总量不足 51 件仍应拒绝'
        inventory.reserveBuckets(T, pid, 51)

        then:
        def e = thrown(ApiException.Conflict)
        e.code == 'INSUFFICIENT_STOCK'
    }
}
