package com.acme.shop.payment

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant

/**
 * 支付台账：只追加、不更新的资金流水（v3.2 新增）。
 *
 * <p>支付单状态是「当前值」，会被覆盖；台账是「发生过什么」，用于：
 * <ol>
 *   <li><b>渠道对账</b>：与渠道侧账单逐笔比对本方记录，找长款/短款；</li>
 *   <li><b>事后举证</b>：争议退款时还原当时渠道返回的原始报文；</li>
 *   <li><b>迁移回放</b>：换渠道或重放事件时有一份不可变事实源。</li>
 * </ol>
 *
 * <p>写入与支付单状态变更在同一个本地事务内，因此「状态已改但没留痕」不可能发生。
 */
@CompileStatic
@MappedEntity('payment_ledger')
class PaymentLedger {

    static enum Action {
        /** 本地创建支付单 */
        CREATED,
        /** 渠道预下单成功 */
        CHARGE_CREATED,
        /** 回调/查单确认收款 */
        PAID,
        /** 渠道明确失败 */
        FAILED,
        /** 本地关单 */
        CLOSED,
        /** 退款发起与到账 */
        REFUND_REQUESTED,
        REFUNDED,
        /** 渠道退款失败（未发生资金移动） */
        REFUND_FAILED,
        /** 对账差异标记 */
        RECONCILE_MISMATCH
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('payment_id')
    Long paymentId

    @MappedProperty('pay_no')
    String payNo

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('action')
    Action action

    /** 该笔金额；非资金动作（如 CHARGE_CREATED）可为 0 */
    @MappedProperty('amount_cents')
    long amountCents

    @MappedProperty('currency')
    String currency = 'CNY'

    @MappedProperty('channel')
    String channel

    @MappedProperty('channel_trade_no')
    @Nullable
    String channelTradeNo

    /** 触发来源：CALLBACK / QUERY_BACKFILL / EXPIRY_JOB / USER / RECONCILE */
    @MappedProperty('source')
    @Nullable
    String source

    /** 渠道原始报文，截断后落库，排障与举证用 */
    @MappedProperty(value = 'raw_payload', definition = 'VARCHAR(2000)')
    @Nullable
    String rawPayload

    @MappedProperty('occurred_at')
    Instant occurredAt = Instant.now()

    PaymentLedger() {}

    PaymentLedger(String tenantId, Long paymentId, String payNo, String orderNo, Action action,
                  long amountCents, String currency, String channel, String channelTradeNo,
                  String source, String rawPayload) {
        this.tenantId = tenantId
        this.paymentId = paymentId
        this.payNo = payNo
        this.orderNo = orderNo
        this.action = action
        this.amountCents = amountCents
        this.currency = currency ?: 'CNY'
        this.channel = channel
        this.channelTradeNo = channelTradeNo
        this.source = source
        this.rawPayload = truncate(rawPayload)
    }

    private static final String TRUNCATED_SUFFIX = '...[truncated]'

    /** 截断后总长度保证不超过 max（后缀计入上限），重复调用幂等。 */
    static String truncate(String s, int max = 2000) {
        if (s == null) return null
        if (max <= 0) return ''
        if (s.length() <= max) return s
        if (max <= TRUNCATED_SUFFIX.length()) return s.substring(0, max)
        s.substring(0, max - TRUNCATED_SUFFIX.length()) + TRUNCATED_SUFFIX
    }

    /** 幂等补齐：同一支付单同一动作在同一秒内重复记录时，业务侧可先查再决定是否写。 */
    static boolean isMoneyAction(Action a) {
        a == Action.PAID || a == Action.REFUNDED || a == Action.REFUND_REQUESTED
    }
}
