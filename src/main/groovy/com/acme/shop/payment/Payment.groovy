package com.acme.shop.payment

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty
import io.micronaut.data.annotation.Transient
import io.micronaut.data.annotation.Version
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 支付单（v3.2 新增）。一个订单可以有多条支付单：首次支付失败/超时后允许换新渠道重试，
 * 但<b>同一时刻最多只有一条处于可支付态</b>，由部分唯一索引 uk_payment_tenant_order_active 保证。
 *
 * <pre>
 *   PENDING ──▶ PAID         （渠道回调成功，终态）
 *      │
 *      ├──────▶ FAILED       （渠道明确失败/关单，终态，可换新支付单重试）
 *      └──────▶ CLOSED       （本地关单：订单过期/取消，或超时回收，终态）
 * </pre>
 *
 * <p><b>金额不可变</b>：payAmountCents 在支付单创建时从订单快照而来，之后任何路径都不修改。
 * 回调金额与它不一致一律拒绝，这是防「篡改金额支付」的最后一道闸。
 *
 * <p>状态迁移一律走 PaymentRepository#transition（条件 UPDATE），返回 0 即竞争失败，无锁幂等。
 */
@CompileStatic
@Serdeable
@MappedEntity('shop_payment')
class Payment {

    static enum Status {
        PENDING, PAID, FAILED, CLOSED
    }

    /** 可继续推进的非终态集合，供条件更新 IN 使用。 */
    static final List<Status> ACTIVE = [Status.PENDING]

    /** 预下单原子占位前缀：调渠道前先 CAS 占位，避免并发双调产生孤儿渠道交易。 */
    static final String CHARGE_CLAIM_PREFIX = 'C:'

    static String newChargeClaim() {
        CHARGE_CLAIM_PREFIX + UUID.randomUUID().toString().replace('-', '')
    }

    static boolean isChargeClaim(String tradeNo) {
        tradeNo != null && tradeNo.startsWith(CHARGE_CLAIM_PREFIX)
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    /** 业务支付单号，对外暴露，作为渠道请求的 outTradeNo */
    @MappedProperty('pay_no')
    String payNo

    @MappedProperty('order_id')
    Long orderId

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('customer_id')
    String customerId

    /** 渠道标识，如 MOCK / ALIPAY / WECHAT */
    @MappedProperty('channel')
    String channel

    /** 渠道侧交易号，回调时回填，唯一（部分索引：仅非空） */
    @MappedProperty('channel_trade_no')
    @Nullable
    String channelTradeNo

    @MappedProperty('status')
    Status status = Status.PENDING

    /** 应付金额，创建后不可变 */
    @MappedProperty('pay_amount_cents')
    long payAmountCents

    @MappedProperty('currency')
    String currency = 'CNY'

    /** 支付截止时间，与订单支付期限一致；过期由 PaymentExpiryJob 关单 */
    @MappedProperty('expires_at')
    @Nullable
    Instant expiresAt

    @MappedProperty('paid_at')
    @Nullable
    Instant paidAt

    @MappedProperty('failure_code')
    @Nullable
    String failureCode

    @MappedProperty('failure_message')
    @Nullable
    String failureMessage

    /** 业务幂等键（下单 idem key + 渠道），保证同渠道重复发起拿到同一支付单 */
    @MappedProperty('idempotency_key')
    @Nullable
    String idempotencyKey

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    @MappedProperty('updated_at')
    Instant updatedAt = Instant.now()

    @MappedProperty('version')
    @Version
    long version

    Payment() {}

    static boolean isTerminal(Status s) { s == Status.PAID || s == Status.FAILED || s == Status.CLOSED }

    @Transient
    boolean isTerminal() { isTerminal(status) }

    /** 渠道回调是否可作用于本单。已终态 → false，调用方据此判定「重复回调」。 */
    boolean canAcceptCallback() { status == Status.PENDING }

    void ensurePending() {
        if (status != Status.PENDING) {
            throw new ApiException.Conflict("支付单 ${payNo} 状态 ${status} 不可操作", 'PAYMENT_STATE_INVALID')
        }
    }

    /** 校验回调金额。金额不符是攻击或脏数据，必须硬失败并告警，绝不能「以渠道金额为准」。 */
    void verifyAmount(long channelAmountCents) {
        if (channelAmountCents != payAmountCents) {
            throw new ApiException.Conflict(
                "支付金额不一致: 应付 ${payAmountCents} 实付 ${channelAmountCents}", 'PAYMENT_AMOUNT_MISMATCH')
        }
    }
}
