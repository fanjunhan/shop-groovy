package com.acme.shop

import com.acme.shop.controller.AuthController
import com.acme.shop.controller.RefundCallbackController
import com.acme.shop.domain.CartItem
import com.acme.shop.domain.Order
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.event.OrderCancelled
import com.acme.shop.payment.RefundSucceeded
import com.acme.shop.payment.Payment
import com.acme.shop.payment.PaymentLedger
import com.acme.shop.payment.Refund
import com.acme.shop.payment.RefundService
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.MockChannel
import com.acme.shop.payment.channel.RefundCallbackResult
import com.acme.shop.payment.channel.RefundRequest
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundCallbackReceiptRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.CartRepository
import com.acme.shop.repo.JdbcCartRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.StockReservationSupport
import com.acme.shop.service.outbox.OutboxAppender
import com.acme.shop.tenancy.TenantContext
import com.acme.shop.tenancy.TenantFilter
import com.acme.shop.tenancy.UserContext
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.filter.ServerFilterChain
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.transaction.TransactionOperations
import org.slf4j.MDC
import reactor.core.publisher.Flux
import spock.lang.Specification

import javax.sql.DataSource
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 火眼眼审查剩余 6 项 Suggestion 的定向回归：
 * 登录 BCrypt 卸载、TenantFilter inflight/MDC、购物车并发 INSERT、
 * OrderCancelled 同事务落地、退款回调金额校验（前端 outboxDead 项由 Vitest 覆盖）。
 */
class RemainingSuggestionsFixSpec extends Specification {

    private static final String T = 't-remaining'

    private TransactionOperations inlineTx() {
        Stub(TransactionOperations) {
            executeWrite(_) >> { args -> args[0].call(null) }
        }
    }

    // ---------- 1. BCrypt 卸载 ----------

    def '登录端点标注 @ExecuteOn(BLOCKING)，BCrypt 不占用 Netty event loop'() {
        expect:
        def ann = AuthController.getMethod('login', LoginRequest).getAnnotation(ExecuteOn)
        ann != null
        ann.value() == TaskExecutors.BLOCKING
    }

    // ---------- 2. TenantFilter inflight / MDC ----------

    private TenantFilter newFilter(TenantUserRepository users = Mock(TenantUserRepository)) {
        def f = new TenantFilter('local-dev-secret-change-me-32chars-minimum!!', users)
        f.tenantContext = new TenantContext()
        f.userContext = new UserContext()
        f.devAllowHeader = false
        f
    }

    private static String token() {
        def builder = new com.nimbusds.jwt.JWTClaimsSet.Builder()
                .issuer('shop-groovy')
                .expirationTime(Date.from(java.time.Instant.now().plusSeconds(300)))
                .claim('tenant_id', T)
                .claim('user_id', '7')
                .claim('username', 'u')
                .claim('role', 'CUSTOMER')
                .claim('tv', 0L)
        def jws = new com.nimbusds.jwt.SignedJWT(new com.nimbusds.jose.JWSHeader(com.nimbusds.jose.JWSAlgorithm.HS256), builder.build())
        jws.sign(new com.nimbusds.jose.crypto.MACSigner('local-dev-secret-change-me-32chars-minimum!!'.bytes))
        jws.serialize()
    }

    def 'chain.proceed 同步抛异常时 inflight 不泄漏，且 MDC 恢复到进入前快照'() {
        given:
        def users = Mock(TenantUserRepository)
        users.findByTenantIdAndId(T, 7L) >> Optional.of(new TenantUser(
                id: 7L, tenantId: T, username: 'u', passwordHash: 'x', role: 'CUSTOMER', active: true, tokenVersion: 0))
        def filter = newFilter(users)
        def req = HttpRequest.GET('/api/catalog').header('Authorization', 'Bearer ' + token())
        MDC.put('traceId', 'outer-trace')
        MDC.put('keep', 'outer-value')
        // 超过 MAX_CONCURRENCY=100 次异常请求；若计数泄漏，后续请求会返回 429
        def boomChain = { HttpRequest<?> r -> throw new IllegalStateException('downstream exploded') } as ServerFilterChain

        when:
        105.times {
            try {
                filter.doFilter(req, boomChain)
            } catch (IllegalStateException ignored) {
                // 预期：异常原样向外冒泡
            }
        }
        def inflightMap = (ConcurrentHashMap) filter.@inflight

        then:
        inflightMap.get(T) == null
        MDC.get('traceId') == 'outer-trace'
        MDC.get('keep') == 'outer-value'
        filter.tenantContext.get() == null

        cleanup:
        MDC.clear()
    }

    def 'tracerId 随 PropagatedContext 传播到 Reactor 线程并在完成后还原'() {
        given:
        def users = Mock(TenantUserRepository)
        users.findByTenantIdAndId(T, 7L) >> Optional.of(new TenantUser(
                id: 7L, tenantId: T, username: 'u', passwordHash: 'x', role: 'CUSTOMER', active: true, tokenVersion: 0))
        def filter = newFilter(users)
        def seenTrace = null
        def seenTenant = null
        def seenThread = null
        def req = HttpRequest.GET('/api/catalog').header('Authorization', 'Bearer ' + token())
                .header('X-Trace-Id', 'trace-across-thread')
        def chain = { HttpRequest<?> ignoredReq ->
            io.micronaut.core.async.publisher.Publishers.just(HttpResponse.ok())
        } as ServerFilterChain
        MDC.put('traceId', 'outer-trace')

        when: '下游消费切到其它 Reactor 线程时，traceId/tenant 随 PropagatedContext 一起传播'
        def resp = Flux.from(filter.doFilter(req, chain))
                .subscribeOn(reactor.core.scheduler.Schedulers.parallel())
                .map { item ->
                    seenTrace = MDC.get('traceId')
                    seenTenant = filter.tenantContext.get()
                    seenThread = Thread.currentThread().name
                    item
                }
                .blockFirst()

        then:
        seenTrace == 'trace-across-thread'
        seenTenant == T
        seenThread != Thread.currentThread().name
        resp.header('X-Trace-Id') == 'trace-across-thread'
        MDC.get('traceId') == 'outer-trace'
        ((ConcurrentHashMap) filter.@inflight).get(T) == null

        cleanup:
        MDC.clear()
    }

    // ---------- 3. 购物车并发 INSERT ----------

    private static DataSource cartDataSource() {
        def url = 'jdbc:h2:mem:cart-race-' + UUID.randomUUID().toString().replace('-', '') + ';DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE'
        def c = DriverManager.getConnection(url, 'sa', '')
        try {
            c.createStatement().execute('''
                CREATE TABLE cart_item (
                  id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                  tenant_id VARCHAR(32) NOT NULL,
                  customer_id VARCHAR(64) NOT NULL,
                  product_id BIGINT NOT NULL,
                  sku VARCHAR(64),
                  name VARCHAR(200),
                  qty INT NOT NULL,
                  unit_price_cents BIGINT NOT NULL,
                  added_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  CONSTRAINT uk_cart_tenant_customer_product UNIQUE (tenant_id, customer_id, product_id)
                )
            ''')
            c.createStatement().execute('''
                CREATE TABLE product (
                  id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                  tenant_id VARCHAR(32) NOT NULL,
                  sku VARCHAR(64),
                  name VARCHAR(200),
                  price_cents BIGINT NOT NULL,
                  active BOOLEAN DEFAULT TRUE
                )
            ''')
            c.createStatement().execute("INSERT INTO product(id, tenant_id, sku, name, price_cents, active) VALUES(43, '${T}', 'SKU-43', 'Item43', 100, TRUE)")
        } finally {
            c.close()
        }
        return [getConnection: { -> DriverManager.getConnection(url, 'sa', '') }] as DataSource
    }

    def '并发首次 add 同一商品撞唯一键时不 500，数量叠加与串行一致'() {
        given:
        def repo = new JdbcCartRepository(cartDataSource())
        def pool = Executors.newFixedThreadPool(2)
        def latch = new CountDownLatch(1)

        when:
        def tasks = (1..2).collect { int i ->
            pool.submit({ ->
                latch.await()
                repo.add(T, 'c-race', 42L, 'SKU-42', 'Item', 100L, i)
            } as Callable<CartItem>)
        }
        latch.countDown()
        def results = tasks.collect { it.get(10, TimeUnit.SECONDS) }

        then:
        results.size() == 2
        results.every { it != null }
        repo.load(T, 'c-race').size() == 1
        repo.load(T, 'c-race')[0].qty == 3

        cleanup:
        pool.shutdownNow()
    }

    def '并发 updateQty 首次 upsert 撞唯一键时以 PUT 语义覆盖'() {
        given:
        def repo = new JdbcCartRepository(cartDataSource())
        def pool = Executors.newFixedThreadPool(2)
        def latch = new CountDownLatch(1)

        when:
        def tasks = [5, 8].collect { int q ->
            pool.submit({ ->
                latch.await()
                repo.updateQty(T, 'c-put', 43L, q)
            } as Callable<Void>)
        }
        latch.countDown()
        tasks.each { it.get(10, TimeUnit.SECONDS) }

        then:
        repo.load(T, 'c-put').size() == 1
        repo.load(T, 'c-put')[0].qty in [5, 8]

        cleanup:
        pool.shutdownNow()
    }

    // ---------- 5. OrderCancelled 与退款同事务 ----------

    private RefundService refundService(refunds, payments, ledger, outbox, orders, tx) {
        // StockReservationSupport 是具体类（Spock 无字节增强依赖），用匿名子类屏蔽库存回补副作用
        def stock = new StockReservationSupport(null) {
            @Override
            int restockByOrder(String tenantId, Long orderId, com.acme.shop.service.InventoryService inv, String source) { 0 }
        }
        new RefundService(refunds, Mock(com.acme.shop.repo.OrderReturnRepository), orders,
                payments, ledger, new ChannelRouter([], ['MOCK']), stock,
                null, outbox, tx, 2000)
    }

    def '发货超时自动退款在同一事务内追加 OrderCancelled 与 RefundSucceeded'() {
        given:
        def r = new Refund(id: 55L, tenantId: T, refundNo: 'RF-SHIP-1', orderId: 7L, orderNo: 'SO-SHIP-1',
                paymentId: 9L, payNo: 'PAY-SHIP-1', customerId: 'c1', amountCents: 1000L,
                currency: 'CNY', channel: 'MOCK', status: Refund.Status.PENDING, reason: 'SHIP_TIMEOUT_AUTO')
        def p = new Payment(tenantId: T, payNo: 'PAY-SHIP-1', orderNo: 'SO-SHIP-1', payAmountCents: 1000L, currency: 'CNY')
        def refunds = Mock(RefundRepository)
        refunds.findByTenantIdAndRefundNo(T, 'RF-SHIP-1') >> Optional.of(r)
        refunds.findById(55L) >> Optional.of(r)
        refunds.findByTenantIdAndOrderIdOrderByIdDesc(T, 7L) >> [r]
        refunds.markSucceeded(T, 55L, _, _) >> { r.status = Refund.Status.SUCCEEDED; 1 }
        def payments = Mock(PaymentRepository)
        payments.findById(9L) >> Optional.of(p)
        def orders = Mock(OrderRepository)
        def appended = []
        def outbox = new OutboxAppender(null, null) {
            @Override
            Long append(String aggregateType, Long aggregateId, com.acme.shop.event.DomainEvent event) {
                appended << [aggregateType: aggregateType, aggregateId: aggregateId, event: event]
                1L
            }
        }
        def service = refundService(refunds, payments, Mock(PaymentLedgerRepository), outbox, orders, inlineTx())

        when:
        def settled = service.settleByCallback(T, new RefundCallbackResult(
                eventId: 'EVT-SHIP', refundNo: 'RF-SHIP-1', status: 'SUCCEEDED', amountCents: 1000L))

        then:
        settled
        appended.size() == 2
        appended.any { it.aggregateType == 'ORDER' && it.aggregateId == 7L && it.event instanceof RefundSucceeded }
        appended.any { it.event instanceof OrderCancelled && it.event.reason == 'SHIP_TIMEOUT' && it.event.orderNo == 'SO-SHIP-1' }
        1 * orders.transition(T, 7L, Order.Status.REFUNDING, Order.Status.REFUNDED, null) >> 1
    }

    // ---------- 6. 退款回调金额校验 ----------

    def 'MockChannel 验签后解析退款回调金额字段'() {
        given:
        def ch = new MockChannel('unit-secret')
        def channelRef = ch.refund(new RefundRequest(refundNo: 'RF-AMT-1', amountCents: 1000L, currency: 'CNY', reason: 'x'))
        String body = ch.simulateRefundCallbackBody('RF-AMT-1', 'PAY-1', channelRef.channelRefundNo, 'SUCCEEDED', false, 999L)

        when:
        def cb = ch.verifyRefundCallback(body, ch.refundCallbackHeaders(body))

        then:
        cb.amountCents == 999L
        cb.refundNo == 'RF-AMT-1'
    }

    def '退款回调金额不符时拒绝入账并写 RECONCILE_MISMATCH 台账'() {
        given:
        def r = new Refund(id: 56L, tenantId: T, refundNo: 'RF-AMT-2', orderId: 8L, orderNo: 'SO-AMT-2',
                paymentId: 10L, payNo: 'PAY-AMT-2', customerId: 'c1', amountCents: 1000L,
                currency: 'CNY', channel: 'MOCK', status: Refund.Status.PENDING, reason: 'USER_REFUND')
        def p = new Payment(tenantId: T, payNo: 'PAY-AMT-2', orderNo: 'SO-AMT-2', payAmountCents: 1000L, currency: 'CNY')
        def refunds = Mock(RefundRepository)
        refunds.findByTenantIdAndRefundNo(T, 'RF-AMT-2') >> Optional.of(r)
        def payments = Mock(PaymentRepository)
        payments.findById(10L) >> Optional.of(p)
        def ledger = Mock(PaymentLedgerRepository)
        def service = refundService(refunds, payments, ledger, new OutboxAppender(null, null), Mock(OrderRepository), inlineTx())

        when:
        def settled = service.settleByCallback(T, new RefundCallbackResult(
                eventId: 'EVT-AMT', refundNo: 'RF-AMT-2', status: 'SUCCEEDED', amountCents: 999L))

        then:
        !settled
        1 * ledger.save({ PaymentLedger l -> l.action == PaymentLedger.Action.RECONCILE_MISMATCH && l.amountCents == 999L })
        0 * refunds.markSucceeded(_, _, _, _)
    }

    def '退款回调金额不符时控制器返回 AMOUNT_MISMATCH'() {
        given:
        def ch = Mock(com.acme.shop.payment.channel.PaymentChannel)
        ch.name() >> 'MOCK'
        ch.verifyRefundCallback(_, _) >> new RefundCallbackResult(
                eventId: 'EVT-AMT-3', refundNo: 'RF-AMT-3', status: 'SUCCEEDED', amountCents: 500L)
        def refunds = Mock(RefundRepository)
        refunds.findByRefundNo('RF-AMT-3') >> Optional.of(new Refund(tenantId: T, refundNo: 'RF-AMT-3', amountCents: 1000L))
        def receipts = Mock(RefundCallbackReceiptRepository)
        receipts.existsByTenantIdAndChannelAndEventId(_, _, _) >> false
        def service = new RefundService(null, null, null, null, null, null, null, null, null, null, 2000) {
            @Override
            boolean settleByCallback(String tenantId, RefundCallbackResult cb) { false }
        }
        def ctrl = new RefundCallbackController(service, refunds, receipts,
                new ChannelRouter([ch], ['MOCK']), new TenantContext(), inlineTx())
        def req = HttpRequest.POST('/api/refunds/notify/MOCK', '{"refundNo":"RF-AMT-3"}')

        when:
        def resp = ctrl.notify('MOCK', 'sig', req)

        then:
        resp.body().code == 'AMOUNT_MISMATCH'
        resp.body().localAmountCents == 1000L
        resp.body().channelAmountCents == 500L
    }

    def '退款回调缺失金额同样拒绝入账并写 RECONCILE_MISMATCH 台账'() {
        given:
        def r = new Refund(id: 57L, tenantId: T, refundNo: 'RF-AMT-4', orderId: 8L, orderNo: 'SO-AMT-4',
                paymentId: 11L, payNo: 'PAY-AMT-4', customerId: 'c1', amountCents: 1000L,
                currency: 'CNY', channel: 'MOCK', status: Refund.Status.PENDING, reason: 'USER_REFUND')
        def p = new Payment(tenantId: T, payNo: 'PAY-AMT-4', orderNo: 'SO-AMT-4', payAmountCents: 1000L, currency: 'CNY')
        def refunds = Mock(RefundRepository)
        refunds.findByTenantIdAndRefundNo(T, 'RF-AMT-4') >> Optional.of(r)
        def payments = Mock(PaymentRepository)
        payments.findById(11L) >> Optional.of(p)
        def ledger = Mock(PaymentLedgerRepository)
        def service = refundService(refunds, payments, ledger, new OutboxAppender(null, null), Mock(OrderRepository), inlineTx())

        when: '回调报文省略了 amountCents'
        def settled = service.settleByCallback(T, new RefundCallbackResult(
                eventId: 'EVT-AMT-4', refundNo: 'RF-AMT-4', status: 'SUCCEEDED'))

        then:
        !settled
        1 * ledger.save({ PaymentLedger l -> l.action == PaymentLedger.Action.RECONCILE_MISMATCH && l.amountCents == 0L })
        0 * refunds.markSucceeded(_, _, _, _)
    }

    // ---------- 7. closeByOrder 台账只在条件更新生效时写入 ----------

    def 'closeByOrder：条件更新没抢到（支付已成功）时不写 CLOSED 台账'() {
        given:
        def payments = Mock(PaymentRepository)
        def ledger = Mock(PaymentLedgerRepository)
        def p = new Payment(id: 20L, tenantId: T, payNo: 'PAY-CLS-1', orderId: 70L, orderNo: 'SO-CLS-1',
                status: Payment.Status.PENDING, channel: 'MOCK', payAmountCents: 1000L, currency: 'CNY',
                channelTradeNo: 'MOCK-T-CLS')
        payments.findByTenantIdAndOrderIdOrderByIdDesc(T, 70L) >> [p]
        payments.markTerminal(T, 20L, Payment.Status.CLOSED, 'CLOSED', 'USER_CANCEL', _) >> 0
        def resolver = new com.acme.shop.payment.PaymentChannelResolver(payments, ledger, new ChannelRouter([], ['MOCK']), '15m')

        when:
        def n = resolver.closeByOrder(T, 70L, 'USER_CANCEL')

        then:
        n == 0
        0 * ledger.save(_)
    }

    def 'closeByOrder：条件更新成功才写 CLOSED 台账并计数'() {
        given:
        def payments = Mock(PaymentRepository)
        def ledger = Mock(PaymentLedgerRepository)
        def p = new Payment(id: 21L, tenantId: T, payNo: 'PAY-CLS-2', orderId: 71L, orderNo: 'SO-CLS-2',
                status: Payment.Status.PENDING, channel: 'MOCK', payAmountCents: 1000L, currency: 'CNY',
                channelTradeNo: 'MOCK-T-CLS2')
        payments.findByTenantIdAndOrderIdOrderByIdDesc(T, 71L) >> [p]
        payments.markTerminal(T, 21L, Payment.Status.CLOSED, 'CLOSED', 'USER_CANCEL', _) >> 1
        def resolver = new com.acme.shop.payment.PaymentChannelResolver(payments, ledger, new ChannelRouter([], ['MOCK']), '15m')

        when:
        def n = resolver.closeByOrder(T, 71L, 'USER_CANCEL')

        then:
        n == 1
        1 * ledger.save({ PaymentLedger l -> l.action == PaymentLedger.Action.CLOSED && l.channelTradeNo == 'MOCK-T-CLS2' })
    }

    // ---------- 8. charge 落库失败时回收渠道孤儿交易并释放占位 ----------

    def 'charge 台账落库失败：finalize 随事务回滚、关闭渠道交易并释放占位'() {
        given:
        def p = new Payment(id: 30L, tenantId: T, payNo: 'PAY-CHG-1', orderId: 80L, orderNo: 'SO-CHG-1',
                customerId: 'c1', channel: 'MOCK', status: Payment.Status.PENDING,
                payAmountCents: 1000L, currency: 'CNY')
        def payments = Mock(PaymentRepository)
        payments.findByTenantIdAndPayNo(T, 'PAY-CHG-1') >> Optional.of(p)
        payments.claimCharge(T, 30L, _, _) >> 1
        payments.finalizeChannelTradeNo(T, 30L, _, 'MOCK-T-CHG', _) >> 1
        def ledger = Mock(PaymentLedgerRepository)
        ledger.save(_) >> { throw new IllegalStateException('ledger boom') }
        def ch = Mock(com.acme.shop.payment.channel.PaymentChannel)
        ch.name() >> 'MOCK'
        ch.create(_) >> new com.acme.shop.payment.channel.ChargeResult(channelTradeNo: 'MOCK-T-CHG',
                credential: 'mock://pay/x', credentialType: 'URL', rawResponse: '{}')
        def service = new com.acme.shop.payment.PaymentService(payments, ledger,
                Mock(com.acme.shop.payment.repo.CallbackReceiptRepository), Mock(OrderRepository), Mock(CartRepository),
                new ChannelRouter([ch], ['MOCK']), new OutboxAppender(null, null), null, new TenantContext(), inlineTx(), 2000)

        when:
        service.charge(T, 'PAY-CHG-1')

        then:
        thrown(IllegalStateException)
        1 * ch.close('PAY-CHG-1')
        1 * payments.releaseChargeClaim(T, 30L, _, _)
    }
}
