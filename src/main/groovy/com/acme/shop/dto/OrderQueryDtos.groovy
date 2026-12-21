package com.acme.shop.dto

import com.acme.shop.domain.Order
import com.acme.shop.domain.OrderItem
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/** 订单列表摘要，不包含明细行。 */
@CompileStatic
@Serdeable
class OrderSummary {
    String orderNo
    String customerId
    String status
    long totalCents
    String currency
    @Nullable String cancelReason
    @Nullable String trackingNo
    @Nullable Long fulfilledAtEpochMilli
    @Nullable Long receivedAtEpochMilli
    Long createdAtEpochMilli
    @Nullable Long expiresAtEpochMilli

    static OrderSummary of(Order o) {
        new OrderSummary(
                orderNo: o.orderNo,
                customerId: o.customerId,
                status: o.status?.name(),
                totalCents: o.totalCents,
                currency: o.currency,
                cancelReason: o.cancelReason,
                trackingNo: o.trackingNo,
                fulfilledAtEpochMilli: o.fulfilledAt?.toEpochMilli(),
                receivedAtEpochMilli: o.receivedAt?.toEpochMilli(),
                createdAtEpochMilli: o.createdAt?.toEpochMilli(),
                expiresAtEpochMilli: o.expiresAt?.toEpochMilli())
    }
}

@CompileStatic
@Serdeable
class OrderItemView {
    Long productId
    @Nullable String sku
    @Nullable String name
    int qty
    long unitPriceCents
    long lineTotalCents

    static OrderItemView of(OrderItem i) {
        new OrderItemView(
                productId: i.productId,
                sku: i.sku,
                name: i.name,
                qty: i.qty,
                unitPriceCents: i.unitPriceCents,
                lineTotalCents: i.unitPriceCents * i.qty)
    }
}

/** 订单详情：摘要字段 + 订单项明细。 */
@CompileStatic
@Serdeable
class OrderDetail {
    String orderNo
    String customerId
    String status
    long totalCents
    String currency
    @Nullable String cancelReason
    @Nullable String trackingNo
    @Nullable Long fulfilledAtEpochMilli
    @Nullable Long receivedAtEpochMilli
    Long createdAtEpochMilli
    @Nullable Long expiresAtEpochMilli
    List<OrderItemView> items = []

    static OrderDetail of(Order o, List<OrderItem> rows) {
        new OrderDetail(
                orderNo: o.orderNo,
                customerId: o.customerId,
                status: o.status?.name(),
                totalCents: o.totalCents,
                currency: o.currency,
                cancelReason: o.cancelReason,
                trackingNo: o.trackingNo,
                fulfilledAtEpochMilli: o.fulfilledAt?.toEpochMilli(),
                receivedAtEpochMilli: o.receivedAt?.toEpochMilli(),
                createdAtEpochMilli: o.createdAt?.toEpochMilli(),
                expiresAtEpochMilli: o.expiresAt?.toEpochMilli(),
                items: rows.collect { OrderItemView.of(it) })
    }
}
