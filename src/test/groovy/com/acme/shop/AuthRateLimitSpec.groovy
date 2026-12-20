package com.acme.shop

import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

/**
 * 登录失败限流与失败审计（v4.2）端到端验证：
 * - 同一租户+用户名连续 5 次失败后返回 429（即使随后密码正确也被限流）；
 * - 成功登录清零失败计数，之后重新累计；
 * - 未知用户失败同样计入限流并写入审计日志；
 * - AUTH_LOGIN_FAILED / AUTH_LOGIN_RATE_LIMITED 审计可被管理员查询。
 */
@MicronautTest(transactional = false)
class AuthRateLimitSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users

    final String runId = UUID.randomUUID().toString().take(8)

    private TenantUser newUser(String prefix) {
        String username = "${prefix}-${runId}-${UUID.randomUUID().toString().take(4)}"
        users.save(new TenantUser(TENANT, username, AuthService.hashPassword('pass123'), 'CUSTOMER'))
    }

    private int attemptLogin(String tenant, String username, String password) {
        try {
            httpClient.toBlocking().exchange(
                    HttpRequest.POST('/api/auth/login', new LoginRequest(tenantId: tenant, username: username, password: password)))
                    .status.code
        } catch (HttpClientResponseException e) {
            e.response.status.code
        }
    }

    private LoginResponse doLogin(String username, String password) {
        httpClient.toBlocking().retrieve(
                HttpRequest.POST('/api/auth/login', new LoginRequest(tenantId: TENANT, username: username, password: password)),
                LoginResponse)
    }

    private Map getMap(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"), Map) as Map
    }

    def '连续 5 次密码错误后第 6 次返回 429 并写入失败与限流审计'() {
        given:
        def u = newUser('rl')
        String username = u.username
        def admin = doLogin('admin', 'admin123')

        when:
        def failures = (1..5).collect { attemptLogin(TENANT, username, 'wrong-pass') }
        int blockedWrong = attemptLogin(TENANT, username, 'wrong-pass')
        int blockedCorrect = attemptLogin(TENANT, username, 'pass123')
        def failedLogs = getMap("/admin/audit-logs?action=auth_login_failed&resourceId=${username}".toString(), admin.token)
        def limitedLogs = getMap("/admin/audit-logs?action=auth_login_rate_limited&resourceId=${username}".toString(), admin.token)

        then:
        failures.every { it == 401 }
        blockedWrong == 429
        blockedCorrect == 429
        failedLogs.total == 5
        failedLogs.items.every { it.actorUsername == username }
        failedLogs.items.every { it.actorRole == 'CUSTOMER' }
        failedLogs.items.every { it.detail == 'BAD_PASSWORD' }
        limitedLogs.total == 2
        limitedLogs.items.every { it.actorUserId == null }
        limitedLogs.items.every { it.detail.startsWith('retryAfterSeconds=') }
    }

    def '成功登录清零失败计数，未知用户失败同样受限并写入审计'() {
        given:
        def u = newUser('rl2')
        String username = u.username
        String unknown = "ghost-${runId}"
        def admin = doLogin('admin', 'admin123')

        when: '先失败 2 次，再成功登录清零'
        int firstTwo = [1, 2].count { attemptLogin(TENANT, username, 'bad') == 401 }
        int success = attemptLogin(TENANT, username, 'pass123')
        def afterResetFailures = (1..5).collect { attemptLogin(TENANT, username, 'bad') }
        int afterResetBlocked = attemptLogin(TENANT, username, 'pass123')

        def ghostFailures = (1..5).collect { attemptLogin(TENANT, unknown, 'whatever') }
        int ghostBlocked = attemptLogin(TENANT, unknown, 'whatever')
        def ghostLogs = getMap("/admin/audit-logs?action=auth_login_failed&resourceId=${unknown}".toString(), admin.token)

        then:
        firstTwo == 2
        success == 200
        afterResetFailures.every { it == 401 }
        afterResetBlocked == 429
        ghostFailures.every { it == 401 }
        ghostBlocked == 429
        ghostLogs.total == 5
        ghostLogs.items.every { it.actorUserId == null }
        ghostLogs.items.every { it.actorUsername == unknown }
        ghostLogs.items.every { it.detail == 'USER_NOT_FOUND_OR_INACTIVE' }
    }
}
