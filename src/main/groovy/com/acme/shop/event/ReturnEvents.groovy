package com.acme.shop.event

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/** 退货申请已创建（v4.7）。 */
@CompileStatic
@Serdeable
class ReturnRequested implements DomainEvent {
    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String returnNo
    String orderNo
    String customerId
    String reason

    ReturnRequested() {}

    ReturnRequested(String tenantId, String returnNo, String orderNo, String customerId, String reason) {
        this.tenantId = tenantId
        this.returnNo = returnNo
        this.orderNo = orderNo
        this.customerId = customerId
        this.reason = reason
    }

    @Override String type() { 'return.requested' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getReturnNo() { returnNo }
    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    String getReason() { reason }
}

/** 退货申请已批准（v4.7）。 */
@CompileStatic
@Serdeable
class ReturnApproved implements DomainEvent {
    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String returnNo
    String orderNo
    String customerId

    ReturnApproved() {}

    ReturnApproved(String tenantId, String returnNo, String orderNo, String customerId) {
        this.tenantId = tenantId
        this.returnNo = returnNo
        this.orderNo = orderNo
        this.customerId = customerId
    }

    @Override String type() { 'return.approved' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getReturnNo() { returnNo }
    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
}

/** 退货申请被拒绝（v4.7），订单恢复原 FULFILLED/COMPLETED 状态。 */
@CompileStatic
@Serdeable
class ReturnRejected implements DomainEvent {
    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String returnNo
    String orderNo
    String customerId
    String reason

    ReturnRejected() {}

    ReturnRejected(String tenantId, String returnNo, String orderNo, String customerId, String reason) {
        this.tenantId = tenantId
        this.returnNo = returnNo
        this.orderNo = orderNo
        this.customerId = customerId
        this.reason = reason
    }

    @Override String type() { 'return.rejected' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getReturnNo() { returnNo }
    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    String getReason() { reason }
}

/** 已收到退货商品（v4.7），后续由退款流程完成资金退还。 */
@CompileStatic
@Serdeable
class ReturnReceived implements DomainEvent {
    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String returnNo
    String orderNo
    String customerId
    @Nullable String returnTrackingNo
    Instant receivedAt = Instant.now()

    ReturnReceived() {}

    ReturnReceived(String tenantId, String returnNo, String orderNo, String customerId,
                   @Nullable String returnTrackingNo, Instant receivedAt) {
        this.tenantId = tenantId
        this.returnNo = returnNo
        this.orderNo = orderNo
        this.customerId = customerId
        this.returnTrackingNo = returnTrackingNo
        this.receivedAt = receivedAt
    }

    @Override String type() { 'return.received' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getReturnNo() { returnNo }
    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    @Nullable String getReturnTrackingNo() { returnTrackingNo }
    Instant getReceivedAt() { receivedAt }
}

/** 退货退款完成（v4.7）。 */
@CompileStatic
@Serdeable
class ReturnRefunded implements DomainEvent {
    String eventId = UUID.randomUUID().toString()
    String tenantId
    Instant occurredAt = Instant.now()
    String returnNo
    String orderNo
    String customerId
    String refundNo
    long amountCents
    String currency

    ReturnRefunded() {}

    ReturnRefunded(String tenantId, String returnNo, String orderNo, String customerId,
                   String refundNo, long amountCents, String currency) {
        this.tenantId = tenantId
        this.returnNo = returnNo
        this.orderNo = orderNo
        this.customerId = customerId
        this.refundNo = refundNo
        this.amountCents = amountCents
        this.currency = currency
    }

    @Override String type() { 'return.refunded' }
    @Override String eventId() { eventId }
    @Override String tenantId() { tenantId }
    @Override Instant occurredAt() { occurredAt }

    String getReturnNo() { returnNo }
    String getOrderNo() { orderNo }
    String getCustomerId() { customerId }
    String getRefundNo() { refundNo }
    long getAmountCents() { amountCents }
    String getCurrency() { currency }
}
