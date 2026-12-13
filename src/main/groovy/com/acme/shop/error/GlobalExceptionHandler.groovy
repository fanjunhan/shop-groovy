package com.acme.shop.error

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Produces
import io.micronaut.http.server.exceptions.ExceptionHandler
import jakarta.inject.Singleton
import org.slf4j.MDC

/**
 * 统一出口：业务异常映射为状态码 + 结构化错误体；
 * 非业务异常一律 500 且不回显内部信息，细节只进日志（带 traceId）。
 */
@CompileStatic
@Singleton
@Produces('application/json')
class GlobalExceptionHandler implements ExceptionHandler<ApiException, HttpResponse<ErrorBody>> {

    @Override
    HttpResponse<ErrorBody> handle(HttpRequest request, ApiException ex) {
        if (ex.status.code >= 500) {
            logError(ex)
        }
        HttpResponse.status(ex.status)
            .body(ErrorBody.of(ex.code, ex.message, MDC.get('traceId'), request?.path))
    }

    private static void logError(ApiException ex) {
        def logger = org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler)
        logger.error('[{}] {}', ex.code, ex.message, ex)
    }
}

/** 兜底：任何未预期异常 → 500，避免堆栈外泄。 */
@CompileStatic
@Singleton
@Requires(classes = Throwable)
@Produces('application/json')
class FallbackExceptionHandler implements ExceptionHandler<Throwable, HttpResponse<ErrorBody>> {

    @Override
    HttpResponse<ErrorBody> handle(HttpRequest request, Throwable ex) {
        def logger = org.slf4j.LoggerFactory.getLogger(FallbackExceptionHandler)
        logger.error('unhandled: {}', ex.message, ex)
        HttpResponse.serverError(ErrorBody.of('INTERNAL_ERROR', 'Internal server error',
            MDC.get('traceId'), request?.path))
    }
}
