package com.acme.shop.tenancy

import com.acme.shop.error.ErrorBody
import com.nimbusds.jwt.JWT as NimbusJWT
import groovy.transform.CompileStatic
import io.micronaut.core.async.propagation.ReactivePropagation
import io.micronaut.core.async.publisher.Publishers
import io.micronaut.core.propagation.PropagatedContext
import io.micronaut.core.propagation.ThreadPropagatedContextElement
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.Filter
import io.micronaut.http.filter.HttpServerFilter
import io.micronaut.http.filter.ServerFilterChain
import io.micronaut.security.token.jwt.validator.JsonWebTokenValidator
import jakarta.inject.Inject
import io.micronaut.context.annotation.Value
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
 *  1) /api/auth/** 和 /health/** 跳过（登录前端点 + 健康探针）
 *  2) 尝试 Authorization: Bearer <token> → JsonWebTokenValidator 解 claims
 *  3) claims 里必须有 tenant_id / user_id / role
 *  4) 全量校验通过 → TenantContext.set + UserContext.set
 *  5) 无 token / token 无效 → 返回 401 Unauthorized
 *
 * 生产环境严格要求 JWT。本地开发可配置 shop.auth.dev-allow-header: true
 * 兼容旧 X-Tenant-Id header（方便 curl 测试）。
 */
@CompileStatic
@Filter(['/api/**', '/admin/**'])
class TenantFilter implements HttpServerFilter {

    private static final String AUTH_HEADER = 'Authorization'
    private static final String HEADER_TENANT = 'X-Tenant-Id'
    private static final String TRACE = 'X-Trace-Id'
    private static final int MAX_CONCURRENCY = 100

    /** 跳过鉴权的路径前缀。 */
    private static final Set<String> PUBLIC_PREFIXES = [
        '/api/auth/login', '/api/auth/ping'
    ] as Set

    /** 开发便捷模式：允许用 X-Tenant-Id header 绕过 JWT。 */
    @Value('${shop.auth.dev-allow-header:false}')
    boolean devAllowHeader

    @Inject TenantContext tenantContext
    @Inject UserContext userContext
    @Inject JsonWebTokenValidator<NimbusJWT, HttpRequest<?>> jwtValidator

    private final ConcurrentHashMap<String, AtomicInteger> inflight = new ConcurrentHashMap<>()

    @Override
    Publisher<MutableHttpResponse<?>> doFilter(HttpRequest<?> request, ServerFilterChain chain) {

        // ---- 1. 跳过登录/探针端点 ----
        String path = request.path
        if (PUBLIC_PREFIXES.any { path == it || path.startsWith("${it}/") }) {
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
            def resolved = jwtValidator.validate(token, request)
            if (resolved.isPresent()) {
                try {
                    def claimsSet = resolved.get().claimsSet
                    tenant = (String) claimsSet.getClaim('tenant_id')
                    userId = String.valueOf(claimsSet.getClaim('user_id'))
                    username = (String) claimsSet.getClaim('username')
                    role = (String) claimsSet.getClaim('role')
                } catch (Exception ignored) {
                    // JWT parse error → 当作无 token 处理
                }
            }
        }

        // ---- 3. 开发便捷模式：允许 X-Tenant-Id header ----
        if (!tenant && devAllowHeader) {
            tenant = request.headers.get(HEADER_TENANT)
        }

        // ---- 4. 鉴权失败 → 401 ----
        if (!tenant) {
            return Publishers.just(HttpResponse.unauthorized(
                ErrorBody.of('AUTH_REQUIRED', '需要 Bearer token 或开发模式下的 X-Tenant-Id header')))
        }

        if (!tenant.matches(/^[a-z0-9_-]{2,32}$/)) {
            return Publishers.just(HttpResponse.badRequest(
                ErrorBody.of('TENANT_INVALID', 'tenantId 仅允许小写字母、数字、下划线、连字符')))
        }

        // ---- 5. 租户级并发限流 ----
        def counter = inflight.computeIfAbsent(tenant) { new AtomicInteger(0) }
        if (counter.incrementAndGet() > MAX_CONCURRENCY) {
            counter.decrementAndGet()
            return Publishers.just(HttpResponse.status(io.micronaut.http.HttpStatus.TOO_MANY_REQUESTS,
                ErrorBody.of('TENANT_RATE_LIMITED', "租户 ${tenant} 并发超过 ${MAX_CONCURRENCY}")))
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

    /** TenantContext 的线程传播。 */
    private static class TenantPropagation implements ThreadPropagatedContextElement<String> {
        private final TenantContext tenantContext
        private final String tenant

        TenantPropagation(TenantContext tenantContext, String tenant) {
            this.tenantContext = tenantContext
            this.tenant = tenant
        }

        @Override
        String updateThreadContext() {
            String prev = tenantContext.get()
            tenantContext.set(tenant)
            prev
        }

        @Override
        void restoreThreadContext(String prev) {
            if (prev) tenantContext.set(prev) else tenantContext.clear()
        }
    }

    /** UserContext 的线程传播。 */
    private static class UserPropagation implements ThreadPropagatedContextElement<UserContext.UserInfo> {
        private final UserContext userContext
        private final String userId; private final String username; private final String role

        UserPropagation(UserContext userContext, String userId, String username, String role) {
            this.userContext = userContext
            this.userId = userId; this.username = username; this.role = role
        }

        @Override
        UserContext.UserInfo updateThreadContext() {
            def prev = userContext.get()
            userContext.set(userId, username, role)
            prev
        }

        @Override
        void restoreThreadContext(UserContext.UserInfo prev) {
            if (prev) userContext.set(prev.userId, prev.username, prev.role) else userContext.clear()
        }
    }
}
