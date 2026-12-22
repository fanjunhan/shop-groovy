package com.acme.shop.dto

import com.acme.shop.payment.Refund
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/** 退款单视图。不返回渠道原始报文。 */
@CompileStatic
@Serdeable
class RefundView {
    String refundNo
    String orderNo
    String payNo
    String customerId
    String status
    String channel
    long amountCents
    String currency
    @Nullable String reason
    @Nullable String returnNo
    @Nullable String channelRefundNo
    @Nullable String failureMessage
    Long createdAtEpochMilli
    @Nullable Long updatedAtEpochMilli

    static RefundView of(Refund r) {
        new RefundView(
                refundNo: r.refundNo,
                orderNo: r.orderNo,
                payNo: r.payNo,
                customerId: r.customerId,
                status: r.status?.name(),
                channel: r.channel,
                amountCents: r.amountCents,
                currency: r.currency,
                reason: r.reason,
                returnNo: r.returnNo,
                channelRefundNo: r.channelRefundNo,
                failureMessage: r.failureMessage,
                createdAtEpochMilli: r.createdAt?.toEpochMilli(),
                updatedAtEpochMilli: r.updatedAt?.toEpochMilli())
    }
}
