package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CallbackAck
import com.acme.shop.dto.ChargeView
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.PaymentView
import com.acme.shop.dto.ProductView
import com.acme.shop.payment.channel.DigestUtils
import com.acme.shop.payment.channel.MockChannel
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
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
 * 身份与授权收口验证：
 * 1. 普通用户只能按自己的 JWT user_id 访问购物车/订单；
 * 2. 支付单查询和操作按归属校验，ADMIN 可代看；
 * 3. 支付回调不信任 X-Tenant-Id，必须按 payNo 反查租户；
 * 4. 商品创建与库存初始化仅 ADMIN。
 */
@MicronautTest(transactional = false)
class IdentityScopeSpec extends Specification {

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject OrderRepository orderRepo
    @Inject MockChannel mockChannel

    LoginResponse admin
    LoginResponse scope1
    LoginResponse scope2
    ProductView product

    def setup() {
        ensureUser('scope1', 'scope123')
        ensureUser('scope2', 'scope123')
        admin = login('admin', 'admin123')
        scope1 = login('scope1', 'scope123')
        scope2 = login('scope2', 'scope123')

        product = listCatalog(scope1.token).first()
        def seeded = exchange(HttpRequest.POST("/api/inventory/${product.id}/seed", [total: 500])
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .header('Authorization', "Bearer ${admin.token}"))
        assert seeded.status.code == 200
    }

    private void ensureUser(String username, String password) {
        if (!users.findByTenantIdAndUsername('acme-corp', username).isPresent()) {
            users.save(new TenantUser('acme-corp', username, AuthService.hashPassword(password), 'CUSTOMER'))
        }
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

    private void addItem(String customerId, String token, String sku, int qty = 1) {
        def req = HttpRequest.POST("/api/cart/${customerId}/items", new AddCartRequest(sku: sku, qty: qty))
                .header('Authorization', "Bearer ${token}")
        def resp = exchange(req)
        assert resp.status.code in [200, 201]
    }

    private CreateOrderResponse createOrder(String customerId, String token, String key) {
        def req = HttpRequest.POST("/api/cart/${customerId}/orders",
                new CreateOrderRequest(customerId: customerId, idempotencyKey: key))
                .header('Authorization', "Bearer ${token}")
        httpClient.toBlocking().retrieve(req, CreateOrderResponse)
    }

    def '普通用户只能访问自己的购物车，ADMIN 可代操作'() {
        when:
        def own = status(HttpRequest.GET("/api/cart/${scope1.user.userId}")
                .header('Authorization', "Bearer ${scope1.token}"))
        def other = status(HttpRequest.GET("/api/cart/${scope2.user.userId}")
                .header('Authorization', "Bearer ${scope1.token}"))
        def adminView = status(HttpRequest.GET("/api/cart/${scope1.user.userId}")
                .header('Authorization', "Bearer ${admin.token}"))

        then:
        own == 200
        other == 403
        adminView == 200
    }

    def '下单只能以自己的 customerId 提交，订单归属 JWT user_id'() {
        given:
        addItem(scope1.user.userId, scope1.token, product.sku, 1)

        when:
        def forbidden = status(HttpRequest.POST("/api/cart/${scope2.user.userId}/orders",
                new CreateOrderRequest(customerId: scope2.user.userId, idempotencyKey: 'scope-forbidden-1'))
                .header('Authorization', "Bearer ${scope1.token}"))
        def order = createOrder(scope1.user.userId, scope1.token, 'scope-order-1')
        def saved = orderRepo.findByTenantIdAndOrderNo('acme-corp', order.orderNo).get()

        then:
        forbidden == 403
        order.orderNo != null
        order.payNo != null
        saved.customerId == scope1.user.userId
    }

    def '支付单查询与操作仅限本人，ADMIN 可查看'() {
        given:
        addItem(scope1.user.userId, scope1.token, product.sku, 1)
        def order = createOrder(scope1.user.userId, scope1.token, 'scope-pay-owner-1')

        when:
        def ownerGet = status(HttpRequest.GET("/api/payments/${order.payNo}")
                .header('Authorization', "Bearer ${scope1.token}"))
        def otherGet = status(HttpRequest.GET("/api/payments/${order.payNo}")
                .header('Authorization', "Bearer ${scope2.token}"))
        def otherCharge = status(HttpRequest.POST("/api/payments/${order.payNo}/charge", [:] as Map)
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .header('Authorization', "Bearer ${scope2.token}"))
        def adminGet = status(HttpRequest.GET("/api/payments/${order.payNo}")
                .header('Authorization', "Bearer ${admin.token}"))

        then:
        ownerGet == 200
        otherGet == 403
        otherCharge == 403
        adminGet == 200
    }

    def '回调不带租户头也能按 payNo 解析租户并完成入账'() {
        given:
        addItem(scope1.user.userId, scope1.token, product.sku, 1)
        def order = createOrder(scope1.user.userId, scope1.token, 'scope-callback-1')
        httpClient.toBlocking().retrieve(
                HttpRequest.POST("/api/payments/${order.payNo}/charge", [:] as Map)
                        .contentType(MediaType.APPLICATION_JSON_TYPE)
                        .header('Authorization', "Bearer ${scope1.token}"),
                ChargeView)

        def body = mockChannel.simulatePaidBody(order.payNo, order.totalCents)
        def sign = DigestUtils.sha256Hex(body + '|mock-secret')

        when: '伪造 X-Tenant-Id 头也应被忽略，租户由 payNo 反查'
        def ack = httpClient.toBlocking().retrieve(
                HttpRequest.POST('/api/payments/notify/MOCK', body)
                        .contentType(MediaType.APPLICATION_JSON_TYPE)
                        .header('X-Mock-Sign', sign)
                        .header('X-Tenant-Id', 'other-tenant'),
                CallbackAck)
        def payment = httpClient.toBlocking().retrieve(
                HttpRequest.GET("/api/payments/${order.payNo}")
                        .header('Authorization', "Bearer ${scope1.token}"),
                PaymentView)
        def savedOrder = orderRepo.findByTenantIdAndOrderNo('acme-corp', order.orderNo).get()

        then:
        ack.result == 'SUCCESS'
        payment.status == 'PAID'
        savedOrder.status == Order.Status.PAID
    }

    def '商品创建与库存初始化仅 ADMIN 可操作'() {
        when:
        def createProduct = status(HttpRequest.POST('/api/catalog?sku=HACK-1&name=hack&priceCents=1', '')
                .header('Authorization', "Bearer ${scope1.token}"))
        def seed = status(HttpRequest.POST("/api/inventory/${product.id}/seed", [total: 1])
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .header('Authorization', "Bearer ${scope1.token}"))

        then:
        createProduct == 403
        seed == 403
    }
}
