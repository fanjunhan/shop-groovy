package com.acme.shop

import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.ProductView
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import com.acme.shop.service.CartService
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

/**
 * v4.6 物流轨迹查询验证：
 * 1. ADMIN 为已发货/已完成订单追加轨迹后，用户与 ADMIN 可按发生时间升序查询，且写 ORDER_TRACKING_UPDATED 审计；
 * 2. 未发货 409、不存在 404、参数非法 400、非 ADMIN 追加 403、非归属查询 403。
 */
@MicronautTest(transactional = false)
class OrderTrackingSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject TenantContext tenantContext
    @Inject CartService cartService
    @Inject PaymentService payments

    LoginResponse admin
    ProductView product
    final String runId = UUID.randomUUID().toString().take(8)

    def setup() {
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

    private Map postMap(String path, String token, @DelegatesTo(Map) Closure body = null) {
        HttpRequest req = HttpRequest.POST(path.toString(), body ? body.call() : '')
                .header('Authorization', "Bearer ${token}")
        if (body) req = req.contentType(MediaType.APPLICATION_JSON_TYPE)
        httpClient.toBlocking().retrieve(req, Map) as Map
    }

    private CreateOrderResponse createOrder(String customerId, String token, String key) {
        tenantContext.runAs(TENANT) { cartService.clear(TENANT, customerId) }
        def add = HttpRequest.POST("/api/cart/${customerId}/items", new AddCartRequest(sku: product.sku, qty: 1))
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

    def '发货后追加物流轨迹按发生时间升序返回，用户/ADMIN 可查询且写审计，完成后仍可追加'() {
        given:
        def ua = newCustomer('trk')
        def order = createOrder(ua.user.userId, ua.token, "trk-${runId}-a1")
        payOrder(order)
        assert postMap("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-5001", admin.token).status == 'FULFILLED'
        long now = System.currentTimeMillis()
        long earlier = now - 2 * 3600_000L
        long middle = now - 3600_000L

        when: '故意先追加较晚节点再追加较早节点，验证按 occurredAt 排序而非插入顺序'
        def first = postMap("/admin/orders/${order.orderNo}/tracking-events", admin.token) {
            [description: '运输中', location: '苏州', occurredAtEpochMilli: middle]
        }
        def second = postMap("/admin/orders/${order.orderNo}/tracking-events", admin.token) {
            [description: '已揽收', location: '上海', occurredAtEpochMilli: earlier]
        }
        def third = postMap("/admin/orders/${order.orderNo}/tracking-events", admin.token) {
            [description: '派送中', location: '上海浦东']
        }
        def customerTracking = getMap("/api/orders/${order.orderNo}/tracking", ua.token)
        def adminTracking = getMap("/api/orders/${order.orderNo}/tracking", admin.token)
        def auditLogs = getMap("/admin/audit-logs?action=ORDER_TRACKING_UPDATED&resourceId=${order.orderNo}", admin.token)
        def completed = postMap("/api/orders/${order.orderNo}/confirm-receipt", ua.token)
        def afterComplete = postMap("/admin/orders/${order.orderNo}/tracking-events", admin.token) {
            [description: '已签收', location: '上海浦东', occurredAtEpochMilli: now + 3600_000L]
        }

        then:
        first.events.size() == 1
        first.events[0].description == '运输中'
        second.events.size() == 2
        second.events*.description == ['已揽收', '运输中']
        third.events.size() == 3
        third.events[0].description == '已揽收'
        third.events[0].location == '上海'
        third.events[0].occurredAtEpochMilli == earlier
        third.events[1].description == '运输中'
        third.events[2].description == '派送中'
        third.events[2].occurredAtEpochMilli > 0
        customerTracking.orderNo == order.orderNo
        customerTracking.trackingNo == 'SF-5001'
        customerTracking.status == 'FULFILLED'
        customerTracking.events*.description == ['已揽收', '运输中', '派送中']
        adminTracking.trackingNo == 'SF-5001'
        adminTracking.events.size() == 3
        auditLogs.total == 3
        auditLogs.items.every { it.actorUsername == 'admin' && it.actorRole == 'ADMIN' }
        auditLogs.items.any { it.detail.contains('description=已揽收') }
        completed.status == 'COMPLETED'
        afterComplete.status == 'COMPLETED'
        afterComplete.events*.description == ['已揽收', '运输中', '派送中', '已签收']
    }

    def '物流轨迹校验与权限：未发货 409、不存在 404、参数非法 400、非 ADMIN 追加 403、非归属查询 403'() {
        given:
        def ua = newCustomer('trk2a')
        def ub = newCustomer('trk2b')
        def pending = createOrder(ua.user.userId, ua.token, "trk-${runId}-b1")
        def paid = createOrder(ua.user.userId, ua.token, "trk-${runId}-b2")
        payOrder(paid)
        def shipped = createOrder(ua.user.userId, ua.token, "trk-${runId}-b3")
        payOrder(shipped)
        assert postMap("/admin/orders/${shipped.orderNo}/fulfill?trackingNo=SF-5002", admin.token).status == 'FULFILLED'
        def operator = login('operator', 'operator123')
        def auditor = login('auditor', 'auditor123')

        when:
        int pendingStatus = status(HttpRequest.POST("/admin/orders/${pending.orderNo}/tracking-events", [description: 'x'])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int paidStatus = status(HttpRequest.POST("/admin/orders/${paid.orderNo}/tracking-events", [description: 'x'])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int missingStatus = status(HttpRequest.POST('/admin/orders/SO-NOPE/tracking-events', [description: 'x'])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int blankDesc = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events", [description: '  '])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int longDesc = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events", [description: 'D' * 201])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int longLoc = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events",
                [description: 'ok', location: 'L' * 65])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int maxTime = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events",
                [description: 'ok', occurredAtEpochMilli: Long.MAX_VALUE])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int minTime = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events",
                [description: 'ok', occurredAtEpochMilli: Long.MIN_VALUE])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int beyondYear9999 = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events",
                [description: 'ok', occurredAtEpochMilli: 253402300800000L])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${admin.token}"))
        int customerAppend = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events", [description: 'x'])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${ua.token}"))
        int operatorAppend = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events", [description: 'x'])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${operator.token}"))
        int auditorAppend = status(HttpRequest.POST("/admin/orders/${shipped.orderNo}/tracking-events", [description: 'x'])
                .contentType(MediaType.APPLICATION_JSON_TYPE).header('Authorization', "Bearer ${auditor.token}"))
        int otherQuery = status(HttpRequest.GET("/api/orders/${shipped.orderNo}/tracking")
                .header('Authorization', "Bearer ${ub.token}"))
        int missingQuery = status(HttpRequest.GET('/api/orders/SO-NOPE/tracking')
                .header('Authorization', "Bearer ${ua.token}"))
        def ownQuery = getMap("/api/orders/${shipped.orderNo}/tracking", ua.token)

        then:
        pendingStatus == 409
        paidStatus == 409
        missingStatus == 404
        blankDesc == 400
        longDesc == 400
        longLoc == 400
        maxTime == 400
        minTime == 400
        beyondYear9999 == 400
        customerAppend == 403
        operatorAppend == 403
        auditorAppend == 403
        otherQuery == 403
        missingQuery == 404
        ownQuery.orderNo == shipped.orderNo
        ownQuery.trackingNo == 'SF-5002'
        ownQuery.status == 'FULFILLED'
        (ownQuery.events ?: []).isEmpty()
    }
}
