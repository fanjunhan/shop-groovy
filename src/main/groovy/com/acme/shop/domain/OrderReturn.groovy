package com.acme.shop.domain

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
 * 售后退货单（v4.7）：FULFILLED/COMPLETED 订单的全额退货退款申请。
 *
 * <pre>
 *   REQUESTED ──批准──▶ APPROVED ──收货──▶ REFUNDING ──成功──▶ REFUNDED
 *       │                                      └──失败──▶ RECEIVED ──重试──▶ REFUNDING
 *       └──拒绝──▶ REJECTED（订单恢复原状态）
 * </pre>
 *
 * <p>订单状态与退货单状态通过带 from 状态的条件 UPDATE 同步推进，避免并发审批/收货重复处理。
 */
@CompileStatic
@Serdeable
@MappedEntity('order_return')
class OrderReturn {

    static enum Status {
        REQUESTED,
        APPROVED,
        REJECTED,
        RECEIVED,
        REFUNDING,
        REFUNDED
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('return_no')
    String returnNo

    @MappedProperty('order_id')
    Long orderId

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('customer_id')
    String customerId

    @MappedProperty('status')
    Status status = Status.REQUESTED

    @MappedProperty('previous_order_status')
    Order.Status previousOrderStatus

    @MappedProperty('reason')
    @Nullable
    String reason

    @MappedProperty('reject_reason')
    @Nullable
    String rejectReason

    @MappedProperty('return_tracking_no')
    @Nullable
    String returnTrackingNo

    @MappedProperty('refund_no')
    @Nullable
    String refundNo

    @MappedProperty('failure_message')
    @Nullable
    String failureMessage

    /** 申请退款金额（分）。null 或 0 表示全额退货退款；>0 表示部分金额。 */
    @MappedProperty('refund_amount_cents')
    @Nullable
    Long refundAmountCents

    /** 订单实付金额快照（分），创建退货单时固化，防并发修改后金额对账出错。 */
    @MappedProperty('order_amount_cents')
    @Nullable
    Long orderAmountCents

    @MappedProperty('approved_at')
    @Nullable
    Instant approvedAt

    @MappedProperty('rejected_at')
    @Nullable
    Instant rejectedAt

    @MappedProperty('received_at')
    @Nullable
    Instant receivedAt

    @MappedProperty('refunded_at')
    @Nullable
    Instant refundedAt

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    @MappedProperty('updated_at')
    Instant updatedAt = Instant.now()

    @MappedProperty('version')
    @Version
    long version

    OrderReturn() {}
}
