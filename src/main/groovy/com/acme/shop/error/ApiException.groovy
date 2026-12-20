package com.acme.shop.error

import groovy.transform.CompileStatic
import io.micronaut.http.HttpStatus

/** 业务异常基类：带 HTTP 状态与机器可读错误码，不泄漏堆栈给调用方。 */
@CompileStatic
sealed class ApiException extends RuntimeException permits
        ApiException.NotFound, ApiException.Conflict, ApiException.BadRequest, ApiException.PaymentRequired,
        ApiException.Unauthorized, ApiException.Forbidden, ApiException.TooManyRequests,
        ApiException.InternalServerError {

    final HttpStatus status
    final String code

    private ApiException(String message, HttpStatus status, String code) {
        super(message)
        this.status = status
        this.code = code
    }

    static final class NotFound extends ApiException {
        NotFound(String m, String c = 'NOT_FOUND') { super(m, HttpStatus.NOT_FOUND, c) }
    }

    static final class Conflict extends ApiException {
        Conflict(String m, String c = 'CONFLICT') { super(m, HttpStatus.CONFLICT, c) }
    }

    static final class BadRequest extends ApiException {
        BadRequest(String m, String c = 'BAD_REQUEST') { super(m, HttpStatus.BAD_REQUEST, c) }
    }

    static final class PaymentRequired extends ApiException {
        PaymentRequired(String m, String c = 'PAYMENT_REQUIRED') { super(m, HttpStatus.PAYMENT_REQUIRED, c) }
    }

    /** 401 未认证：缺 token / token 无效。 */
    static final class Unauthorized extends ApiException {
        Unauthorized(String m, String c = 'UNAUTHORIZED') { super(m, HttpStatus.UNAUTHORIZED, c) }
    }

    /** 403 无权限：已认证但无权访问该资源（非本人租户 / 角色不够）。 */
    static final class Forbidden extends ApiException {
        Forbidden(String m, String c = 'FORBIDDEN') { super(m, HttpStatus.FORBIDDEN, c) }
    }

    /** 429 限流：请求过于频繁，稍后重试。 */
    static final class TooManyRequests extends ApiException {
        TooManyRequests(String m, String c = 'TOO_MANY_REQUESTS') { super(m, HttpStatus.TOO_MANY_REQUESTS, c) }
    }

    /** 500 内部错误：通常是不可恢复的基础设施失败。 */
    static final class InternalServerError extends ApiException {
        InternalServerError(String m, String c = 'INTERNAL_ERROR') { super(m, HttpStatus.INTERNAL_SERVER_ERROR, c) }
    }
}
