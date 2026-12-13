package com.acme.shop.payment

import com.acme.shop.event.DomainEvent
import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * payment.created —— 支付单已创建，渠道预下单完成。
 * 下游用途：支付超时提醒（「15 分钟内未付款」）、埋点漏斗。
 * 注意：<b>不是</b>资金事件，不要触发发货。
 */
@CompileStatic
@Serdeable
class PaymentCreated implements DomainEvent {

    private String eventId = UUID.randomUUID().toString()
    private String tenantId
    private Instant occurredAt = Instant.now()
    private String payNo
    private String orderNo
    private String channel
    private long amountCents

    PaymentCreated() {}

    PaymentCreated(String tenantId, String payNo, String orderNo, String channel, long amountCents) {
        this.tenantId = tenantId
        this.payNo = payNo
        this.orderNo = orderNo
        this.channel = channel
        this.amountCents = amountCents
    }

    @Override String type() { 'payment.created' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getPayNo() { payNo }
    String getOrderNo() { orderNo }
    String getChannel() { channel }
    long getAmountCents() { amountCents }
}

/**
 * payment.succeeded —— 资金到账确认。
 * <p><b>这是唯一允许触发履约的事件</b>。由回调或查单兜底触发，且必定在
 * 订单已迁到 PAID 之后才写入 outbox，因此下游收到它时订单状态一定已是 PAID。
 */
@CompileStatic
@Serdeable
class PaymentSucceeded implements DomainEvent {

    private String eventId = UUID.randomUUID().toString()
    private String tenantId
    private Instant occurredAt = Instant.now()
    private String payNo
    private String orderNo
    private String customerId
    private long amountCents
    private String currency
    private String channel
    private String channelTradeNo
    /** CALLBACK | QUERY_BACKFILL，下游可据此区分实时与补偿路径 */
    private String source

    PaymentSucceeded() {}

    PaymentSucceeded(String tenantId, String payNo, String orderNo, String customerId,
                     long amountCents, String currency, String channel, String channelTradeNo, String source) {
        this.tenantId = tenantId
        this.payNo = payNo
        this.orderNo = orderNo
        this.customerId = customerId
        this.amountCents = amountCents
        this.currency = currency
        this.channel = channel
        this.channelTradeNo = channelTradeNo
        this.source = source
    }

    @Override String type() { 'payment.succeeded' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getPayNo() { payNo }
    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    long getAmountCents() { amountCents }
    String getCurrency() { currency }
    String getChannel() { channel }
    String getChannelTradeNo() { channelTradeNo }
    String getSource() { source }
}

/**
 * payment.failed —— 支付终态失败（渠道明确拒绝/关单，或本地超时关单）。
 * 下游用途：释放营销资源、通知用户、漏斗统计。订单是否取消由调用方决策，
 * 事件本身只陈述「这笔支付单没成功」。
 */
@CompileStatic
@Serdeable
class PaymentFailed implements DomainEvent {

    private String eventId = UUID.randomUUID().toString()
    private String tenantId
    private Instant occurredAt = Instant.now()
    private String payNo
    private String orderNo
    private String channel
    private String code
    private String message
    /** CALLBACK | EXPIRY_JOB | USER_CLOSE */
    private String source

    PaymentFailed() {}

    PaymentFailed(String tenantId, String payNo, String orderNo, String channel,
                  String code, String message, String source) {
        this.tenantId = tenantId
        this.payNo = payNo
        this.orderNo = orderNo
        this.channel = channel
        this.code = code
        this.message = message
        this.source = source
    }

    @Override String type() { 'payment.failed' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getPayNo() { payNo }
    String getOrderNo() { orderNo }
    String getChannel() { channel }
    String getCode() { code }
    String getMessage() { message }
    String getSource() { source }
}
