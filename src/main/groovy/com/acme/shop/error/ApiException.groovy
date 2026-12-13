package com.acme.shop.error

import groovy.transform.CompileStatic
import io.micronaut.http.HttpStatus

/** 业务异常基类：带 HTTP 状态与机器可读错误码，不泄漏堆栈给调用方。 */
@CompileStatic
sealed class ApiException extends RuntimeException permits
        ApiException.NotFound, ApiException.Conflict, ApiException.BadRequest, ApiException.PaymentRequired {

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
}
