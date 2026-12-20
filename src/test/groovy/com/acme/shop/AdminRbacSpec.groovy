package com.acme.shop

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.repo.OutboxRepository
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

/**
 * 管理端细粒度权限（RBAC，v4.1）验证：
 * - AUDITOR：只读查看发件箱（DLQ/详情/统计）与审计日志，不能重放；
 * - OPERATOR：可查看并重放发件箱，不能查看审计日志；
 * - CUSTOMER：/admin/** 全部 403；
 * - 管理员仍保留全部权限。
 */
@MicronautTest(transactional = false)
class AdminRbacSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject OutboxRepository outbox

    final String runId = UUID.randomUUID().toString().take(8)
    OutboxEvent deadRow

    def setup() {
        deadRow = outbox.save(new OutboxEvent(TENANT, 'ORDER', "rbac-${runId}-${UUID.randomUUID().toString().take(4)}",
                'order.placed', '{}'))
        deadRow.status = OutboxEvent.Status.DEAD
        deadRow.attempts = 5
        deadRow.lastError = 'boom'
        outbox.update(deadRow)
    }

    def cleanup() {
        if (deadRow?.id) {
            outbox.deleteById(deadRow.id)
        }
    }

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: TENANT, username: username, password: password)
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/login', req), LoginResponse)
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

    private static HttpRequest<?> auth(HttpRequest<?> req, String token) {
        req.header('Authorization', "Bearer ${token}")
    }

    def 'AUDITOR 可只读查看发件箱与审计日志，但不能重放'() {
        given:
        def auditor = login('auditor', 'auditor123')
        def admin = login('admin', 'admin123')

        when:
        int stats = status(auth(HttpRequest.GET('/admin/outbox/stats'), auditor.token))
        int dead = status(auth(HttpRequest.GET('/admin/outbox/dead'), auditor.token))
        int detail = status(auth(HttpRequest.GET("/admin/outbox/${deadRow.id}".toString()), auditor.token))
        def auditPage = getMap('/admin/audit-logs', auditor.token)
        int replay = status(auth(HttpRequest.POST("/admin/outbox/${deadRow.id}/replay".toString(), ''), auditor.token))
        int replayAll = status(auth(HttpRequest.POST('/admin/outbox/replay-all', ''), auditor.token))
        int adminAudit = status(auth(HttpRequest.GET('/admin/audit-logs'), admin.token))

        then:
        stats == 200
        dead == 200
        detail == 200
        auditPage.page == 0
        auditPage.size == 20
        replay == 403
        replayAll == 403
        adminAudit == 200
        outbox.findById(deadRow.id).get().status == OutboxEvent.Status.DEAD
    }

    def 'OPERATOR 可查看并重放发件箱，但不能查看审计日志'() {
        given:
        def operator = login('operator', 'operator123')
        def admin = login('admin', 'admin123')

        when:
        int dead = status(auth(HttpRequest.GET('/admin/outbox/dead'), operator.token))
        int stats = status(auth(HttpRequest.GET('/admin/outbox/stats'), operator.token))
        int replay = status(auth(HttpRequest.POST("/admin/outbox/${deadRow.id}/replay".toString(), ''), operator.token))
        def event = getMap("/admin/outbox/${deadRow.id}".toString(), operator.token)
        int auditList = status(auth(HttpRequest.GET('/admin/audit-logs'), operator.token))
        int auditDetail = status(auth(HttpRequest.GET('/admin/audit-logs/1'), operator.token))
        def replayLogs = getMap("/admin/audit-logs?action=outbox_replay&resourceId=${deadRow.id}".toString(), admin.token)

        then:
        dead == 200
        stats == 200
        replay == 202
        event.status == 'PENDING'
        auditList == 403
        auditDetail == 403
        replayLogs.total == 1
        replayLogs.items[0].actorUsername == 'operator'
        replayLogs.items[0].actorRole == 'OPERATOR'
        replayLogs.items[0].detail.contains('order.placed')
    }

    def 'CUSTOMER 访问管理端点仍全部 403'() {
        given:
        def customer = login('customer', 'customer123')

        when:
        int stats = status(auth(HttpRequest.GET('/admin/outbox/stats'), customer.token))
        int audit = status(auth(HttpRequest.GET('/admin/audit-logs'), customer.token))
        int replay = status(auth(HttpRequest.POST("/admin/outbox/${deadRow.id}/replay".toString(), ''), customer.token))

        then:
        stats == 403
        audit == 403
        replay == 403
        outbox.findById(deadRow.id).get().status == OutboxEvent.Status.DEAD
    }
}
