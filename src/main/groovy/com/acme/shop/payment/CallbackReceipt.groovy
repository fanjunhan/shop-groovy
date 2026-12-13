package com.acme.shop.payment

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant

/**
 * 回调收据：渠道通知的<b>重放屏障</b>（v3.2 新增）。
 *
 * <p>为什么不能只靠 payment.status 判断重复？渠道会重试，且可能并发投递同一个 eventId 两次。
 * 若两个线程同时读到 PENDING，就会双重入账。这里用 <code>uk_payment_channel_event</code>
 * 唯一索引做「先插收据、后处理业务」：插入成功才有资格推进支付单，插入冲突即判定重放直接 ack。
 *
 * <p>收据与支付单状态变更在<b>同一个本地事务</b>内，同生共死：
 * 业务失败回滚则收据一起消失，渠道重试还能再进来，不会把一次失败永久记成已处理。
 */
@CompileStatic
@MappedEntity('payment_callback_receipt')
class CallbackReceipt {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('payment_id')
    Long paymentId

    @MappedProperty('channel')
    String channel

    /** 渠道侧通知唯一号 */
    @MappedProperty('event_id')
    String eventId

    /** SUCCESS|FAILED|CLOSED，便于审计「重放通知是否与首次一致」 */
    @MappedProperty('outcome')
    String outcome

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    CallbackReceipt() {}

    CallbackReceipt(String tenantId, Long paymentId, String channel, String eventId, String outcome) {
        this.tenantId = tenantId
        this.paymentId = paymentId
        this.channel = channel
        this.eventId = eventId
        this.outcome = outcome
    }
}
