package com.acme.shop.controller

import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.error.ErrorBody
import com.acme.shop.service.AuthService
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Post
import org.slf4j.LoggerFactory

/**
 * 租户登录。端点特殊：
 *  - 不要求 X-Tenant-Id header（认证之前还没 tenant context）
 *  - 请求体里带 tenantId
 *  - 登录成功返回 Bearer token，后续请求放 Authorization header
 */
@CompileStatic
@Controller('/api/auth')
class AuthController {

    private static final log = LoggerFactory.getLogger(AuthController)
    private final AuthService auth

    AuthController(AuthService auth) {
        this.auth = auth
    }

    /**
     * 租户登录。
     * POST /api/auth/login
     * Body: { "tenantId": "acme-corp", "username": "admin", "password": "..." }
     * Response 200: { token, expiresIn, tokenType, user: { userId, username, role } }
     * Response 401: { error: "LOGIN_FAILED", message: "用户名或密码错误" }
     */
    @Post('/login')
    HttpResponse<LoginResponse> login(@Body LoginRequest req) {
        HttpResponse.ok(auth.login(req))
                .header('X-Tenant-Id', req.tenantId)
    }

    /**
     * 健康探针：公开端点，不要求认证。
     * POST /api/auth/ping → 200 { ok: true }
     */
    @Post('/ping')
    Map ping() {
        [ok: true, ts: System.currentTimeMillis()]
    }
}
