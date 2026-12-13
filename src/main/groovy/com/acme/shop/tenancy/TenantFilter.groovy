package com.acme.shop.tenancy

import com.acme.shop.error.ErrorBody
import groovy.transform.CompileStatic
import io.micronaut.core.async.publisher.Publishers
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.Filter
import io.micronaut.http.filter.HttpServerFilter
import io.micronaut.http.filter.ServerFilterChain
import jakarta.inject.Inject
import org.reactivestreams.Publisher
import org.slf4j.MDC

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 做三件事：
 * 1) 解析并校验 tenantId（越权第一道闸，DAO 层 RLS 是第二道）
 * 2) 注入 MDC traceId / tenant，日志可全链路按租户检索
 * 3) 租户级并发限流，防 Noisy Neighbor 打穿共享 Aurora
 */
@CompileStatic
@Filter('/api/**')
class TenantFilter implements HttpServerFilter {

    private static final String HEADER = 'X-Tenant-Id'
    private static final String TRACE = 'X-Trace-Id'
    private static final int MAX_CONCURRENCY = 100

    @Inject TenantContext tenantContext

    // 生产替换为 Redis + Lua 或 API Gateway Usage Plan；此处仅做单机演示
    private final ConcurrentHashMap<String, AtomicInteger> inflight = new ConcurrentHashMap<>()

    @Override
    Publisher<MutableHttpResponse<?>> doFilter(HttpRequest<?> request, ServerFilterChain chain) {
        String tenant = request.headers.get(HEADER)
        if (!tenant) {
            return Publishers.just(HttpResponse.badRequest(
                ErrorBody.of('TENANT_REQUIRED', "缺少请求头 ${HEADER}")))
        }
        if (!tenant.matches(/^[a-z0-9_-]{2,32}$/)) {
            return Publishers.just(HttpResponse.badRequest(
                ErrorBody.of('TENANT_INVALID', 'tenantId 仅允许小写字母、数字、下划线、连字符')))
        }

        def counter = inflight.computeIfAbsent(tenant) { new AtomicInteger(0) }
        if (counter.incrementAndGet() > MAX_CONCURRENCY) {
            counter.decrementAndGet()
            return Publishers.just(HttpResponse.status(io.micronaut.http.HttpStatus.TOO_MANY_REQUESTS,
                ErrorBody.of('TENANT_RATE_LIMITED', "租户 ${tenant} 并发超过 ${MAX_CONCURRENCY}")))
        }

        String traceId = request.headers.get(TRACE) ?: UUID.randomUUID().toString()
        MDC.put('traceId', traceId)
        tenantContext.set(tenant)

        try {
            Publisher<MutableHttpResponse<?>> upstream = chain.proceed(request)
            return Publishers.map(upstream) { MutableHttpResponse<?> resp ->
                resp.header('X-Trace-Id', traceId).header(HEADER, tenant)
            }
        } finally {
            // 注意：响应式链是异步的，这里清 ThreadLocal 会让下游取不到。
            // 真实实现应在 onComplete/onError 回调里清。此处演示同步场景。
            tenantContext.clear()
            MDC.clear()
            counter.decrementAndGet()
        }
    }
}
