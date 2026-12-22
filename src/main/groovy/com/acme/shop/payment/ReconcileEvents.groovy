package com.acme.shop.payment

import com.acme.shop.event.DomainEvent
import groovy.transform.CompileStatic
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 对账差异事件 —— 每日对账发现渠道侧状态/金额与本地不一致时发出。
 * 下游可以：触发人工告警、自动发起退款补偿、更新报表。
 */
@CompileStatic
@Serdeable
class ReconcileMismatch implements DomainEvent {

    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()

    String payNo
    String orderNo
    String channel
    String mismatchType   // AMOUNT_MISMATCH | STATUS_MISMATCH | CHANNEL_NOT_FOUND
    String localStatus
    String channelStatus
    String localAmount     // 分
    String channelAmount  // 分；可能为 null
    String detail

    ReconcileMismatch() {}

    ReconcileMismatch(String tenantId, String payNo, String orderNo, String channel,
                      String mismatchType, String localStatus, String channelStatus,
                      String localAmount, String channelAmount, String detail) {
        this.tenantId = tenantId
        this.payNo = payNo
        this.orderNo = orderNo
        this.channel = channel
        this.mismatchType = mismatchType
        this.localStatus = localStatus
        this.channelStatus = channelStatus
        this.localAmount = localAmount
        this.channelAmount = channelAmount
        this.detail = detail
    }

    @Override String type() { 'reconcile.mismatch' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }
}
