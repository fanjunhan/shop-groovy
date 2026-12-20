package com.acme.shop.dto

import groovy.transform.CompileStatic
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

    /** 保留兼容字段；当前登录一律签发 refresh token。 */
    boolean rememberMe
}

/** 刷新令牌请求（公开端点 /api/auth/refresh，不要求 access token）。 */
@CompileStatic
@Serdeable
class RefreshRequest {
    String refreshToken
}

@CompileStatic
@Serdeable
class LoginResponse {
    String token          // JWT access token
    long expiresIn        // access token 有效期（秒）
    String tokenType = 'Bearer'
    UserInfo user
    String refreshToken   // 不透明刷新令牌（轮换式，每次 refresh 后旧值失效）
    long refreshExpiresIn // 刷新令牌有效期（秒）

    LoginResponse(String token, long expiresIn, String userId, String username, String role,
                  String refreshToken, long refreshExpiresIn) {
        this.token = token
        this.expiresIn = expiresIn
        this.refreshToken = refreshToken
        this.refreshExpiresIn = refreshExpiresIn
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
