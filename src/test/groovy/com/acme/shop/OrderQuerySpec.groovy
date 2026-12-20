package com.acme.shop

import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.ProductView
import com.acme.shop.repo.OrderRepository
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

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 订单与支付单用户侧查询接口验证：
 * 1. 订单列表/详情按 JWT customerId 过滤，分页稳定，ADMIN 可代查全部；
 * 2. 订单详情返回订单项，跨用户/跨订单访问分别返回 403/404；
 * 3. 用户取消订单校验归属、关支付单、释放库存、重复取消 409；
 * 4. 支付单列表同样按归属过滤，ADMIN 可按客户过滤或查看全部。
 */
@MicronautTest(transactional = false)
class OrderQuerySpec extends Specification {

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject OrderRepository orders
    @Inject CartService cartService
    @Inject TenantContext tenantContext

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
        users.save(new TenantUser('acme-corp', username, AuthService.hashPassword('pass123'), 'CUSTOMER'))
        login(username, 'pass123')
    }

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: 'acme-corp', username: username, password: password)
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
        def resp = httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"), Map)
        resp as Map
    }

    private Map postMap(String path, String token) {
        def resp = httpClient.toBlocking().retrieve(
                HttpRequest.POST(path.toString(), '').header('Authorization', "Bearer ${token}"), Map)
        resp as Map
    }

    private void addItem(String customerId, String token, String sku, int qty = 1) {
        def req = HttpRequest.POST("/api/cart/${customerId}/items", new AddCartRequest(sku: sku, qty: qty))
                .header('Authorization', "Bearer ${token}")
        def resp = exchange(req)
        assert resp.status.code in [200, 201]
    }

    private CreateOrderResponse createOrder(String customerId, String token, String key, int qty = 1) {
        // H2 原生 cart_item 表不随实体 schema 重建，跨 Spec 可能残留同 customerId 的旧购物车行
        tenantContext.runAs('acme-corp') { cartService.clear('acme-corp', customerId) }
        addItem(customerId, token, product.sku, qty)
        def req = HttpRequest.POST("/api/cart/${customerId}/orders",
                new CreateOrderRequest(customerId: customerId, idempotencyKey: key))
                .header('Authorization', "Bearer ${token}")
        httpClient.toBlocking().retrieve(req, CreateOrderResponse)
    }

    def '订单列表按 JWT 归属过滤、分页稳定，ADMIN 可查看全部或按客户过滤'() {
        given:
        def ua = newCustomer('oq-a')
        def ub = newCustomer('oq-b')
        def a1 = createOrder(ua.user.userId, ua.token, "oq-list-${runId}-a1")
        def a2 = createOrder(ua.user.userId, ua.token, "oq-list-${runId}-a2")
        def b1 = createOrder(ub.user.userId, ub.token, "oq-list-${runId}-b1")

        when:
        def page0 = getMap('/api/orders?page=0&size=1', ua.token)
        def page1 = getMap('/api/orders?page=1&size=1', ua.token)
        def crossScope = status(HttpRequest.GET("/api/orders?customerId=${ub.user.userId}")
                .header('Authorization', "Bearer ${ua.token}"))
        def adminFiltered = getMap("/api/orders?customerId=${ua.user.userId}&page=0&size=10", admin.token)
        def adminAll = getMap('/api/orders?page=0&size=50', admin.token)

        then: '普通用户只能看到自己的订单，按创建时间/主键倒序分页'
        page0.total == 2
        page0.page == 0
        page0.size == 1
        (page0.items as List).size() == 1
        page0.items[0].orderNo == a2.orderNo
        page1.total == 2
        page1.items[0].orderNo == a1.orderNo
        page0.items[0].customerId == ua.user.userId
        crossScope == 403

        and: 'ADMIN 可按客户过滤，也可不传 customerId 查看租户全部'
        adminFiltered.total == 2
        (adminFiltered.items as List)*.orderNo == [a2.orderNo, a1.orderNo]
        adminAll.total >= 3
        (adminAll.items as List)*.orderNo.containsAll([a1.orderNo, a2.orderNo, b1.orderNo])
    }

    def '订单详情返回订单项，跨用户 403，不存在 404，ADMIN 可代查'() {
        given:
        def ua = newCustomer('oq-da')
        def ub = newCustomer('oq-db')
        def order = createOrder(ua.user.userId, ua.token, "oq-detail-${runId}", 2)

        when:
        def detail = getMap("/api/orders/${order.orderNo}", ua.token)
        def other = status(HttpRequest.GET("/api/orders/${order.orderNo}")
                .header('Authorization', "Bearer ${ub.token}"))
        def missing = status(HttpRequest.GET('/api/orders/SO-NOT-EXISTS')
                .header('Authorization', "Bearer ${ua.token}"))
        def adminDetail = getMap("/api/orders/${order.orderNo}", admin.token)

        then:
        detail.orderNo == order.orderNo
        detail.customerId == ua.user.userId
        detail.status == 'PENDING_STOCK'
        detail.totalCents == product.priceCents * 2
        detail.currency == 'CNY'
        (detail.items as List).size() == 1
        detail.items[0].sku == product.sku
        detail.items[0].name == product.name
        detail.items[0].qty == 2
        detail.items[0].unitPriceCents == product.priceCents
        detail.items[0].lineTotalCents == product.priceCents * 2
        other == 403
        missing == 404
        adminDetail.orderNo == order.orderNo
    }

    def '取消订单校验归属、关闭支付单、释放库存，重复取消 409'() {
        given:
        def ua = newCustomer('oq-ca')
        def ub = newCustomer('oq-cb')
        int availableBefore = listCatalog(ua.token).find { it.id == product.id }.available
        def order = createOrder(ua.user.userId, ua.token, "oq-cancel-${runId}", 2)
        int availableAfterOrder = listCatalog(ua.token).find { it.id == product.id }.available

        when:
        def otherCancel = status(HttpRequest.POST("/api/orders/${order.orderNo}/cancel".toString(), '')
                .header('Authorization', "Bearer ${ub.token}"))
        def cancelled = postMap("/api/orders/${order.orderNo}/cancel?reason=changed-mind", ua.token)
        def payment = getMap("/api/payments/${order.payNo}", ua.token)
        int availableAfterCancel = listCatalog(ua.token).find { it.id == product.id }.available
        def secondCancel = status(HttpRequest.POST("/api/orders/${order.orderNo}/cancel".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        def longReason = status(HttpRequest.POST("/api/orders/${order.orderNo}/cancel?reason=${'x' * 65}".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        availableAfterOrder == availableBefore - 2
        otherCancel == 403
        cancelled.status == 'CANCELLED'
        cancelled.cancelReason == 'changed-mind'
        payment.status == 'CLOSED'
        availableAfterCancel == availableBefore
        secondCancel == 409
        longReason == 400
    }

    def 'ADMIN 可代取消任意客户订单'() {
        given:
        def ua = newCustomer('oq-aa')
        def order = createOrder(ua.user.userId, ua.token, "oq-admin-cancel-${runId}")

        when:
        def cancelled = postMap("/api/orders/${order.orderNo}/cancel?reason=OPS_CANCEL", admin.token)

        then:
        cancelled.status == 'CANCELLED'
        cancelled.cancelReason == 'OPS_CANCEL'
    }

    def '订单列表支持按状态与创建时间范围筛选，非法参数返回 400'() {
        given:
        def ua = newCustomer('oq-fa')
        def o1 = createOrder(ua.user.userId, ua.token, "oq-filter-${runId}-1")
        def o2 = createOrder(ua.user.userId, ua.token, "oq-filter-${runId}-2")
        def o3 = createOrder(ua.user.userId, ua.token, "oq-filter-${runId}-3")
        postMap("/api/orders/${o2.orderNo}/cancel".toString(), ua.token)
        Instant now = Instant.now()
        Instant from36h = now.minus(36, ChronoUnit.HOURS)
        Instant to12h = now.minus(12, ChronoUnit.HOURS)
        orders.backdate(orders.findByTenantIdAndOrderNo('acme-corp', o1.orderNo).get().id, now.minus(3, ChronoUnit.DAYS))
        orders.backdate(orders.findByTenantIdAndOrderNo('acme-corp', o2.orderNo).get().id, now.minus(24, ChronoUnit.HOURS))

        when:
        def cancelled = getMap('/api/orders?status=CANCELLED', ua.token)
        def pending = getMap('/api/orders?status=pending_stock', ua.token)
        def windowMillis = getMap("/api/orders?from=${from36h.toEpochMilli()}&to=${to12h.toEpochMilli()}", ua.token)
        def windowIso = getMap("/api/orders?from=${from36h}&to=${to12h}".toString(), ua.token)
        def combined = getMap("/api/orders?status=CANCELLED&from=${from36h}&to=${to12h}".toString(), ua.token)
        def invalidStatus = status(HttpRequest.GET('/api/orders?status=NOPE')
                .header('Authorization', "Bearer ${ua.token}"))
        def wrongRange = status(HttpRequest.GET("/api/orders?from=${now}&to=${now.minus(1, ChronoUnit.DAYS)}".toString())
                .header('Authorization', "Bearer ${ua.token}"))
        def badFormat = status(HttpRequest.GET('/api/orders?from=not-a-time')
                .header('Authorization', "Bearer ${ua.token}"))
        def tooLong = status(HttpRequest.GET("/api/orders?orderNo=${'x' * 65}".toString())
                .header('Authorization', "Bearer ${ua.token}"))

        then: '按状态筛选（大小写不敏感）'
        cancelled.total == 1
        (cancelled.items as List)*.orderNo == [o2.orderNo]
        pending.total == 2
        (pending.items as List)*.orderNo == [o3.orderNo, o1.orderNo]

        and: '时间窗左闭右开，毫秒时间戳与 ISO-8601 均可'
        windowMillis.total == 1
        windowMillis.items[0].orderNo == o2.orderNo
        windowIso.total == 1
        windowIso.items[0].orderNo == o2.orderNo

        and: '多条件组合'
        combined.total == 1
        combined.items[0].orderNo == o2.orderNo

        and: '非法参数返回 400'
        invalidStatus == 400
        wrongRange == 400
        badFormat == 400
        tooLong == 400
    }

    def '订单号模糊搜索大小写不敏感、LIKE 通配符被转义，ADMIN 可跨客户组合筛选'() {
        given:
        def ua = newCustomer('oq-sa')
        def ub = newCustomer('oq-sb')
        def oa = createOrder(ua.user.userId, ua.token, "oq-search-${runId}-a")
        def ob = createOrder(ub.user.userId, ub.token, "oq-search-${runId}-b")
        String lower = oa.orderNo.toLowerCase()

        when:
        def mine = getMap("/api/orders?orderNo=${lower}".toString(), ua.token)
        def otherScope = getMap("/api/orders?orderNo=${lower}".toString(), ub.token)
        def percent = getMap('/api/orders?orderNo=%25', admin.token)
        def underscore = getMap('/api/orders?orderNo=_', admin.token)
        def adminSearch = getMap("/api/orders?customerId=${ua.user.userId}&status=PENDING_STOCK&orderNo=${oa.orderNo.substring(0, 6).toLowerCase()}".toString(), admin.token)

        then: '普通用户搜索范围仍限制在本人订单'
        mine.total == 1
        mine.items[0].orderNo == oa.orderNo
        otherScope.total == 0

        and: 'LIKE 通配符按字面量匹配，不会扩大结果集'
        percent.total == 0
        underscore.total == 0

        and: 'ADMIN 可跨客户按订单号 + 状态 + 客户组合筛选'
        adminSearch.total == 1
        adminSearch.items[0].orderNo == oa.orderNo
        ob.orderNo != oa.orderNo
    }

    def '支付单列表按归属过滤，ADMIN 可按客户过滤或查看全部'() {
        given:
        def ua = newCustomer('oq-pa')
        def ub = newCustomer('oq-pb')
        def oa = createOrder(ua.user.userId, ua.token, "oq-pay-${runId}-a")
        def ob = createOrder(ub.user.userId, ub.token, "oq-pay-${runId}-b")

        when:
        def listA = getMap('/api/payments?page=0&size=20', ua.token)
        def cross = status(HttpRequest.GET("/api/payments?customerId=${ub.user.userId}")
                .header('Authorization', "Bearer ${ua.token}"))
        def adminFiltered = getMap("/api/payments?customerId=${ua.user.userId}", admin.token)
        def adminAll = getMap('/api/payments?page=0&size=50', admin.token)

        then:
        listA.total == 1
        (listA.items as List).size() == 1
        listA.items[0].payNo == oa.payNo
        listA.items[0].orderNo == oa.orderNo
        listA.items[0].status == 'PENDING'
        listA.items[0].amountCents == oa.totalCents
        cross == 403
        adminFiltered.total == 1
        adminFiltered.items[0].payNo == oa.payNo
        adminAll.total >= 2
        (adminAll.items as List)*.payNo.containsAll([oa.payNo, ob.payNo])
    }
}
