package com.acme.shop

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.ProductView
import com.acme.shop.dto.RefreshRequest
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import com.acme.shop.service.CartService
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderService
import com.acme.shop.tenancy.TenantContext
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.time.Instant

/**
 * 审计日志（v4.0）验证：
 * 1. 登录成功、登出、refresh token 复用写入审计日志；仅 ADMIN 可查询（普通用户 403）；
 * 2. 订单取消、发件箱人工重放写入审计日志；
 * 3. 筛选（action/actorUserId/resourceId/时间窗）、详情、参数 400 与 404。
 */
@MicronautTest(transactional = false)
class AuditLogSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject CartService cart
    @Inject CatalogService catalog
    @Inject OrderService orders
    @Inject InventoryService inventory
    @Inject OutboxRepository outbox
    @Inject TenantContext tenantContext

    LoginResponse admin
    ProductView product
    final String runId = UUID.randomUUID().toString().take(8)

    def setup() {
        admin = login('admin', 'admin123')
        tenantContext.runAs(TENANT) {
            product = catalog.listActive().first()
            inventory.seed(TENANT, product.id, 100)
        }
    }

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: TENANT, username: username, password: password)
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/login', req), LoginResponse)
    }

    private TenantUser newUser(String prefix) {
        String username = "${prefix}-${runId}-${UUID.randomUUID().toString().take(4)}"
        users.save(new TenantUser(TENANT, username, AuthService.hashPassword('pass123'), 'CUSTOMER'))
    }

    private int status(HttpRequest<?> req) {
        try {
            httpClient.toBlocking().exchange(req).status.code
        } catch (HttpClientResponseException e) {
            e.response.status.code
        }
    }

    private Map getMap(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"), Map) as Map
    }

    private int adminStatus(HttpRequest<?> req) {
        status(req.header('Authorization', "Bearer ${admin.token}"))
    }

    def '登录、登出与 refresh token 复用写入审计日志，仅 ADMIN 可查询'() {
        given:
        def u = newUser('audit')
        def session = login(u.username, 'pass123')
        String userId = session.user.userId
        long future = Instant.now().plusSeconds(3600).toEpochMilli()

        when: '刷新后复用旧 refresh token，再登出'
        def rotated = httpClient.toBlocking().retrieve(
                HttpRequest.POST('/api/auth/refresh', new RefreshRequest(refreshToken: session.refreshToken)), LoginResponse)
        int reuse = status(HttpRequest.POST('/api/auth/refresh', new RefreshRequest(refreshToken: session.refreshToken)))
        int logout = status(HttpRequest.POST('/api/auth/logout', '')
                .header('Authorization', "Bearer ${rotated.token}"))

        def loginLogs = getMap("/admin/audit-logs?action=auth_login_success&actorUserId=${userId}", admin.token)
        def logoutLogs = getMap("/admin/audit-logs?action=AUTH_LOGOUT&actorUserId=${userId}", admin.token)
        def reuseLogs = getMap("/admin/audit-logs?action=AUTH_REFRESH_REUSE_DETECTED&actorUserId=${userId}", admin.token)
        def detail = getMap("/admin/audit-logs/${loginLogs.items[0].id}".toString(), admin.token)

        then:
        reuse == 401
        logout == 200
        loginLogs.total == 1
        loginLogs.items[0].actorUsername == u.username
        loginLogs.items[0].actorRole == 'CUSTOMER'
        loginLogs.items[0].resourceType == 'SESSION'
        logoutLogs.total == 1
        logoutLogs.items[0].actorUsername == u.username
        reuseLogs.total == 1
        reuseLogs.items[0].detail.contains('family=')
        detail.id == loginLogs.items[0].id
        detail.action == 'AUTH_LOGIN_SUCCESS'

        when: '普通用户访问审计日志返回 403'
        def fresh = login(u.username, 'pass123')
        int customerList = status(HttpRequest.GET('/admin/audit-logs')
                .header('Authorization', "Bearer ${fresh.token}"))
        int customerDetail = status(HttpRequest.GET("/admin/audit-logs/${loginLogs.items[0].id}".toString())
                .header('Authorization', "Bearer ${fresh.token}"))

        then:
        customerList == 403
        customerDetail == 403

        when: '参数校验与不存在/跨租户记录'
        int badTime = adminStatus(HttpRequest.GET('/admin/audit-logs?from=bad'))
        int badRange = adminStatus(HttpRequest.GET("/admin/audit-logs?from=${future}&to=0".toString()))
        int longAction = adminStatus(HttpRequest.GET("/admin/audit-logs?action=${'x' * 65}".toString()))
        int longActor = adminStatus(HttpRequest.GET("/admin/audit-logs?actorUserId=${'x' * 65}".toString()))
        int missing = adminStatus(HttpRequest.GET('/admin/audit-logs/999999999'))

        then:
        badTime == 400
        badRange == 400
        longAction == 400
        longActor == 400
        missing == 404
    }

    def '订单取消与发件箱人工重放写入审计日志'() {
        given:
        def u = newUser('audit2')
        def session = login(u.username, 'pass123')
        String userId = session.user.userId
        def orderResp = tenantContext.runAs(TENANT) {
            cart.clear(TENANT, userId)
            cart.addItem(TENANT, userId, product.sku, 1)
            orders.create(TENANT, userId, "audit-${runId}-${UUID.randomUUID().toString().take(4)}")
        }
        OutboxEvent row = null

        when:
        int cancelStatus = status(HttpRequest.POST("/api/orders/${orderResp.orderNo}/cancel?reason=AUDIT-CANCEL".toString(), '')
                .header('Authorization', "Bearer ${session.token}"))
        row = outbox.save(new OutboxEvent(TENANT, 'ORDER', "audit-agg-${runId}", 'order.placed', '{}'))
        row.status = OutboxEvent.Status.DEAD
        row.attempts = 5
        row.lastError = 'boom'
        outbox.update(row)
        int replayStatus = status(HttpRequest.POST("/admin/outbox/${row.id}/replay".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))

        def cancelLogs = getMap("/admin/audit-logs?action=order_cancelled&resourceId=${orderResp.orderNo}", admin.token)
        def replayLogs = getMap("/admin/audit-logs?action=outbox_replay&resourceId=${row.id}", admin.token)

        then:
        cancelStatus == 200
        replayStatus == 202
        cancelLogs.total == 1
        cancelLogs.items[0].actorUserId == userId
        cancelLogs.items[0].actorUsername == u.username
        cancelLogs.items[0].resourceType == 'ORDER'
        cancelLogs.items[0].detail.contains('AUDIT-CANCEL')
        cancelLogs.items[0].detail.contains('CANCELLED')
        replayLogs.total == 1
        replayLogs.items[0].actorUsername == 'admin'
        replayLogs.items[0].actorRole == 'ADMIN'
        replayLogs.items[0].detail.contains('order.placed')

        cleanup:
        if (row?.id) {
            outbox.deleteById(row.id)
        }
    }
}
