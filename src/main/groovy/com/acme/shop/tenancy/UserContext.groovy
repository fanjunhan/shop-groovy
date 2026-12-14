package com.acme.shop.tenancy

import groovy.transform.CompileStatic
import jakarta.inject.Singleton

/**
 * 当前请求的用户上下文。和 TenantContext 并列，由 JwtAuthFilter 从 JWT 里注入。
 * ThreadLocal 存储；跨线程传递同 TenantContext 一样由 AuthPropagation 处理。
 */
@CompileStatic
@Singleton
class UserContext {

    private static final ThreadLocal<UserInfo> CURRENT = new ThreadLocal<>()

    UserInfo get() { CURRENT.get() }

    /** user 可能是匿名（public tenant 或 /api/auth/login 端点）。 */
    boolean present() { CURRENT.get() != null }

    void set(String userId, String username, String role) {
        CURRENT.set(new UserInfo(userId, username, role))
    }

    void clear() { CURRENT.remove() }

    /** 当前登录用户的轻量快照，避免传递整个实体。 */
    static class UserInfo {
        final String userId
        final String username
        final String role

        UserInfo(String userId, String username, String role) {
            this.userId = userId
            this.username = username
            this.role = role
        }
    }
}
