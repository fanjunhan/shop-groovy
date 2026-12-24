package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 发票（v4.13 P1-6）。订单完成（COMPLETED）后可申请开票。
 */
@CompileStatic
@Serdeable
@MappedEntity('invoice')
class Invoice {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('order_no')
    String orderNo

    @MappedProperty('invoice_no')
    String invoiceNo

    @MappedProperty('title')
    String title

    @MappedProperty('tax_no')
    @Nullable
    String taxNo

    @MappedProperty('amount_cents')
    Long amountCents

    @MappedProperty('currency')
    String currency = 'CNY'

    /** ISSUED / VOID */
    @MappedProperty('status')
    String status = 'ISSUED'

    @MappedProperty('issued_at')
    Instant issuedAt = Instant.now()

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    Invoice() {}

    Invoice(String tenantId, String orderNo, String invoiceNo, String title, Long amountCents) {
        this.tenantId = tenantId
        this.orderNo = orderNo
        this.invoiceNo = invoiceNo
        this.title = title
        this.amountCents = amountCents
    }
}
