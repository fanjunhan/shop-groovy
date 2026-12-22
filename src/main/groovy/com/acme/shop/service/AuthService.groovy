package com.acme.shop.service

import com.acme.shop.domain.RefreshToken
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.RefreshRequest
import com.acme.shop.error.ApiException
import com.acme.shop.repo.RefreshTokenRepository
import com.acme.shop.repo.TenantUserRepository
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Value
import io.micronaut.transaction.TransactionOperations
import jakarta.inject.Singleton
import org.mindrot.jbcrypt.BCrypt
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.HexFormat
import java.util.UUID

/**
 * 租户登录 / 刷新 / 登出服务 —— 原生 Nimbus JWT（不依赖 Micronaut Security filter）。
 *
 * <h3>令牌模型</h3>
 * <ul>
 *   <li><b>access token</b>：HS256 JWT，携带 tenant_id / user_id / username / role / tv（token_version）。
 *       TenantFilter 每次请求会校验签名、过期时间，并用 tv 与库里用户比对，登出/禁用即时失效。</li>
 *   <li><b>refresh token</b>：不透明随机串（32 字节 Base64URL），库里只存 SHA-256 哈希；
 *       每次 refresh 轮换，旧 token 立即 revoked；若旧 token 被重复使用则吊销整个 family。</li>
 * </ul>
 */
@CompileStatic
@Singleton
class AuthService {

    private static final log = LoggerFactory.getLogger(AuthService)
    private static final SecureRandom RANDOM = new SecureRandom()
    private static final int REFRESH_TOKEN_BYTES = 32
    private static final int MAX_REFRESH_TOKEN_LENGTH = 256

    private final TenantUserRepository users
    private final RefreshTokenRepository refreshTokens
    private final TransactionOperations transactionOperations
    private final AuditService audit
    private final AuthRateLimitStrategy rateLimiter
    private final String jwtSecret
    private final long accessTokenTtlSeconds
    private final long refreshTokenTtlSeconds
    private final int loginMaxAttempts
    private final long loginWindowSeconds

    AuthService(TenantUserRepository users,
                RefreshTokenRepository refreshTokens,
                TransactionOperations transactionOperations,
                AuditService audit,
                AuthRateLimitStrategy rateLimiter,
                @Value('${shop.auth.jwt-secret:local-dev-secret-change-me-32chars-minimum!!}') String jwtSecret,
                @Value('${shop.auth.access-token-ttl:3600}') long accessTokenTtlSeconds,
                @Value('${shop.auth.refresh-token-ttl:2592000}') long refreshTokenTtlSeconds,
                @Value('${shop.auth.rate-limit.login-max-attempts:5}') int loginMaxAttempts,
                @Value('${shop.auth.rate-limit.login-window-seconds:60}') long loginWindowSeconds) {
        this.users = users
        this.refreshTokens = refreshTokens
        this.transactionOperations = transactionOperations
        this.audit = audit
        this.rateLimiter = rateLimiter
        this.jwtSecret = jwtSecret
        this.accessTokenTtlSeconds = accessTokenTtlSeconds
        this.refreshTokenTtlSeconds = refreshTokenTtlSeconds
        this.loginMaxAttempts = loginMaxAttempts
        this.loginWindowSeconds = loginWindowSeconds
    }

    /**
     * 登录。成功返回 access token + refresh token；失败抛 Unauthorized（401）。
     * 同一租户+用户名在窗口内连续失败达到上限（默认 5 次/60 秒）后返回 429，成功登录清零失败计数。
     */
    LoginResponse login(LoginRequest req) {
        if (!req.tenantId || !req.username || !req.password) {
            throw new ApiException.BadRequest('tenantId/username/password 必填', 'LOGIN_BAD_REQUEST')
        }

        String rateKey = "${req.tenantId.take(64)}|${req.username.trim().toLowerCase(java.util.Locale.ROOT).take(128)}"
        long nowMillis = System.currentTimeMillis()
        long windowMillis = loginWindowSeconds * 1000L
        long retryAfter = rateLimiter.retryAfterSeconds(rateKey, loginMaxAttempts, nowMillis, windowMillis)
        if (retryAfter > 0) {
            log.warn('login rate limited tenant={} user={} retryAfter={}s', req.tenantId, req.username, retryAfter)
            audit.record(req.tenantId, null, req.username, null, 'AUTH_LOGIN_RATE_LIMITED', 'SESSION',
                    req.username, "retryAfterSeconds=${retryAfter}")
            throw new ApiException.TooManyRequests("登录尝试过于频繁，请 ${retryAfter} 秒后重试", 'LOGIN_RATE_LIMITED')
        }

        def user = users.findByTenantIdAndUsername(req.tenantId, req.username).orElse(null)
        if (user == null || !user.active) {
            rateLimiter.recordFailure(rateKey, nowMillis, windowMillis)
            log.warn('login failed tenant={} user={}: not found or inactive', req.tenantId, req.username)
            audit.record(req.tenantId, null, req.username, null, 'AUTH_LOGIN_FAILED', 'SESSION',
                    req.username, 'USER_NOT_FOUND_OR_INACTIVE')
            throw new ApiException.Unauthorized('用户名或密码错误', 'LOGIN_FAILED')
        }

        if (!BCrypt.checkpw(req.password, user.passwordHash)) {
            rateLimiter.recordFailure(rateKey, nowMillis, windowMillis)
            log.warn('login failed tenant={} user={}: bad password', req.tenantId, req.username)
            audit.record(req.tenantId, String.valueOf(user.id), user.username, user.role, 'AUTH_LOGIN_FAILED',
                    'SESSION', user.username, 'BAD_PASSWORD')
            throw new ApiException.Unauthorized('用户名或密码错误', 'LOGIN_FAILED')
        }

        rateLimiter.reset(rateKey)
        String token = issueToken(user)
        IssuedRefresh refresh = issueRefreshValue()
        refreshTokens.save(new RefreshToken(tenantId: user.tenantId, userId: user.id,
                tokenHash: refresh.hash, familyId: UUID.randomUUID().toString(), expiresAt: refresh.expiresAt))
        users.updateLogin(user.id, Instant.now())

        log.info('login success tenant={} user={} role={}', user.tenantId, user.username, user.role)
        audit.record(user.tenantId, String.valueOf(user.id), user.username, user.role,
                'AUTH_LOGIN_SUCCESS', 'SESSION', String.valueOf(user.id), 'access+refresh issued')
        new LoginResponse(token, accessTokenTtlSeconds, String.valueOf(user.id), user.username, user.role,
                refresh.raw, refreshTokenTtlSeconds)
    }

    /**
     * 用 refresh token 换取新的 access token + 轮换后的 refresh token。
     * 旧 token 立即失效；已失效 token 被复用时吊销整条 family。
     */
    LoginResponse refresh(RefreshRequest req) {
        String raw = req?.refreshToken?.trim()
        if (!raw) {
            throw new ApiException.BadRequest('refreshToken 必填', 'REFRESH_TOKEN_REQUIRED')
        }
        if (raw.length() > MAX_REFRESH_TOKEN_LENGTH) {
            throw new ApiException.Unauthorized('refresh token 无效', 'REFRESH_TOKEN_INVALID')
        }
        RefreshToken row = refreshTokens.findByTokenHash(sha256(raw)).orElse(null)
        Instant now = Instant.now()
        if (row == null) {
            throw new ApiException.Unauthorized('refresh token 无效', 'REFRESH_TOKEN_INVALID')
        }
        if (row.revokedAt != null) {
            refreshTokens.revokeFamily(row.familyId, now)
            log.warn('refresh token reuse detected tenant={} userId={} family={}', row.tenantId, row.userId, row.familyId)
            audit.record(row.tenantId, row.userId != null ? String.valueOf(row.userId) : null, null, null,
                    'AUTH_REFRESH_REUSE_DETECTED', 'SESSION', row.userId != null ? String.valueOf(row.userId) : null,
                    "family=${row.familyId} revoked")
            throw new ApiException.Unauthorized('refresh token 已失效或被重复使用，请重新登录', 'REFRESH_TOKEN_REUSED')
        }
        if (!row.expiresAt.isAfter(now)) {
            throw new ApiException.Unauthorized('refresh token 已过期，请重新登录', 'REFRESH_TOKEN_EXPIRED')
        }
        TenantUser user = users.findByTenantIdAndId(row.tenantId, row.userId).orElse(null)
        if (user == null || !user.active) {
            refreshTokens.revokeAllByUser(row.tenantId, row.userId, now)
            throw new ApiException.Unauthorized('用户不存在或已禁用', 'USER_DISABLED')
        }

        IssuedRefresh next = issueRefreshValue()
        boolean rotated = transactionOperations.executeWrite { status ->
            if (refreshTokens.revokeIfActive(row.id, now, next.hash) != 1) {
                return false
            }
            refreshTokens.save(new RefreshToken(tenantId: user.tenantId, userId: user.id,
                    tokenHash: next.hash, familyId: row.familyId, expiresAt: next.expiresAt))
            true
        }
        if (!rotated) {
            refreshTokens.revokeFamily(row.familyId, now)
            throw new ApiException.Unauthorized('refresh token 并发使用，已吊销令牌族', 'REFRESH_TOKEN_REUSED')
        }
        String token = issueToken(user)
        log.info('token refreshed tenant={} user={}', user.tenantId, user.username)
        new LoginResponse(token, accessTokenTtlSeconds, String.valueOf(user.id), user.username, user.role,
                next.raw, refreshTokenTtlSeconds)
    }

    /** 登出：token_version +1 使所有 access token 立即失效，并吊销该用户全部 refresh token。 */
    void logout(String tenantId, String userId) {
        Long uid
        try {
            uid = Long.valueOf(userId)
        } catch (Exception ignored) {
            throw new ApiException.Unauthorized('需要有效的用户会话', 'AUTH_REQUIRED')
        }
        Instant now = Instant.now()
        TenantUser actor = users.findByTenantIdAndId(tenantId, uid).orElse(null)
        transactionOperations.executeWrite { status ->
            users.bumpTokenVersion(tenantId, uid, now)
            refreshTokens.revokeAllByUser(tenantId, uid, now)
            true
        }
        log.info('logout tenant={} userId={}', tenantId, uid)
        audit.record(tenantId, String.valueOf(uid), actor?.username, actor?.role,
                'AUTH_LOGOUT', 'SESSION', String.valueOf(uid), 'all access+refresh tokens revoked')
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
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(exp))
                .claim('tenant_id', user.tenantId)
                .claim('user_id', String.valueOf(user.id))
                .claim('username', user.username)
                .claim('role', user.role)
                .claim('tv', user.tokenVersion)
                .build()

        def jws = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims)
        jws.sign(new MACSigner(jwtSecret.bytes))
        jws.serialize()
    }

    private IssuedRefresh issueRefreshValue() {
        byte[] bytes = new byte[REFRESH_TOKEN_BYTES]
        RANDOM.nextBytes(bytes)
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        new IssuedRefresh(raw, sha256(raw), Instant.now().plusSeconds(refreshTokenTtlSeconds))
    }

    private static String sha256(String raw) {
        MessageDigest md = MessageDigest.getInstance('SHA-256')
        HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)))
    }

    private static class IssuedRefresh {
        final String raw
        final String hash
        final Instant expiresAt

        IssuedRefresh(String raw, String hash, Instant expiresAt) {
            this.raw = raw
            this.hash = hash
            this.expiresAt = expiresAt
        }
    }
}
