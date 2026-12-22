package com.acme.shop.service

import groovy.transform.CompileStatic

/**
 * 登录失败限流策略接口。实现类可以是单实例内存（默认）或 Redis 全局限流（生产）。
 *
 * <p>同一 key 在指定时间窗口内的失败次数超过 maxAttempts 时，返回 retryAfterSeconds > 0，
 * 表示客户端需等待多少秒后再尝试。
 */
@CompileStatic
interface AuthRateLimitStrategy {

    /**
     * 判断 key 是否已被限流。返回 0 表示允许尝试；大于 0 表示需等待的秒数。
     */
    long retryAfterSeconds(String key, int maxAttempts, long nowMillis, long windowMillis)

    /** 记录一次登录失败；窗口外的旧失败记录会被清理。 */
    void recordFailure(String key, long nowMillis, long windowMillis)

    /** 登录成功后清零该 key 的失败记录。 */
    void reset(String key)

    /** 当前跟踪的 key 数（监控/测试用）。 */
    int trackedKeys()

    /** 指定 key 在窗口内的失败次数（监控/测试用）。 */
    int failureCount(String key, long nowMillis, long windowMillis)
}
