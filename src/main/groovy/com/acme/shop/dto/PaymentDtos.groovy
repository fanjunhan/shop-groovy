package com.acme.shop.dto

import com.acme.shop.payment.Payment
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/** 发起支付请求。channel 缺省时用租户默认渠道。 */
@CompileStatic
@Serdeable
class ChargeRequest {
    @Nullable String channel
}

/** 重试支付请求。可换渠道。 */
@CompileStatic
@Serdeable
class RetryPaymentRequest {
    @Nullable String channel
}

/** 支付单视图。不返回渠道原始报文，避免泄漏渠道内部字段。 */
@CompileStatic
@Serdeable
class PaymentView {
    String payNo
    String orderNo
    String channel
    String status
    long amountCents
    String currency
    String channelTradeNo
    String failureCode
    String failureMessage
    Long expiresAtEpochMilli
    Long paidAtEpochMilli

    static PaymentView of(Payment p) {
        new PaymentView(payNo: p.payNo, orderNo: p.orderNo, channel: p.channel, status: p.status?.name(),
                amountCents: p.payAmountCents, currency: p.currency,
                channelTradeNo: Payment.isChargeClaim(p.channelTradeNo) ? null : p.channelTradeNo,
                failureCode: p.failureCode, failureMessage: p.failureMessage,
                expiresAtEpochMilli: p.expiresAt?.toEpochMilli(),
                paidAtEpochMilli: p.paidAt?.toEpochMilli())
    }
}

/** 预下单结果视图：给前端唤起收银台用。 */
@CompileStatic
@Serdeable
class ChargeView {
    String payNo
    String orderNo
    long amountCents
    String currency
    String channel
    /** 唤起凭据：URL / QR_CODE / APP_TOKEN */
    String credential
    String credentialType
    String channelTradeNo
}

/**
 * 渠道回调响应体。字段命名刻意保持通用（code/message），
 * 各渠道适配器在 Controller 层再映射成渠道要求的报文格式。
 */
@CompileStatic
@Serdeable
class CallbackAck {
    /** SUCCESS | FAIL | DUPLICATE | REJECT */
    String result
    @Nullable String message

    static CallbackAck ok(String msg = null) { new CallbackAck(result: 'SUCCESS', message: msg) }
    static CallbackAck dup(String msg = null) { new CallbackAck(result: 'DUPLICATE', message: msg) }
    static CallbackAck fail(String msg) { new CallbackAck(result: 'FAIL', message: msg) }
}
