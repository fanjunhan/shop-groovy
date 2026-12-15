package com.acme.shop.tenancy

import com.acme.shop.error.ErrorBody
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import groovy.transform.CompileStatic
import io.micronaut.core.async.propagation.ReactivePropagation
import io.micronaut.core.async.publisher.Publishers
import io.micronaut.core.propagation.PropagatedContext
import io.micronaut.core.propagation.ThreadPropagatedContextElement
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.Filter
import io.micronaut.http.filter.HttpServerFilter
import io.micronaut.http.filter.ServerFilterChain
import io.micronaut.context.annotation.Value
import jakarta.inject.Inject
import org.reactivestreams.Publisher
import reactor.core.publisher.Flux
import org.slf4j.MDC

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 从 JWT token 解析 tenantId + userId + role，注入 TenantContext / UserContext。
 * 同时保留 traceId 注入、MDC 日志、租户级并发限流。
 *
 * 鉴权流程：
 *  1) 登录/探针与支付渠道回调跳过用户鉴权（回调另有验签 + 金额校验）
 *  2) 尝试 Authorization: Bearer <token> → Nimbus SignedJWT 验签、校验 exp/iss 并解 claims
 *  3) claims 里必须有 tenant_id / user_id / username / role
 *  4) 全量校验通过 → TenantContext.set + UserContext.set
 *  5) 无 token / token 无效 → 返回 401 Unauthorized；管理端点要求 ADMIN
 */
@CompileStatic
@Filter(['/api/**', '/admin/**'])
class TenantFilter implements HttpServerFilter {

    private static final String AUTH_HEADER = 'Authorization'
    private static final String HEADER_TENANT = 'X-Tenant-Id'
    private static final String TRACE = 'X-Trace-Id'
    private static final String ISSUER = 'shop-groovy'
    private static final int MAX_CONCURRENCY = 100

    /** 跳过鉴权的路径前缀。 */
    private static final Set<String> PUBLIC_PREFIXES = [
        '/api/auth/login', '/api/auth/ping'
    ] as Set

    @Inject TenantContext tenantContext
    @Inject UserContext userContext

    /** Nimbus HMAC verifier —— 和 AuthService 的 signer 用同一个 secret。 */
    private final JWSVerifier verifier

    /** 开发便捷模式：允许用 X-Tenant-Id header 绕过 JWT。 */
    @Value('${shop.auth.dev-allow-header:false}')
    boolean devAllowHeader

    TenantFilter(@Value('${shop.auth.jwt-secret:local-dev-secret-change-me-32chars-minimum!!}') String jwtSecret) {
        this.verifier = new MACVerifier(jwtSecret.bytes)
    }

    private final ConcurrentHashMap<String, AtomicInteger> inflight = new ConcurrentHashMap<>()

    @Override
    Publisher<MutableHttpResponse<?>> doFilter(HttpRequest<?> request, ServerFilterChain chain) {

        // ---- 1. 跳过登录/探针与支付渠道回调 ----
        String path = request.path
        boolean publicAuthPath = PUBLIC_PREFIXES.any { path == it || path.startsWith("${it}/") }
        if (publicAuthPath || path.startsWith('/api/payments/notify/')) {
            return chain.proceed(request)
        }

        // ---- 2. 尝试 JWT 鉴权 ----
        String tenant = null
        String userId = null
        String username = null
        String role = null

        String authz = request.headers.get(AUTH_HEADER)
        if (authz && authz.regionMatches(true, 0, 'Bearer ', 0, 7)) {
            String token = authz.substring(7).trim()
            try {
                SignedJWT signed = SignedJWT.parse(token)
                JWTClaimsSet claims = signed.getJWTClaimsSet()
                Date now = new Date()
                boolean temporalValid = claims.expirationTime != null &&
                        claims.expirationTime.after(now) &&
                        (claims.notBeforeTime == null || !claims.notBeforeTime.after(now))
                boolean signatureValid = signed.verify(verifier)
                if (signed.header.algorithm == JWSAlgorithm.HS256 &&
                        signatureValid &&
                        ISSUER == claims.issuer &&
                        temporalValid) {
                    tenant = claims.getStringClaim('tenant_id')
                    userId = claims.getStringClaim('user_id')
                    username = claims.getStringClaim('username')
                    role = claims.getStringClaim('role')
                    if (!tenant || !userId || !username || !role) {
                        tenant = null
                        userId = null
                        username = null
                        role = null
                    }
                }
            } catch (Exception ignored) {
                // JWT parse / verify / claims 失败 —— 当作无有效 token
            }
        }

        // ---- 3. 开发便捷模式：X-Tenant-Id 代表本地调试身份（ADMIN） ----
        if (!tenant && devAllowHeader) {
            tenant = request.headers.get(HEADER_TENANT)
            if (tenant) {
                userId = 'dev-header'
                username = 'X-Tenant-Id'
                role = 'ADMIN'
            }
        }

        // ---- 4. 鉴权失败 → 401 ----
        if (!tenant) {
            return Publishers.just(
                HttpResponse.unauthorized().body(ErrorBody.of('AUTH_REQUIRED', '需要 Bearer token 或开发模式下的 X-Tenant-Id header')))
        }

        if (!tenant.matches(/^[a-z0-9_-]{2,32}$/)) {
            return Publishers.just(
                HttpResponse.badRequest(ErrorBody.of('TENANT_INVALID', 'tenantId 仅允许小写字母、数字、下划线、连字符')))
        }

        if (path.startsWith('/admin/') && role != 'ADMIN') {
            return Publishers.just(
                HttpResponse.status(HttpStatus.FORBIDDEN)
                    .body(ErrorBody.of('ADMIN_REQUIRED', '该端点需要 ADMIN 角色')))
        }

        // ---- 5. 租户级并发限流 ----
        def counter = inflight.computeIfAbsent(tenant) { new AtomicInteger(0) }
        if (counter.incrementAndGet() > MAX_CONCURRENCY) {
            counter.decrementAndGet()
            return Publishers.just(
                HttpResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ErrorBody.of('TENANT_RATE_LIMITED', "租户 ${tenant} 并发超过 ${MAX_CONCURRENCY}")))
        }

        // ---- 6. 注入上下文 + MDC ----
        String traceId = request.headers.get(TRACE) ?: UUID.randomUUID().toString()
        MDC.put('traceId', traceId)
        tenantContext.set(tenant)
        if (userId) userContext.set(userId, username ?: '', role ?: 'CUSTOMER')

        def ctx = PropagatedContext.getOrEmpty()
            .plus(new TenantPropagation(tenantContext, tenant))
        if (userId) ctx = ctx.plus(new UserPropagation(userContext, userId, username, role))

        Publisher<MutableHttpResponse<?>> upstream = chain.proceed(request)
        return Flux.from(ReactivePropagation.propagate(ctx, upstream))
                .map { MutableHttpResponse<?> resp ->
                    resp.header('X-Trace-Id', traceId)
                        .header(HEADER_TENANT, tenant)
                }
                .doFinally {
                    tenantContext.clear()
                    userContext.clear()
                    MDC.clear()
                    counter.decrementAndGet()
                }
    }

    private static class TenantPropagation implements ThreadPropagatedContextElement<String> {
        private final TenantContext tenantContext
        private final String tenant
        TenantPropagation(TenantContext tc, String t) { this.tenantContext = tc; this.tenant = t }
        @Override String updateThreadContext() { def prev = tenantContext.get(); tenantContext.set(tenant); prev }
        @Override void restoreThreadContext(String prev) { if (prev) tenantContext.set(prev) else tenantContext.clear() }
    }

    private static class UserPropagation implements ThreadPropagatedContextElement<UserContext.UserInfo> {
        private final UserContext userContext; private final String userId; private final String username; private final String role
        UserPropagation(UserContext uc, String id, String u, String r) { this.userContext = uc; this.userId = id; this.username = u; this.role = r }
        @Override UserContext.UserInfo updateThreadContext() { def prev = userContext.get(); userContext.set(userId, username, role); prev }
        @Override void restoreThreadContext(UserContext.UserInfo prev) { if (prev) userContext.set(prev.userId, prev.username, prev.role) else userContext.clear() }
    }
}
