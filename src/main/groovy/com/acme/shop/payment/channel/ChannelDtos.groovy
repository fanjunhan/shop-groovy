package com.acme.shop.payment.channel

import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

/** 渠道预下单请求。只传必要字段，不传订单快照明细，降低渠道侧数据面。 */
@CompileStatic
@Serdeable
class CreateChargeRequest {
    String tenantId
    String payNo            // = outTradeNo，渠道幂等键
    String orderNo
    String customerId
    long amountCents
    String currency
    String subject          // 商品标题，渠道收银台展示
    /** 支付成功回跳地址（H5/PC 渠道用），可为 null */
    String returnUrl
    /** 渠道路由提示，如用户上次用的支付方式 */
    String channelHint
}

@CompileStatic
@Serdeable
class ChargeResult {
    /** 渠道侧预支付交易号 */
    String channelTradeNo
    /** 客户端唤起支付所需凭据：小程序/H5 token、二维码内容或跳转 URL */
    String credential
    /** 凭据类型：URL | QR_CODE | APP_TOKEN */
    String credentialType
    /** 渠道返回的原始报文，排障用，落库截断 */
    String rawResponse
}

/** 渠道查单结果。status 统一收敛为 PAID / PENDING / FAILED / NOT_FOUND。 */
@CompileStatic
@Serdeable
class ChannelQueryResult {
    String outTradeNo
    String channelTradeNo
    String status
    Long paidAmountCents
    String rawResponse

    boolean isPaid() { status == 'PAID' }
    boolean isFailed() { status == 'FAILED' }
}

/** 渠道退款请求。refundNo 是渠道侧幂等键。 */
@CompileStatic
@Serdeable
class RefundRequest {
    String tenantId
    String refundNo
    String payNo
    String orderNo
    String channelTradeNo
    long amountCents
    String currency
    String reason
}

/** 渠道退款结果。status 统一收敛为 SUCCEEDED / FAILED。 */
@CompileStatic
@Serdeable
class RefundResult {
    String refundNo
    String channelRefundNo
    String status
    String message
    String rawResponse

    boolean isSucceeded() { status == 'SUCCEEDED' }
}

/** 验签通过后的回调结构。 */
@CompileStatic
@Serdeable
class CallbackResult {
    String eventId          // 渠道侧通知唯一号，用于重放幂等
    String outTradeNo
    String channelTradeNo
    String status           // SUCCESS | FAILED | CLOSED
    Long amountCents
    Long paidAtEpochMilli
    /** 渠道原始报文，落 ledger 留证 */
    String rawBody
    /** 入账来源：CALLBACK / QUERY_BACKFILL */
    String source
}
