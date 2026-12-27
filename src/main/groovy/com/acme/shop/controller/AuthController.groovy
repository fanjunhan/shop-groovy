package com.acme.shop.controller

import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.RefreshRequest
import com.acme.shop.error.ErrorBody
import com.acme.shop.service.AuthService
import com.acme.shop.tenancy.TenantContext
import com.acme.shop.tenancy.UserContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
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
    private final TenantContext tenantContext
    private final UserContext userContext

    AuthController(AuthService auth, TenantContext tenantContext, UserContext userContext) {
        this.auth = auth
        this.tenantContext = tenantContext
        this.userContext = userContext
    }

    /**
     * 租户登录。
     * POST /api/auth/login
     * Body: { "tenantId": "acme-corp", "username": "admin", "password": "..." }
     * Response 200: { token, expiresIn, tokenType, user: { userId, username, role } }
     * Response 401: { error: "LOGIN_FAILED", message: "用户名或密码错误" }
     */
    // BCrypt.checkpw（cost 10 约 60~100ms）与登录写库都是阻塞操作：
    // 必须卸载到 blocking executor，避免占满 Netty event loop 拖垮所有请求。
    @ExecuteOn(TaskExecutors.BLOCKING)
    @Post('/login')
    HttpResponse<LoginResponse> login(@Body LoginRequest req) {
        HttpResponse.ok(auth.login(req))
                .header('X-Tenant-Id', req.tenantId)
    }

    /**
     * 刷新令牌（公开端点，不要求 access token，也无需 X-Tenant-Id）。
     * POST /api/auth/refresh  Body: { "refreshToken": "..." }
     * Response 200: 与登录相同结构，返回新的 access token 与轮换后的 refresh token
     * Response 401: REFRESH_TOKEN_INVALID / REFRESH_TOKEN_REUSED / REFRESH_TOKEN_EXPIRED / USER_DISABLED
     */
    @Post('/refresh')
    HttpResponse<LoginResponse> refresh(@Body RefreshRequest req) {
        HttpResponse.ok(auth.refresh(req))
    }

    /**
     * 登出（需要有效 access token）。
     * 立即令当前用户所有 access token 失效（token_version+1）并吊销全部 refresh token。
     */
    @Post('/logout')
    Map logout() {
        auth.logout(tenantContext.require(), userContext.get()?.userId)
        [ok: true]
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
