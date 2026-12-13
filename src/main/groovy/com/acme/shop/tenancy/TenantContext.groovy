package com.acme.shop.tenancy

import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.MDC

/**
 * 请求级租户上下文。底层走 ThreadLocal；若启用虚拟线程调度，
 * 需配合 Micronaut Loom Carrier，MDC 同样基于 ThreadLocal 自动继承场景要显式传递。
 */
@CompileStatic
@Singleton
class TenantContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>()

    String get() {
        return CURRENT.get()
    }

    String require() {
        def t = CURRENT.get()
        if (!t) throw new IllegalStateException('Tenant context missing')
        t
    }

    void set(String tenantId) {
        CURRENT.set(tenantId)
        MDC.put('tenant', tenantId)
    }

    void clear() {
        CURRENT.remove()
        MDC.remove('tenant')
    }

    /** 在给定租户下执行，退出自动清理，防 ThreadLocal 泄漏。 */
    <T> T runAs(String tenantId, Closure<T> block) {
        String prev = CURRENT.get()
        try {
            set(tenantId)
            return block.call()
        } finally {
            if (prev) set(prev) else clear()
        }
    }
}
