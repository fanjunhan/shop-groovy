package com.acme.shop.error

import com.fasterxml.jackson.annotation.JsonInclude
import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

@CompileStatic
@Serdeable
@JsonInclude(JsonInclude.Include.NON_NULL)
class ErrorBody {
    String code
    String message
    String traceId
    String path

    ErrorBody() {}

    ErrorBody(String code, String message, String traceId, String path) {
        this.code = code
        this.message = message
        this.traceId = traceId
        this.path = path
    }

    static ErrorBody of(String code, String message, String traceId = null, String path = null) {
        return new ErrorBody(code, message, traceId, path)
    }
}
