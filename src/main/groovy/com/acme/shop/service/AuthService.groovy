package com.acme.shop.service

import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.error.ApiException
import com.acme.shop.repo.TenantUserRepository
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import org.mindrot.jbcrypt.BCrypt
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.Date

/**
 * 租户登录服务 —— 原生 Nimbus JWT（不依赖 Micronaut Security filter）。
 *
 * 为什么不用 Micronaut Security filter？
 * 它的 filter 排在所有自定义 filter 之前，配置路径和白名单拦截一直有坑。
 * 我们直接用显式引入的 Nimbus 签 HS256 token，
 * TenantFilter 里也直接用 Nimbus 验签并校验过期时间与签发者。
 */
@CompileStatic
@Singleton
class AuthService {

    private static final log = LoggerFactory.getLogger(AuthService)

    private final TenantUserRepository users
    private final String jwtSecret
    private final long accessTokenTtlSeconds

    AuthService(TenantUserRepository users,
                @Value('${shop.auth.jwt-secret:local-dev-secret-change-me-32chars-minimum!!}') String jwtSecret,
                @Value('${shop.auth.access-token-ttl:3600}') long accessTokenTtlSeconds) {
        this.users = users
        this.jwtSecret = jwtSecret
        this.accessTokenTtlSeconds = accessTokenTtlSeconds
    }

    /** 登录。成功返回 access token；失败抛 Unauthorized（401）。 */
    LoginResponse login(LoginRequest req) {
        if (!req.tenantId || !req.username || !req.password) {
            throw new ApiException.BadRequest('tenantId/username/password 必填', 'LOGIN_BAD_REQUEST')
        }

        def user = users.findByTenantIdAndUsername(req.tenantId, req.username).orElse(null)
        if (user == null || !user.active) {
            log.warn('login failed tenant={} user={}: not found or inactive', req.tenantId, req.username)
            throw new ApiException.Unauthorized('用户名或密码错误', 'LOGIN_FAILED')
        }

        if (!BCrypt.checkpw(req.password, user.passwordHash)) {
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
        Instant now = Instant.now()
        Instant exp = now.plusSeconds(accessTokenTtlSeconds)

        def claims = new JWTClaimsSet.Builder()
                .subject("${user.tenantId}:${user.id}")
                .issuer('shop-groovy')
                .issueTime(Date.from(now))
                .expirationTime(Date.from(exp))
                .claim('tenant_id', user.tenantId)
                .claim('user_id', String.valueOf(user.id))
                .claim('username', user.username)
                .claim('role', user.role)
                .build()

        def jws = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims)
        jws.sign(new MACSigner(jwtSecret.bytes))
        jws.serialize()
    }
}
