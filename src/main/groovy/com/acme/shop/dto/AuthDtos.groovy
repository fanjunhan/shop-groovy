package com.acme.shop.dto

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/**
 * 登录请求。tenantId 必须放在请求体里，因为登录端点
 * 本身不依赖 X-Tenant-Id header（header 靠登录后的 JWT 携带）。
 */
@CompileStatic
@Serdeable
class LoginRequest {
    String tenantId
    String username
    String password

    /** 登录后是否返回 refresh token（默认 false，简化版只发 access token）。 */
    @Nullable
    boolean rememberMe
}

@CompileStatic
@Serdeable
class LoginResponse {
    String token          // JWT access token
    long expiresIn        // 秒
    String tokenType = 'Bearer'
    UserInfo user

    LoginResponse(String token, long expiresIn, String userId, String username, String role) {
        this.token = token
        this.expiresIn = expiresIn
        this.user = new UserInfo(userId, username, role)
    }

    @CompileStatic
    @Serdeable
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
