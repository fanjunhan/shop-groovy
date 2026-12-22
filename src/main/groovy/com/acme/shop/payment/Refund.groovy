package com.acme.shop.payment

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty
import io.micronaut.data.annotation.Version
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 退款单（v3.7 新增）。当前为「订单全额退款」v1：
 * 一个已支付订单同一时刻最多一条 PENDING/SUCCEEDED 退款单，失败后允许再次发起。
 *
 * <pre>
 *   PENDING ──▶ SUCCEEDED   （渠道退款成功，订单 REFUNDING→REFUNDED，库存回补）
 *      └──────▶ FAILED       （渠道拒绝/异常，订单 REFUNDING→PAID，可重试）
 * </pre>
 *
 * <p>并发与幂等：订单状态条件迁移 PAID→REFUNDING 是唯一抢占点，
 * 同一订单的并发退款请求只可能有一个进入 PENDING；渠道调用在事务外执行，
 * 落终态时再用条件 UPDATE 兜底。
 */
@CompileStatic
@Serdeable
@MappedEntity('shop_refund')
class Refund {

    static enum Status {
        PENDING, SUCCEEDED, FAILED
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('refund_no')
    String refundNo

    @MappedProperty('order_id')
    Long orderId

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('payment_id')
    Long paymentId

    @MappedProperty('pay_no')
    String payNo

    @MappedProperty('customer_id')
    String customerId

    @MappedProperty('amount_cents')
    long amountCents

    @MappedProperty('currency')
    String currency = 'CNY'

    @MappedProperty('channel')
    String channel

    @MappedProperty('channel_refund_no')
    @Nullable
    String channelRefundNo

    @MappedProperty('status')
    Status status = Status.PENDING

    @MappedProperty('reason')
    @Nullable
    String reason

    /** 售后退货关联单号（v4.7）；普通 PAID 订单退款为空。 */
    @MappedProperty('return_no')
    @Nullable
    String returnNo

    @MappedProperty('failure_message')
    @Nullable
    String failureMessage

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    @MappedProperty('updated_at')
    Instant updatedAt = Instant.now()

    @MappedProperty('version')
    @Version
    long version

    Refund() {}
}
