package com.acme.shop.service

import com.acme.shop.domain.Invoice
import com.acme.shop.domain.Order
import com.acme.shop.error.ApiException
import com.acme.shop.repo.InvoiceRepository
import com.acme.shop.repo.OrderRepository
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * 发票服务（v4.13 P1-6）。
 *
 * <p>订单 COMPLETED 后可申请开票，同一订单可开多张（分次开票），
 * 但累计金额不能超过订单总额。
 */
@CompileStatic
@Singleton
class InvoiceService {

    private static final log = LoggerFactory.getLogger(InvoiceService)
    private static final AtomicLong SEQ = new AtomicLong(0)

    private final InvoiceRepository invoiceRepo
    private final OrderRepository orderRepo

    InvoiceService(InvoiceRepository invoiceRepo, OrderRepository orderRepo) {
        this.invoiceRepo = invoiceRepo
        this.orderRepo = orderRepo
    }

    /**
     * 申请开票。orderNo 必须存在且状态为 COMPLETED。
     * amountCents 不能超过订单未开票余额。
     */
    Invoice issue(String tenantId, String orderNo, String title,
                   @Nullable String taxNo, @Nullable Long amountCents) {
        Order order = orderRepo.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        if (order.status != Order.Status.COMPLETED) {
            throw new ApiException.Conflict("订单状态 ${order.status} 不可开票（需 COMPLETED）", 'ORDER_STATE_INVALID')
        }
        // 计算未开票余额
        long issued = invoiceRepo.countIssuedByOrderNo(tenantId, orderNo)
        long totalIssued = invoiceRepo.findIssuedByOrderNo(tenantId, orderNo)
                .sum { it.amountCents } as long
        long remaining = order.totalCents - totalIssued
        long amount = amountCents != null ? amountCents : remaining
        if (amount <= 0) {
            throw new ApiException.Conflict("订单 $orderNo 已全额开票", 'INVOICE_ALREADY_ISSUED')
        }
        if (amount > remaining) {
            throw new ApiException.Conflict("开票金额 $amount 超过未开票余额 $remaining", 'INVOICE_AMOUNT_EXCEEDED')
        }
        String invoiceNo = generateInvoiceNo(tenantId)
        Invoice inv = invoiceRepo.save(new Invoice(tenantId, orderNo, invoiceNo, title, amount))
        inv.taxNo = taxNo
        invoiceRepo.update(inv)
        log.info('invoice issued tenant={} orderNo={} invoiceNo={} amount={}', tenantId, orderNo, invoiceNo, amount)
        inv
    }

    /** 查询订单已开发票列表。 */
    List<Invoice> listByOrder(String tenantId, String orderNo) {
        invoiceRepo.findIssuedByOrderNo(tenantId, orderNo)
    }

    private String generateInvoiceNo(String tenantId) {
        long seq = SEQ.incrementAndGet()
        "INV${Instant.now().toEpochMilli()}${String.format('%06d', seq % 1000000)}"
    }
}
