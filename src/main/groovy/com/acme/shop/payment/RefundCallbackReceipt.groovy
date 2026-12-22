package com.acme.shop.payment

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant

/**
 * 退款回调收据：渠道退款通知的<b>重放屏障</b>（v4.8 新增）。
 *
 * <p>设计与 CallbackReceipt 一致：唯一索引 uk_refund_callback_event 保证
 * 同一渠道 eventId 只处理一次，先插收据、后处理业务。
 */
@CompileStatic
@MappedEntity('refund_callback_receipt')
class RefundCallbackReceipt {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('refund_no')
    String refundNo

    @MappedProperty('channel')
    String channel

    /** 渠道侧通知唯一号 */
    @MappedProperty('event_id')
    String eventId

    /** SUCCEEDED|FAILED */
    @MappedProperty('outcome')
    String outcome

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    RefundCallbackReceipt() {}

    RefundCallbackReceipt(String tenantId, String refundNo, String channel, String eventId, String outcome) {
        this.tenantId = tenantId
        this.refundNo = refundNo
        this.channel = channel
        this.eventId = eventId
        this.outcome = outcome
    }
}
