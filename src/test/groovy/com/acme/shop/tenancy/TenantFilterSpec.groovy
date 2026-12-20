package com.acme.shop.tenancy

import com.acme.shop.domain.TenantUser
import com.acme.shop.error.ErrorBody
import com.acme.shop.repo.TenantUserRepository
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.micronaut.core.async.publisher.Publishers
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.filter.ServerFilterChain
import reactor.core.publisher.Flux
import spock.lang.Specification

import java.time.Instant

/**
 * TenantFilter 用户复核错误语义回归（finding-3）：
 * 1. 数据库查询异常 → 503 AUTH_BACKEND_UNAVAILABLE（不再伪装成 401 登录失效），且不继续执行后续链路；
 * 2. userId 无法解析、用户不存在/禁用、token_version 不一致 → 401 AUTH_REQUIRED；
 * 3. 校验通过 → 继续执行链路。
 */
class TenantFilterSpec extends Specification {

    private static final String SECRET = 'local-dev-secret-change-me-32chars-minimum!!'

    TenantUserRepository users
    TenantFilter filter
    def chain

    def setup() {
        users = Mock(TenantUserRepository)
        filter = new TenantFilter(SECRET, users)
        filter.tenantContext = new TenantContext()
        filter.userContext = new UserContext()
        filter.devAllowHeader = false
        chain = { HttpRequest<?> req -> Publishers.just(HttpResponse.ok()) } as ServerFilterChain
    }

    private static String token(String tenant = 'acme-corp', String userId = '7',
                                String username = 'u', String role = 'CUSTOMER', Long tv = 0L) {
        def builder = new JWTClaimsSet.Builder()
                .issuer('shop-groovy')
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .claim('tenant_id', tenant)
                .claim('user_id', userId)
                .claim('username', username)
                .claim('role', role)
        if (tv != null) builder.claim('tv', tv)
        def jws = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), builder.build())
        jws.sign(new MACSigner(SECRET.bytes))
        jws.serialize()
    }

    private static def request(String bearer) {
        HttpRequest.GET('/api/catalog').header('Authorization', "Bearer ${bearer}")
    }

    private def firstResponse(HttpRequest<?> req) {
        Flux.from(filter.doFilter(req, chain)).blockFirst()
    }

    private static TenantUser user(boolean active = true, int tokenVersion = 0) {
        new TenantUser(id: 7L, tenantId: 'acme-corp', username: 'u',
                passwordHash: 'x', role: 'CUSTOMER', active: active, tokenVersion: tokenVersion)
    }

    def '数据库查询异常时返回 503 AUTH_BACKEND_UNAVAILABLE 而不是 401'() {
        given:
        users.findByTenantIdAndId('acme-corp', 7L) >> { throw new RuntimeException('db down') }
        def chainCalled = false
        chain = { HttpRequest<?> req ->
            chainCalled = true
            Publishers.just(HttpResponse.ok())
        } as ServerFilterChain

        when:
        def resp = firstResponse(request(token()))

        then:
        resp.status.code == 503
        resp.body() instanceof ErrorBody
        (resp.body() as ErrorBody).code == 'AUTH_BACKEND_UNAVAILABLE'
        !chainCalled
    }

    def 'userId 无法解析为数字时按凭证无效返回 401'() {
        given:
        def req = request(token('acme-corp', 'not-numeric', 'u', 'CUSTOMER', 0L))

        when:
        def resp = firstResponse(req)

        then:
        resp.status.code == 401
        (resp.body() as ErrorBody).code == 'AUTH_REQUIRED'
        0 * users.findByTenantIdAndId(_, _)
    }

    def '用户不存在、禁用或 token_version 不一致时返回 401'() {
        given:
        def current = Optional.empty()
        users.findByTenantIdAndId('acme-corp', 7L) >> { current }

        when:
        def r1 = firstResponse(request(token()))
        current = Optional.of(user(false, 0))
        def r2 = firstResponse(request(token()))
        current = Optional.of(user(true, 2))
        def r3 = firstResponse(request(token()))

        then:
        r1.status.code == 401
        r2.status.code == 401
        r3.status.code == 401

        when: 'token 缺少 tv claim 同样视为凭证无效'
        current = Optional.of(user(true, 0))
        def r4 = firstResponse(request(token('acme-corp', '7', 'u', 'CUSTOMER', null)))

        then:
        r4.status.code == 401
    }

    def '用户启用且 token_version 匹配时放行'() {
        given:
        users.findByTenantIdAndId('acme-corp', 7L) >> Optional.of(user(true, 0))
        def seenTenant = null
        chain = { HttpRequest<?> req ->
            seenTenant = filter.tenantContext.get()
            Publishers.just(HttpResponse.ok())
        } as ServerFilterChain

        when:
        def resp = firstResponse(request(token()))

        then:
        resp.status.code == 200
        seenTenant == 'acme-corp'
    }
}
