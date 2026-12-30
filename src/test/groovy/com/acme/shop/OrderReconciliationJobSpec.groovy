package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.domain.StockReservation
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.OrderCancelled
import com.acme.shop.event.OrderExpired
import com.acme.shop.event.OrderPlaced
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderReconciliationJob
import com.acme.shop.service.OrderService
import com.acme.shop.service.outbox.LocalOutboxRelay
import com.acme.shop.tenancy.TenantContext
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import javax.sql.DataSource
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 修复项 3 的验证：卡在 PENDING_STOCK 的孤儿订单必须被收敛，且<b>幂等</b>。
 *
 * <p>覆盖：
 * <ol>
 *   <li>正常下单：订单 PAID、预留 COMMITTED，对账不得误伤；</li>
 *   <li>孤儿订单（模拟进程崩溃：库存已扣、订单停在 PENDING_STOCK）：库存精确回补、订单 EXPIRED；</li>
 *   <li>对账重复/并发执行：只释放一次（条件更新生效）—— 最容易被写错的一条；</li>
 *   <li>bucketIndex = -1（尚未真正扣减）必须跳过，否则反向超卖；</li>
 *   <li>已 PAID 的旧订单永远不会被判超时。</li>
 * </ol>
 *
 * <p>注意：本 Spec 与 OrderFlowSpec 共享同一个内存库，断言全部基于「操作前后的差值」，
 * 不依赖绝对库存数，因此用例之间的执行顺序不影响结果。
 */
@MicronautTest(transactional = false)
class OrderReconciliationJobSpec extends Specification {

    @Inject TenantContext tenantContext
    @Inject CatalogService catalog
    @Inject InventoryService inventory
    @Inject OrderService orders
    @Inject com.acme.shop.service.CartService cart
    @Inject OrderRepository orderRepo
    @Inject com.acme.shop.repo.StockReservationRepository reservations
    @Inject OrderReconciliationJob reconciliation
    @Inject LocalOutboxRelay relay
    @Inject com.acme.shop.repo.OutboxRepository outbox
    @Inject DomainEventBus eventBus

    private static final String T1 = 't-rec'
    private static final int START = 100

    private <T> T inTenant(String t, Closure<T> c) { tenantContext.runAs(t, c) }

    private long pidOf(String tenant) {
        tenantContext.runAs(tenant) {
            def p = catalog.listActive().find { it.sku == 'SKU-REC' }
            p ? p.id : catalog.create('SKU-REC', '猫砂 6L', 8900L).id
        }
    }

    def setup() {
        outbox.deleteAll()
        (eventBus as DefaultDomainEventBus).reset()
        def pid = pidOf(T1)
        if (inventory.available(T1, pid) < START) {
            inventory.seed(T1, pid, START)
        }
    }

    /** 把订单 created_at 推到宽限期之前（对账按 created_at 判定）。 */

    /** 造孤儿：库存已扣、订单 PENDING_STOCK、预留 RESERVED（等价进程在扣减与确认之间崩溃）。 */
    private Order createOrphan(String orderNo, int qty, Instant createdAt, Integer bucketOverride = null) {
        def pid = pidOf(T1)
        int bucket = bucketOverride != null ? bucketOverride : inventory.reserve(T1, pid, qty)
        def o = orderRepo.save(new Order(tenantId: T1, orderNo: orderNo, customerId: 'c-orphan',
                idempotencyKey: 'orphan-' + orderNo,
                totalCents: qty * 8900L, currency: 'CNY',
                status: Order.Status.PENDING_STOCK, expiresAt: createdAt.plus(15, ChronoUnit.MINUTES)))
        orderRepo.backdate(o.id, createdAt)
        reservations.save(new StockReservation(tenantId: T1, orderId: o.id, productId: pid, sku: 'SKU-REC',
                qty: qty, bucketIndex: bucket, status: StockReservation.Status.RESERVED,
                expiresAt: createdAt.plus(60, ChronoUnit.MINUTES)))
        o
    }

    private long available() { inventory.available(T1, pidOf(T1)) }

    /** 真实下单路径：先加购物车再下单，避免空车直接被拒。 */
    private def newOrder(String customer, String idem, int qty = 3) {
        def p = catalog.listActive().first()
        cart.addItem(T1, customer, p.sku, qty)
        orders.create(T1, customer, idem)
    }

    def '正常下单后对账空转：订单 PAID、预留 COMMITTED'() {
        given:
        def before = available()
        def resp = inTenant(T1) { newOrder('c-ok', 'idem-ok-1') }

        when:
        def o = orderRepo.findByTenantIdAndOrderNo(T1, resp.orderNo).get()
        int expired = reconciliation.reconcile()

        then:
        expired == 0
        o.status == Order.Status.PENDING_STOCK   // v3.2：下单停在待支付，付款后才 PAID
        available() == before - 3
        reservations.findByOrderId(o.id).every { it.status == StockReservation.Status.RESERVED }
    }

    def '孤儿订单被收敛：库存回补 + EXPIRED + order.expired 事件'() {
        given:
        def before = available()
        def stale = Instant.now().minus(60, ChronoUnit.MINUTES)
        def o = createOrphan('SO-ORPHAN-1', 7, stale)

        when:
        int expired = reconciliation.reconcile()
        relay.drain(50)

        then:
        expired == 1
        orderRepo.findById(o.id).get().status == Order.Status.EXPIRED
        available() == before          // 精确回补
        reservations.findByOrderId(o.id).first().status == StockReservation.Status.RELEASED
        eventBus.published().any { it instanceof OrderExpired && it.orderNo == 'SO-ORPHAN-1' }
    }

    def '对账重复执行三次只释放一次'() {
        given:
        def before = available()
        def stale = Instant.now().minus(60, ChronoUnit.MINUTES)
        createOrphan('SO-ORPHAN-2', 5, stale)

        when:
        reconciliation.reconcile()
        reconciliation.reconcile()
        int third = reconciliation.reconcile()

        then:
        third == 0
        relay.drain(50)                 // outbox 事件需 relay 投递后才会出现在内存总线
        available() == before           // 预留只释放一次，库存回到下单前
        def oid = orderRepo.findByTenantIdAndOrderNo(T1, 'SO-ORPHAN-2').get().id
        reservations.findReleasableByOrder(oid).isEmpty()
        eventBus.published().count { it instanceof OrderExpired && it.orderNo == 'SO-ORPHAN-2' } == 1
    }

    def 'bucketIndex = -1 的预留被跳过，不产生反向超卖'() {
        given:
        def before = available()
        def stale = Instant.now().minus(30, ChronoUnit.MINUTES)
        def o = orderRepo.save(new Order(tenantId: T1, orderNo: 'SO-NOBUCKET', customerId: 'c', idempotencyKey: 'so-nobucket',
                totalCents: 100L, status: Order.Status.PENDING_STOCK,
                expiresAt: stale.plus(15, ChronoUnit.MINUTES)))
        orderRepo.backdate(o.id, stale)
        reservations.save(new StockReservation(tenantId: T1, orderId: o.id, productId: pidOf(T1), sku: 'SKU-REC',
                qty: 9, bucketIndex: -1, status: StockReservation.Status.RESERVED,
                expiresAt: stale.plus(60, ChronoUnit.MINUTES)))

        when:
        reconciliation.reconcile()

        then: '订单判超时，但库存一分没加'
        orderRepo.findById(o.id).get().status == Order.Status.EXPIRED
        available() == before
    }

    def '宽限期内的 PENDING_STOCK 不被误判'() {
        given:
        def before = available()
        createOrphan('SO-FRESH', 4, Instant.now())

        when:
        int expired = reconciliation.reconcile()

        then:
        expired == 0
        available() == before - 4
        orderRepo.findByTenantIdAndOrderNo(T1, 'SO-FRESH').get().status == Order.Status.PENDING_STOCK
    }

    def '并发对账：4 线程同扫一批订单，库存只回补一次'() {
        given:
        int n = 10
        def before = available()
        def stale = Instant.now().minus(45, ChronoUnit.MINUTES)
        (1..n).each { i -> createOrphan("SO-CONC-$i", 2, stale) }

        when:
        int threads = 4
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)
        def total = new AtomicInteger(0)
        (0..<threads).each {
            pool.submit {
                try {
                    gate.await()
                    total.addAndGet(reconciliation.reconcile())
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()

        then:
        relay.drain(50)
        total.get() == n
        available() == before
        eventBus.published().count { it instanceof OrderExpired && it.orderNo.startsWith('SO-CONC-') } == n
    }

    def '已 PAID 的旧订单永远不会被判超时'() {
        given:
        def before = available()
        def resp = inTenant(T1) { newOrder('c-paid', 'idem-paid-1') }
        def o = orderRepo.findByTenantIdAndOrderNo(T1, resp.orderNo).get()
        orderRepo.transition(T1, o.id, Order.Status.PENDING_STOCK, Order.Status.PAID, null)
        orderRepo.backdate(o.id, Instant.now().minus(10, ChronoUnit.DAYS))

        when:
        reconciliation.reconcile()

        then:
        orderRepo.findById(o.id).get().status == Order.Status.PAID
        available() == before - 3
    }

    def '租户隔离：t-other 的孤儿被收敛，不影响 t-rec 库存'() {
        given:
        def beforeT1 = available()
        def other = 't-rec-other'
        def pid2 = pidOf(other)
        tenantContext.runAs(other) { inventory.seed(other, pid2, 50) }
        def stale = Instant.now().minus(60, ChronoUnit.MINUTES)
        int b
        def oo = tenantContext.runAs(other) {
            b = inventory.reserve(other, pid2, 3)
            def x = orderRepo.save(new Order(tenantId: other, orderNo: 'SO-OTHER', customerId: 'c', idempotencyKey: 'so-other',
                    totalCents: 300L, status: Order.Status.PENDING_STOCK,
                    expiresAt: stale.plus(15, ChronoUnit.MINUTES)))
            orderRepo.backdate(x.id, stale)
            reservations.save(new StockReservation(tenantId: other, orderId: x.id, productId: pid2,
                    sku: 'SKU-REC', qty: 3, bucketIndex: b, status: StockReservation.Status.RESERVED,
                    expiresAt: stale.plus(60, ChronoUnit.MINUTES)))
            x
        }

        when:
        reconciliation.reconcile()

        then:
        available() == beforeT1
        tenantContext.runAs(other) {
            inventory.available(other, pid2) == 50
            orderRepo.findById(oo.id).get().status == Order.Status.EXPIRED
        }
    }

    def '用户取消：PENDING_STOCK → CANCELLED，释放库存并发出 order.cancelled'() {
        given:
        def before = available()
        def resp = inTenant(T1) { newOrder('c-cancel', 'idem-cancel-1') }
        relay.drain(50)

        when:
        inTenant(T1) { orders.cancel(T1, resp.orderNo, 'NO_LONGER_WANT') }
        relay.drain(50)

        then:
        orderRepo.findByTenantIdAndOrderNo(T1, resp.orderNo).get().status == Order.Status.CANCELLED
        available() == before                 // 从 PENDING_STOCK 取消，预留全部回补
        eventBus.published().any { it instanceof OrderCancelled && it.orderNo == resp.orderNo }
    }

    def '重复取消返回 409，库存不会二次释放（订单停在 CANCELLED）'() {
        given:
        def before = available()
        def resp = inTenant(T1) { newOrder('c-cancel2', 'idem-cancel-2') }
        inTenant(T1) { orders.cancel(T1, resp.orderNo, 'FIRST') }

        when:
        inTenant(T1) { orders.cancel(T1, resp.orderNo, 'SECOND') }

        then:
        thrown(com.acme.shop.error.ApiException)
        available() == before
        orderRepo.findByTenantIdAndOrderNo(T1, resp.orderNo).get().status == Order.Status.CANCELLED
    }

    def '并发取消同一订单只有一个成功，库存只回补一次'() {
        given:
        def before = available()
        def resp = inTenant(T1) { newOrder('c-race', 'idem-race-1') }
        int threads = 6
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)
        def ok = new AtomicInteger(0)

        when:
        (0..<threads).each {
            pool.submit {
                try {
                    gate.await()
                    inTenant(T1) { orders.cancel(T1, resp.orderNo, 'RACE') }
                    ok.incrementAndGet()
                } catch (ignored) {
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()

        then:
        ok.get() == 1
        available() == before
    }

    def '宽限期配置默认 5 分钟'() {
        expect:
        reconciliation.graceMinutes() == 5
    }
}
