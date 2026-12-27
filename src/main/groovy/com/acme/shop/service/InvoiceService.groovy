package com.acme.shop.service

import com.acme.shop.domain.Invoice
import com.acme.shop.domain.Order
import com.acme.shop.error.ApiException
import com.acme.shop.repo.InvoiceRepository
import com.acme.shop.repo.OrderRepository
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.Locale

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
    @Transactional(rollbackOn = Throwable)
    Invoice issue(String tenantId, String orderNo, String title,
                   @Nullable String taxNo, @Nullable Long amountCents) {
        if (amountCents != null && amountCents <= 0L) {
            throw new ApiException.BadRequest('开票金额必须为正数', 'INVOICE_AMOUNT_INVALID')
        }
        // 对订单行加 FOR UPDATE 行锁：同一订单的并发开票在本事务提交前串行，杜绝累计超额
        Order order = orderRepo.findForUpdateByOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        if (order.status != Order.Status.COMPLETED) {
            throw new ApiException.Conflict("订单状态 ${order.status} 不可开票（需 COMPLETED）", 'ORDER_STATE_INVALID')
        }
        // 计算未开票余额（空列表 sum 返回 null，需显式回退 0L 再转 long）
        def sum = invoiceRepo.findIssuedByOrderNo(tenantId, orderNo).sum { it.amountCents }
        long totalIssued = (sum == null ? 0L : sum) as long
        long remaining = order.totalCents - totalIssued
        long amount = amountCents != null ? amountCents : remaining
        if (amount <= 0) {
            throw new ApiException.Conflict("订单 $orderNo 已全额开票", 'INVOICE_ALREADY_ISSUED')
        }
        if (amount > remaining) {
            throw new ApiException.Conflict("开票金额 $amount 超过未开票余额 $remaining", 'INVOICE_AMOUNT_EXCEEDED')
        }
        String invoiceNo = generateInvoiceNo()
        Invoice inv = new Invoice(tenantId, orderNo, invoiceNo, title, amount)
        inv.taxNo = taxNo
        inv = invoiceRepo.save(inv)
        log.info('invoice issued tenant={} orderNo={} invoiceNo={} amount={}', tenantId, orderNo, invoiceNo, amount)
        inv
    }

    /** 查询订单已开发票列表。 */
    List<Invoice> listByOrder(String tenantId, String orderNo) {
        invoiceRepo.findIssuedByOrderNo(tenantId, orderNo)
    }

    /** 随机票号：多实例/重启/同毫秒并发均不会撞 UNIQUE(tenant_id, invoice_no)；全大写 ASCII 与其他单号一致。 */
    private String generateInvoiceNo() {
        ('INV' + UUID.randomUUID().toString().replace('-', '').take(24)).toUpperCase(Locale.ROOT)
    }
}
