package com.acme.shop

import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.RefreshRequest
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
 * 认证生命周期（v3.8）验证：
 * 1. 登录签发 refresh token；refresh 轮换并返回新 access token；旧 refresh token 复用触发整族吊销；
 * 2. 登出后 token_version+1，旧 access token 与 refresh token 立即失效；
 * 3. 禁用用户后旧 access token / refresh token 立即失效；
 * 4. 非法或缺失 refresh token 返回 401 / 400。
 */
@MicronautTest(transactional = false)
class AuthSessionSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: TENANT, username: username, password: password)
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/login', req), LoginResponse)
    }

    private HttpResponseResult call(HttpRequest<?> req) {
        try {
            def resp = httpClient.toBlocking().exchange(req)
            new HttpResponseResult(resp.status.code, null)
        } catch (HttpClientResponseException e) {
            def body = e.response.getBody(Map).orElse(null) as Map
            new HttpResponseResult(e.response.status.code, body?.code as String)
        }
    }

    private HttpResponseResult refresh(String refreshToken) {
        call(HttpRequest.POST('/api/auth/refresh', new RefreshRequest(refreshToken: refreshToken)))
    }

    private LoginResponse refreshOk(String refreshToken) {
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/refresh', new RefreshRequest(refreshToken: refreshToken)), LoginResponse)
    }

    private int catalogStatus(String token) {
        call(HttpRequest.GET('/api/catalog').header('Authorization', "Bearer ${token}")).status
    }

    static class HttpResponseResult {
        final int status
        final String code
        HttpResponseResult(int status, String code) { this.status = status; this.code = code }
    }

    def '登录签发 refresh token，刷新轮换新令牌；旧 refresh token 复用吊销整族'() {
        given:
        def first = login('customer', 'customer123')

        expect: '登录响应包含 refresh token'
        first.token
        first.expiresIn == 3600
        first.refreshToken
        first.refreshToken != first.token
        first.refreshExpiresIn > first.expiresIn

        when: '用 refresh token 换新令牌'
        def second = refreshOk(first.refreshToken)

        then: 'access token 与 refresh token 均已轮换'
        second.token
        second.token != first.token
        second.refreshToken
        second.refreshToken != first.refreshToken
        second.user.userId == first.user.userId
        second.user.role == 'CUSTOMER'
        catalogStatus(second.token) == 200
        catalogStatus(first.token) == 200   // 未登出，旧 access token 仍在有效期内

        when: '重复使用已轮换掉的旧 refresh token'
        def reused = refresh(first.refreshToken)

        then: '旧 token 复用被识别并吊销整条令牌族'
        reused.status == 401
        reused.code == 'REFRESH_TOKEN_REUSED'

        and: '同一 family 的新 refresh token 也已被吊销'
        refresh(second.refreshToken).status == 401

        and: '重新登录可恢复'
        def third = login('customer', 'customer123')
        catalogStatus(third.token) == 200
    }

    def '登出后旧 access token 与 refresh token 立即失效'() {
        given:
        def session = login('customer', 'customer123')
        assert catalogStatus(session.token) == 200

        when:
        def logout = call(HttpRequest.POST('/api/auth/logout', '')
                .header('Authorization', "Bearer ${session.token}"))

        then:
        logout.status == 200
        catalogStatus(session.token) == 401
        refresh(session.refreshToken).status == 401
        call(HttpRequest.POST('/api/auth/logout', '')).status == 401

        and: '重新登录获得的新令牌可用'
        def next = login('customer', 'customer123')
        catalogStatus(next.token) == 200
    }

    def '禁用用户后 access token 与 refresh token 立即失效'() {
        given:
        String username = "dis-${UUID.randomUUID().toString().take(8)}"
        users.save(new TenantUser(TENANT, username, AuthService.hashPassword('pass123'), 'CUSTOMER'))
        def session = login(username, 'pass123')
        assert catalogStatus(session.token) == 200

        when:
        def u = users.findByTenantIdAndUsername(TENANT, username).get()
        u.active = false
        users.save(u)

        then:
        catalogStatus(session.token) == 401
        def refreshed = refresh(session.refreshToken)
        refreshed.status == 401
        refreshed.code in ['USER_DISABLED', 'REFRESH_TOKEN_REUSED']
    }

    def '缺失或非法 refresh token 返回 400 / 401'() {
        when:
        def missing = call(HttpRequest.POST('/api/auth/refresh', new RefreshRequest(refreshToken: '')))
        def invalid = refresh('not-a-real-refresh-token')

        then:
        missing.status == 400
        missing.code == 'REFRESH_TOKEN_REQUIRED'
        invalid.status == 401
        invalid.code == 'REFRESH_TOKEN_INVALID'
    }
}
