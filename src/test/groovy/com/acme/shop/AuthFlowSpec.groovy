package com.acme.shop

import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.micronaut.context.annotation.Value
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.time.Instant
import java.util.function.Supplier

@MicronautTest(transactional = false)
class AuthFlowSpec extends Specification {

    @Inject
    @Client('/')
    HttpClient httpClient

    @Value('${shop.auth.jwt-secret}')
    String jwtSecret

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: 'acme-corp', username: username, password: password)
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/login', req), LoginResponse)
    }

    private int status(Supplier<?> request) {
        try {
            httpClient.toBlocking().exchange(request.get())
            200
        } catch (HttpClientResponseException e) {
            e.response.status.code
        }
    }

    private String signedToken(String role, Instant expiry, String secret = jwtSecret) {
        def claims = new JWTClaimsSet.Builder()
                .issuer('shop-groovy')
                .subject('acme-corp:1')
                .issueTime(new Date())
                .expirationTime(Date.from(expiry))
                .claim('tenant_id', 'acme-corp')
                .claim('user_id', '1')
                .claim('username', 'admin')
                .claim('role', role)
                .build()
        def jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims)
        jwt.sign(new MACSigner(secret.bytes))
        jwt.serialize()
    }

    def '登录成功后可用 JWT 访问业务接口'() {
        given:
        def login = login('admin', 'admin123')

        expect:
        login.token
        login.expiresIn == 3600
        login.user.role == 'ADMIN'
        status {
            HttpRequest.GET('/api/catalog').header('Authorization', "Bearer ${login.token}")
        } == 200
    }

    def '错误密码和不存在的租户均返回 401'() {
        when:
        def req = new LoginRequest(tenantId: tenant, username: 'admin', password: password)
        def code = status { HttpRequest.POST('/api/auth/login', req) }

        then:
        code == 401

        where:
        tenant      | password
        'acme-corp' | 'wrong-password'
        'other'     | 'admin123'
    }

    def '无效、伪造和过期 token 均返回 401'() {
        given:
        def tokens = [
                'not-a-jwt',
                signedToken('ADMIN', Instant.now().minusSeconds(60)),
                signedToken('ADMIN', Instant.now().plusSeconds(3600), 'another-secret-at-least-32-bytes-long!!')
        ]

        when:
        def codes = tokens.collect { token ->
            status {
                HttpRequest.GET('/api/catalog').header('Authorization', "Bearer ${token}")
            }
        }

        then:
        codes == [401, 401, 401]
    }

    def '普通用户不能访问管理端点，管理员可以'() {
        given:
        def customer = login('customer', 'customer123')
        def admin = login('admin', 'admin123')

        expect:
        status {
            HttpRequest.GET('/admin/outbox/stats')
                    .header('Authorization', "Bearer ${customer.token}")
        } == 403
        status {
            HttpRequest.GET('/admin/outbox/stats')
                    .header('Authorization', "Bearer ${admin.token}")
        } == 200
    }
}
