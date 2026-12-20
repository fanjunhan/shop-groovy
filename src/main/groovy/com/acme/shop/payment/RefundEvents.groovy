package com.acme.shop.payment

import com.acme.shop.event.DomainEvent
import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * refund.succeeded —— 退款已成功。
 * 下游用途：通知用户、回冲积分/优惠券、财务记账。
 * 事件在订单已迁到 REFUNDED 且库存已回补之后才写入 outbox。
 */
@CompileStatic
@Serdeable
class RefundSucceeded implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String refundNo
    String orderNo
    String payNo
    String customerId
    long amountCents
    String currency
    String channel
    String channelRefundNo
    String reason

    RefundSucceeded() {}

    RefundSucceeded(String tenantId, String refundNo, String orderNo, String payNo, String customerId,
                    long amountCents, String currency, String channel, String channelRefundNo, String reason) {
        this.tenantId = tenantId
        this.refundNo = refundNo
        this.orderNo = orderNo
        this.payNo = payNo
        this.customerId = customerId
        this.amountCents = amountCents
        this.currency = currency
        this.channel = channel
        this.channelRefundNo = channelRefundNo
        this.reason = reason
    }

    @Override String type() { 'refund.succeeded' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getRefundNo() { refundNo }
    String getOrderNo() { orderNo }
    String getPayNo() { payNo }
    String getCustomerId() { customerId }
    long getAmountCents() { amountCents }
    String getCurrency() { currency }
    String getChannel() { channel }
    String getChannelRefundNo() { channelRefundNo }
    String getReason() { reason }
}

/**
 * refund.failed —— 渠道退款失败，订单已回滚到 PAID，可重新发起退款。
 */
@CompileStatic
@Serdeable
class RefundFailed implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String refundNo
    String orderNo
    String payNo
    String customerId
    long amountCents
    String currency
    String channel
    String code
    String message

    RefundFailed() {}

    RefundFailed(String tenantId, String refundNo, String orderNo, String payNo, String customerId,
                 long amountCents, String currency, String channel, String code, String message) {
        this.tenantId = tenantId
        this.refundNo = refundNo
        this.orderNo = orderNo
        this.payNo = payNo
        this.customerId = customerId
        this.amountCents = amountCents
        this.currency = currency
        this.channel = channel
        this.code = code
        this.message = message
    }

    @Override String type() { 'refund.failed' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getRefundNo() { refundNo }
    String getOrderNo() { orderNo }
    String getPayNo() { payNo }
    String getCustomerId() { customerId }
    long getAmountCents() { amountCents }
    String getCurrency() { currency }
    String getChannel() { channel }
    String getCode() { code }
    String getMessage() { message }
}
