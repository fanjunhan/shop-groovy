package com.acme.shop.payment.repo

import com.acme.shop.payment.PaymentLedger
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

@JdbcRepository(dialect = Dialect.ANSI)
interface PaymentLedgerRepository extends CrudRepository<PaymentLedger, Long> {

    List<PaymentLedger> findByTenantIdAndPaymentIdOrderById(String tenantId, Long paymentId)

    List<PaymentLedger> findByPayNoOrderById(String payNo)

    /** 对账：取时间窗内的资金动作流水，与渠道账单比对。 */
    @Query('''SELECT * FROM payment_ledger
              WHERE action IN ('PAID','REFUNDED') AND occurred_at >= :from AND occurred_at < :to
              ORDER BY id LIMIT :limit''')
    List<PaymentLedger> findMoneyMovements(Instant from, Instant to, int limit)

    /** 防重：同一支付单同一动作是否已留痕（查单兜底路径用它避免重复入账）。 */
    @Query('''SELECT COUNT(*) FROM payment_ledger
              WHERE payment_id = :paymentId AND action = :action''')
    long countByPaymentIdAndAction(Long paymentId, PaymentLedger.Action action)
}
