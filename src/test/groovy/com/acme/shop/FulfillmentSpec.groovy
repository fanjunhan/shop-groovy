package com.acme.shop

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.AddCartRequest
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.ProductView
import com.acme.shop.error.ApiException
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.OrderCompleted
import com.acme.shop.event.OrderFulfilled
import com.acme.shop.payment.PaymentService
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import com.acme.shop.service.CartService
import com.acme.shop.service.OrderService
import com.acme.shop.service.outbox.LocalOutboxRelay
import com.acme.shop.tenancy.TenantContext
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 订单履约与确认收货（v4.3/v4.4）验证：
 * 1. ADMIN 发货 PAID → FULFILLED：写 trackingNo/fulfilledAt、审计、order.fulfilled 事件；
 *    用户侧订单列表/详情可见；发货后不可退款/取消、不可重复发货；
 * 2. 非 PAID 409、不存在 404、trackingNo 超长 400、非 ADMIN 403；
 * 3. 并发发货只有一个成功且只发一次 order.fulfilled；
 * 4. 用户确认收货 FULFILLED → COMPLETED：写 receivedAt、审计、order.completed 事件，
 *    COMPLETED 终态不可退款/取消/重复确认；校验归属与并发只成功一次。
 */
@MicronautTest(transactional = false)
class FulfillmentSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject TenantContext tenantContext
    @Inject CartService cartService
    @Inject PaymentService payments
    @Inject OrderService orders
    @Inject LocalOutboxRelay relay
    @Inject OutboxRepository outbox
    @Inject DomainEventBus eventBus

    LoginResponse admin
    ProductView product
    final String runId = UUID.randomUUID().toString().take(8)

    def setup() {
        outbox.deleteAll()
        (eventBus as DefaultDomainEventBus).reset()
        admin = login('admin', 'admin123')
        product = listCatalog(admin.token).first()
        def seeded = exchange(HttpRequest.POST("/api/inventory/${product.id}/seed", [total: 1000])
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .header('Authorization', "Bearer ${admin.token}"))
        assert seeded.status.code == 200
    }

    private LoginResponse newCustomer(String prefix) {
        String username = "${prefix}-${runId}-${UUID.randomUUID().toString().take(4)}"
        users.save(new TenantUser(TENANT, username, AuthService.hashPassword('pass123'), 'CUSTOMER'))
        login(username, 'pass123')
    }

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: TENANT, username: username, password: password)
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/login', req), LoginResponse)
    }

    private List<ProductView> listCatalog(String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET('/api/catalog').header('Authorization', "Bearer ${token}"),
                Argument.of(List, ProductView))
    }

    private HttpResponse<?> exchange(HttpRequest<?> req) {
        try {
            httpClient.toBlocking().exchange(req)
        } catch (HttpClientResponseException e) {
            e.response
        }
    }

    private int status(HttpRequest<?> req) {
        exchange(req).status.code
    }

    private Map getMap(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"), Map) as Map
    }

    private Map postMap(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.POST(path.toString(), '').header('Authorization', "Bearer ${token}"), Map) as Map
    }

    private CreateOrderResponse createOrder(String customerId, String token, String key, int qty = 1) {
        tenantContext.runAs(TENANT) { cartService.clear(TENANT, customerId) }
        def add = HttpRequest.POST("/api/cart/${customerId}/items", new AddCartRequest(sku: product.sku, qty: qty))
                .header('Authorization', "Bearer ${token}")
        assert exchange(add).status.code in [200, 201]
        def req = HttpRequest.POST("/api/cart/${customerId}/orders",
                new CreateOrderRequest(customerId: customerId, idempotencyKey: key))
                .header('Authorization', "Bearer ${token}")
        httpClient.toBlocking().retrieve(req, CreateOrderResponse)
    }

    private void payOrder(CreateOrderResponse order) {
        tenantContext.runAs(TENANT) {
            def cr = payments.charge(TENANT, order.payNo)
            payments.onCallback(TENANT, new CallbackResult(
                    eventId: "EVT-${order.payNo}-SUCCESS", outTradeNo: order.payNo,
                    channelTradeNo: cr.channelTradeNo, status: 'SUCCESS',
                    amountCents: order.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: '{}', source: 'CALLBACK'))
        }
    }

    def 'ADMIN 发货成功：订单 FULFILLED、物流信息与事件/审计完整，之后不可退款或取消'() {
        given:
        def ua = newCustomer('ff')
        def order = createOrder(ua.user.userId, ua.token, "ff-${runId}-a1", 1)
        payOrder(order)

        when:
        def fulfilled = postMap("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-1001".toString(), admin.token)
        def customerDetail = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def listed = getMap('/api/orders?status=FULFILLED', ua.token)
        def auditLogs = getMap("/admin/audit-logs?action=ORDER_FULFILLED&resourceId=${order.orderNo}".toString(), admin.token)
        int refundStatus = status(HttpRequest.POST("/api/orders/${order.orderNo}/refund?reason=after-ship".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int cancelStatus = status(HttpRequest.POST("/api/orders/${order.orderNo}/cancel?reason=after-ship".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int againStatus = status(HttpRequest.POST("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-1002".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        relay.drain(50)

        then:
        fulfilled.status == 'FULFILLED'
        fulfilled.trackingNo == 'SF-1001'
        fulfilled.fulfilledAtEpochMilli > 0
        customerDetail.status == 'FULFILLED'
        customerDetail.trackingNo == 'SF-1001'
        customerDetail.fulfilledAtEpochMilli > 0
        listed.total == 1
        listed.items[0].orderNo == order.orderNo
        listed.items[0].trackingNo == 'SF-1001'
        auditLogs.total == 1
        auditLogs.items[0].actorUsername == 'admin'
        auditLogs.items[0].actorRole == 'ADMIN'
        auditLogs.items[0].detail.contains('trackingNo=SF-1001')
        auditLogs.items[0].detail.contains('status=FULFILLED')
        refundStatus == 409
        cancelStatus == 409
        againStatus == 409
        eventBus.published().count {
            it instanceof OrderFulfilled && it.orderNo == order.orderNo && it.trackingNo == 'SF-1001'
        } == 1
    }

    def '发货校验与权限：非 PAID 409、不存在 404、超长 400、非 ADMIN 403'() {
        given:
        def ua = newCustomer('ff2')
        def paid = createOrder(ua.user.userId, ua.token, "ff-${runId}-b1", 1)
        payOrder(paid)
        def pending = createOrder(ua.user.userId, ua.token, "ff-${runId}-b2", 1)
        def operator = login('operator', 'operator123')
        def auditor = login('auditor', 'auditor123')

        when:
        int notPaid = status(HttpRequest.POST("/admin/orders/${pending.orderNo}/fulfill".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        int missing = status(HttpRequest.POST('/admin/orders/SO-NOPE/fulfill', '')
                .header('Authorization', "Bearer ${admin.token}"))
        int longTracking = status(HttpRequest.POST("/admin/orders/${paid.orderNo}/fulfill?trackingNo=${'T' * 65}".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        int customerForbidden = status(HttpRequest.POST("/admin/orders/${paid.orderNo}/fulfill".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int operatorForbidden = status(HttpRequest.POST("/admin/orders/${paid.orderNo}/fulfill".toString(), '')
                .header('Authorization', "Bearer ${operator.token}"))
        int auditorForbidden = status(HttpRequest.POST("/admin/orders/${paid.orderNo}/fulfill".toString(), '')
                .header('Authorization', "Bearer ${auditor.token}"))
        def noTracking = postMap("/admin/orders/${paid.orderNo}/fulfill".toString(), admin.token)

        then:
        notPaid == 409
        missing == 404
        longTracking == 400
        customerForbidden == 403
        operatorForbidden == 403
        auditorForbidden == 403
        noTracking.status == 'FULFILLED'
        noTracking.trackingNo == null
        noTracking.fulfilledAtEpochMilli > 0
    }

    def '并发发货只有一个成功且只发一次 order.fulfilled'() {
        given:
        def ua = newCustomer('ffc')
        def order = createOrder(ua.user.userId, ua.token, "ff-${runId}-c1", 1)
        payOrder(order)
        int threads = 4
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)
        def ok = new AtomicInteger(0)
        def codes = new ConcurrentLinkedQueue<String>()

        when:
        threads.times { i ->
            pool.submit {
                try {
                    gate.await()
                    tenantContext.runAs(TENANT) { orders.fulfill(TENANT, order.orderNo, "T-${i}") }
                    ok.incrementAndGet()
                } catch (ApiException e) {
                    codes.add(e.code)
                } catch (Throwable t) {
                    codes.add(t.class.simpleName)
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()
        relay.drain(50)

        then:
        ok.get() == 1
        codes.size() == threads - 1
        codes.every { it == 'ORDER_ALREADY_FULFILLED' }
        eventBus.published().count { it instanceof OrderFulfilled && it.orderNo == order.orderNo } == 1
    }

    def '用户确认收货成功：FULFILLED → COMPLETED，收货字段/事件/审计完整，之后不可退款、取消或重复确认'() {
        given:
        def ua = newCustomer('rc')
        def order = createOrder(ua.user.userId, ua.token, "rc-${runId}-a1", 1)
        payOrder(order)
        assert postMap("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-2001".toString(), admin.token).status == 'FULFILLED'

        when:
        def completed = postMap("/api/orders/${order.orderNo}/confirm-receipt".toString(), ua.token)
        def customerDetail = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def listed = getMap('/api/orders?status=COMPLETED', ua.token)
        def auditLogs = getMap("/admin/audit-logs?action=ORDER_COMPLETED&resourceId=${order.orderNo}".toString(), admin.token)
        int againStatus = status(HttpRequest.POST("/api/orders/${order.orderNo}/confirm-receipt".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int refundStatus = status(HttpRequest.POST("/api/orders/${order.orderNo}/refund?reason=after-receive".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int cancelStatus = status(HttpRequest.POST("/api/orders/${order.orderNo}/cancel?reason=after-receive".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        relay.drain(50)

        then:
        completed.status == 'COMPLETED'
        completed.trackingNo == 'SF-2001'
        completed.fulfilledAtEpochMilli > 0
        completed.receivedAtEpochMilli > 0
        customerDetail.status == 'COMPLETED'
        customerDetail.receivedAtEpochMilli > 0
        listed.total == 1
        listed.items[0].orderNo == order.orderNo
        listed.items[0].status == 'COMPLETED'
        listed.items[0].receivedAtEpochMilli > 0
        auditLogs.total == 1
        auditLogs.items[0].actorUsername == ua.user.username
        auditLogs.items[0].actorRole == 'CUSTOMER'
        auditLogs.items[0].detail.contains('status=COMPLETED')
        auditLogs.items[0].detail.contains('trackingNo=SF-2001')
        againStatus == 409
        refundStatus == 409
        cancelStatus == 409
        eventBus.published().count {
            it instanceof OrderCompleted && it.orderNo == order.orderNo &&
                    it.customerId == ua.user.userId && it.receivedAt != null
        } == 1
    }

    def '确认收货校验与权限：非 FULFILLED 409、不存在 404、非归属 403、ADMIN 可代确认'() {
        given:
        def ua = newCustomer('rc2a')
        def ub = newCustomer('rc2b')
        def paid = createOrder(ua.user.userId, ua.token, "rc-${runId}-b1", 1)
        payOrder(paid)
        def pending = createOrder(ua.user.userId, ua.token, "rc-${runId}-b2", 1)
        def shipped = createOrder(ua.user.userId, ua.token, "rc-${runId}-b3", 1)
        payOrder(shipped)
        assert postMap("/admin/orders/${shipped.orderNo}/fulfill?trackingNo=SF-2002".toString(), admin.token).status == 'FULFILLED'
        def operator = login('operator', 'operator123')

        when:
        int notFulfilled = status(HttpRequest.POST("/api/orders/${paid.orderNo}/confirm-receipt".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int notShipped = status(HttpRequest.POST("/api/orders/${pending.orderNo}/confirm-receipt".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int missing = status(HttpRequest.POST('/api/orders/SO-NOPE/confirm-receipt', '')
                .header('Authorization', "Bearer ${ua.token}"))
        int otherForbidden = status(HttpRequest.POST("/api/orders/${shipped.orderNo}/confirm-receipt".toString(), '')
                .header('Authorization', "Bearer ${ub.token}"))
        int operatorForbidden = status(HttpRequest.POST("/api/orders/${shipped.orderNo}/confirm-receipt".toString(), '')
                .header('Authorization', "Bearer ${operator.token}"))
        def adminConfirmed = postMap("/api/orders/${shipped.orderNo}/confirm-receipt".toString(), admin.token)
        def auditLogs = getMap("/admin/audit-logs?action=ORDER_COMPLETED&resourceId=${shipped.orderNo}".toString(), admin.token)

        then:
        notFulfilled == 409
        notShipped == 409
        missing == 404
        otherForbidden == 403
        operatorForbidden == 403
        adminConfirmed.status == 'COMPLETED'
        adminConfirmed.trackingNo == 'SF-2002'
        adminConfirmed.receivedAtEpochMilli > 0
        auditLogs.total == 1
        auditLogs.items[0].actorUsername == 'admin'
        auditLogs.items[0].actorRole == 'ADMIN'
    }

    def '并发确认收货只有一个成功且只发一次 order.completed'() {
        given:
        def ua = newCustomer('rcc')
        def order = createOrder(ua.user.userId, ua.token, "rc-${runId}-c1", 1)
        payOrder(order)
        assert postMap("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-2003".toString(), admin.token).status == 'FULFILLED'
        int threads = 4
        def pool = Executors.newFixedThreadPool(threads)
        def gate = new CountDownLatch(1)
        def done = new CountDownLatch(threads)
        def ok = new AtomicInteger(0)
        def codes = new ConcurrentLinkedQueue<String>()

        when:
        threads.times { i ->
            pool.submit {
                try {
                    gate.await()
                    tenantContext.runAs(TENANT) { orders.confirmReceipt(TENANT, order.orderNo) }
                    ok.incrementAndGet()
                } catch (ApiException e) {
                    codes.add(e.code)
                } catch (Throwable t) {
                    codes.add(t.class.simpleName)
                } finally {
                    done.countDown()
                }
            }
        }
        gate.countDown()
        done.await()
        pool.shutdown()
        relay.drain(50)

        then:
        ok.get() == 1
        codes.size() == threads - 1
        codes.every { it == 'ORDER_ALREADY_COMPLETED' }
        eventBus.published().count { it instanceof OrderCompleted && it.orderNo == order.orderNo } == 1
    }
}
