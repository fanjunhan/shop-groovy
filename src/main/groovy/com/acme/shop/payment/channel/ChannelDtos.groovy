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

/** 验签通过后的<b>支付</b>回调结构。 */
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

/**
 * 验签通过后的<b>退款</b>回调结构（v4.8）。
 * 渠道异步通知退款结果时使用；渠道不支持异步退款回调时，
 * {@link com.acme.shop.payment.channel.PaymentChannel#verifyRefundCallback} 返回 null。
 */
@CompileStatic
@Serdeable
class RefundCallbackResult {
    String eventId              // 渠道侧通知唯一号，用于重放幂等
    String refundNo             // 平台侧退款单号
    String payNo                // 原支付单号（outTradeNo）
    String channelRefundNo      // 渠道侧退款单号
    String status               // SUCCEEDED | FAILED
    /** 渠道侧回传退款金额（分）；用于与本地退款单金额比对，防篡改/错账 */
    Long amountCents
    String message
    Long settledAtEpochMilli    // 渠道侧退款完成时间
    String rawBody              // 渠道原始报文
}
