package com.acme.shop.repo

import com.acme.shop.domain.Invoice
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface InvoiceRepository extends CrudRepository<Invoice, Long> {

    @Query('SELECT * FROM invoice WHERE tenant_id = :tenantId AND order_no = :orderNo AND status = \'ISSUED\' ORDER BY issued_at DESC')
    List<Invoice> findIssuedByOrderNo(String tenantId, String orderNo)

    @Query('SELECT * FROM invoice WHERE tenant_id = :tenantId AND invoice_no = :invoiceNo')
    Optional<Invoice> findByInvoiceNo(String tenantId, String invoiceNo)

    @Query('SELECT COUNT(*) FROM invoice WHERE tenant_id = :tenantId AND order_no = :orderNo AND status = \'ISSUED\'')
    long countIssuedByOrderNo(String tenantId, String orderNo)
}
