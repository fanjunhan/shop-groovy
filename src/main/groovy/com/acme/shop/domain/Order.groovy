package com.acme.shop.domain

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 订单状态机（v3.1 扩展，修复项 3）。
 *
 * <pre>
 *   PENDING_STOCK ──▶ PAID ──▶ FULFILLED ──▶ COMPLETED（用户确认收货）
 *        │              │             │              │
 *        ├──▶ CANCELLED ◀┘             └──▶ RETURN_REQUESTED ──▶ RETURN_APPROVED ──▶ RETURN_RECEIVED
 *        │                                     │                                        │
 *        └──▶ EXPIRED                          └── 拒绝后恢复原 FULFILLED/COMPLETED    └──▶ REFUNDING ──▶ REFUNDED
 * </pre>
 *
 * <p>v3 只有 CREATED → PAID，问题是「扣库存」与「落单」之间以及「落单」「改状态」之间
 * 若进程崩溃，会留下已扣库存却永远停在 CREATED 的孤儿单，且没有预留记录可供回补。
 * v3.1 把订单先落 PENDING_STOCK 并同时写 stock_reservation，库存确认成功后才推进到 PAID，
 * 任何一步中断都由 OrderReconciliationJob 依据预留租约收敛。
 *
 * <p>状态迁移<b>必须</b>走 {@code OrderRepository#transition}（条件 UPDATE，带 from 状态），
 * 返回 0 行即代表竞争失败；本类的方法只负责本地校验与领域语义，不再直接被 Service 赋 status。
 */
@CompileStatic
@Serdeable
@MappedEntity('shop_order')
class Order {

    static enum Status {
        /** 已落库，库存扣减尚未确认 */
        PENDING_STOCK,
        /** 库存已确认、支付成功，可以发 order.placed */
        PAID,
        FULFILLED,
        /** 用户确认收货，交易完成，终态（v4.4） */
        COMPLETED,
        /** 已发货/已完成订单发起退货申请，等待审核（v4.7） */
        RETURN_REQUESTED,
        /** 退货申请已批准，等待寄回/收货（v4.7） */
        RETURN_APPROVED,
        /** 已收到退货但渠道退款未成功，可重试退款（v4.7） */
        RETURN_RECEIVED,
        /** 已发起退款，等待渠道结果（占用中，禁止重复退款） */
        REFUNDING,
        /** 全额退款完成，终态 */
        REFUNDED,
        /** 业务主动取消（库存不足 / 用户取消） */
        CANCELLED,
        /** 对账判定超时未确认 */
        EXPIRED
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('customer_id')
    String customerId

    @MappedProperty('status')
    Status status = Status.PENDING_STOCK

    @MappedProperty('total_cents')
    long totalCents

    @MappedProperty('currency')
    String currency = 'CNY'

    @MappedProperty('idempotency_key')
    String idempotencyKey

    /** 幂等租约持有者，仅用于排查，不参与业务判断 */
    @MappedProperty('idem_owner')
    @Nullable
    String idemOwner

    @MappedProperty('cancel_reason')
    @Nullable
    String cancelReason

    /** 发货物流单号（v4.3，仅 FULFILLED 订单有值） */
    @MappedProperty('tracking_no')
    @Nullable
    String trackingNo

    /** 承运商标识（v4.8，用于自动同步物流轨迹） */
    @MappedProperty('carrier')
    @Nullable
    String carrier

    /** 发货时间（v4.3） */
    @MappedProperty('fulfilled_at')
    @Nullable
    Instant fulfilledAt

    /** 用户确认收货时间（v4.4） */
    @MappedProperty('paid_at')
    @Nullable
    Instant paidAt

    @MappedProperty('received_at')
    @Nullable
    Instant receivedAt

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    @MappedProperty('expires_at')
    @Nullable
    Instant expiresAt

    @MappedProperty('version')
    @Version
    long version

    Order() {}

    /** 库存确认成功 → PAID。只有这个迁移才允许触发 order.placed。 */
    void markPaid() {
        ensure(Status.PENDING_STOCK, Status.PAID)
        status = Status.PAID
    }

    void markFulfilled() {
        ensure(Status.PAID, Status.FULFILLED)
        status = Status.FULFILLED
    }

    void markCompleted(Instant receivedAt = Instant.now()) {
        ensure(Status.FULFILLED, Status.COMPLETED)
        status = Status.COMPLETED
        this.receivedAt = receivedAt
    }

    void markCancelled(String reason = null) {
        if (status != Status.PENDING_STOCK && status != Status.PAID) {
            throw new ApiException.Conflict(
                "订单 ${orderNo} 状态 ${status} 不可取消", 'ORDER_STATE_INVALID')
        }
        status = Status.CANCELLED
        cancelReason = reason ?: 'USER_CANCEL'
    }

    /** 对账专用：只允许从 PENDING_STOCK 迁出，已支付订单绝不会被对账误杀。 */
    void markExpired() {
        ensure(Status.PENDING_STOCK, Status.EXPIRED)
        status = Status.EXPIRED
        cancelReason = 'RECONCILIATION_TIMEOUT'
    }

    @Transient
    boolean isTerminal() {
        status == Status.COMPLETED || status == Status.REFUNDED ||
                status == Status.CANCELLED || status == Status.EXPIRED
    }

    /** 是否已过支付/确认期限。仅 PENDING_STOCK 有意义。 */
    @Transient
    boolean isExpired(Instant now = Instant.now()) {
        status == Status.PENDING_STOCK && expiresAt != null && now.isAfter(expiresAt)
    }

    private void ensure(Status from, Status to) {
        if (status != from) {
            throw new ApiException.Conflict(
                "订单 ${orderNo} 状态 ${status}，不允许迁移到 ${to}", 'ORDER_STATE_INVALID')
        }
    }
}
