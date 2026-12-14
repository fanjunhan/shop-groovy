package com.acme.shop.service

import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.error.ApiException
import com.acme.shop.repo.TenantUserRepository
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Value
import io.micronaut.security.token.jwt.generator.JwtTokenGenerator
import jakarta.inject.Singleton
import org.mindrot.jbcrypt.BCrypt
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.HashMap

/**
 * 租户登录服务。
 *
 * 流程：查用户 → BCrypt 校验密码 → JwtTokenGenerator 签发 access token。
 * JWT claims 携带 tenantId / userId / role —— 鉴权过滤器从 token 解出来后，
 * 写入 TenantContext + UserContext。
 *
 * 安全要点：
 *  - 密码永远 BCrypt 比对，不漏明文
 *  - 登录失败不区分 "用户不存在" vs "密码错误"，统一返回 UNAUTHORIZED
 *  - JWT secret 由环境变量注入，绝不硬编码
 */
@CompileStatic
@Singleton
class AuthService {

    private static final log = LoggerFactory.getLogger(AuthService)

    private final TenantUserRepository users
    private final JwtTokenGenerator jwtGenerator
    private final long accessTokenTtlSeconds

    AuthService(TenantUserRepository users,
                JwtTokenGenerator jwtGenerator,
                @Value('${shop.auth.access-token-ttl:3600}') long accessTokenTtlSeconds) {
        this.users = users
        this.jwtGenerator = jwtGenerator
        this.accessTokenTtlSeconds = accessTokenTtlSeconds
    }

    /** 登录。成功返回 access token；失败抛 Unauthorized（401）。 */
    LoginResponse login(LoginRequest req) {
        if (!req.tenantId || !req.username || !req.password) {
            throw new ApiException.BadRequest('tenantId/username/password 必填', 'LOGIN_BAD_REQUEST')
        }

        // 统一 UNAUTHORIZED —— 不泄露是 "用户不存在" 还是 "密码错"
        def user = users.findByTenantIdAndUsername(req.tenantId, req.username).orElse(null)
        if (user == null || !user.active) {
            log.warn('login failed tenant={} user={}: not found or inactive', req.tenantId, req.username)
            throw new ApiException.Unauthorized('用户名或密码错误', 'LOGIN_FAILED')
        }

        if (!verifyPassword(req.password, user.passwordHash)) {
            log.warn('login failed tenant={} user={}: bad password', req.tenantId, req.username)
            throw new ApiException.Unauthorized('用户名或密码错误', 'LOGIN_FAILED')
        }

        String token = issueToken(user)
        users.updateLogin(user.id, Instant.now())

        log.info('login success tenant={} user={} role={}', user.tenantId, user.username, user.role)
        new LoginResponse(token, accessTokenTtlSeconds, String.valueOf(user.id), user.username, user.role)
    }

    /** 给明文密码打 BCrypt hash（注册/创建用户时用）。 */
    static String hashPassword(String raw) {
        BCrypt.hashpw(raw, BCrypt.gensalt(10))
    }

    private String issueToken(TenantUser user) {
        def claims = new HashMap<String, Object>()
        claims.put('tenant_id', user.tenantId)
        claims.put('user_id', user.id)
        claims.put('username', user.username)
        claims.put('role', user.role)

        // JwtTokenGenerator.generateToken(Map) → Optional<String>
        def tokenOpt = jwtGenerator.generateToken(claims)
        if (!tokenOpt.isPresent()) {
            log.error('JWT generation failed for tenant={} user={}', user.tenantId, user.username)
            throw new ApiException.InternalServerError('token generation failed', 'JWT_ERROR')
        }
        tokenOpt.get()
    }

    private static boolean verifyPassword(String raw, String hash) {
        BCrypt.checkpw(raw, hash)
    }
}
