package com.acme.shop.dto

import com.acme.shop.domain.OrderReturn
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/** 售后退货单视图。 */
@CompileStatic
@Serdeable
class ReturnView {
    String returnNo
    String orderNo
    String customerId
    String status
    String previousOrderStatus
    @Nullable String reason
    @Nullable String rejectReason
    @Nullable String returnTrackingNo
    @Nullable String refundNo
    @Nullable String failureMessage
    Long createdAtEpochMilli
    Long updatedAtEpochMilli
    @Nullable Long approvedAtEpochMilli
    @Nullable Long rejectedAtEpochMilli
    @Nullable Long receivedAtEpochMilli
    @Nullable Long refundedAtEpochMilli

    static ReturnView of(OrderReturn r) {
        new ReturnView(
                returnNo: r.returnNo,
                orderNo: r.orderNo,
                customerId: r.customerId,
                status: r.status?.name(),
                previousOrderStatus: r.previousOrderStatus?.name(),
                reason: r.reason,
                rejectReason: r.rejectReason,
                returnTrackingNo: r.returnTrackingNo,
                refundNo: r.refundNo,
                failureMessage: r.failureMessage,
                createdAtEpochMilli: r.createdAt?.toEpochMilli(),
                updatedAtEpochMilli: r.updatedAt?.toEpochMilli(),
                approvedAtEpochMilli: r.approvedAt?.toEpochMilli(),
                rejectedAtEpochMilli: r.rejectedAt?.toEpochMilli(),
                receivedAtEpochMilli: r.receivedAt?.toEpochMilli(),
                refundedAtEpochMilli: r.refundedAt?.toEpochMilli())
    }
}
