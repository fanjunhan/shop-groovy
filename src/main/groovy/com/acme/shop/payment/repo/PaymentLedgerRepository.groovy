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

    /** 对账游标分页：按 id 升序取下一页，避免超 batchSize 时静默漏对账。 */
    @Query('''SELECT * FROM payment_ledger
              WHERE action IN ('PAID','REFUNDED') AND occurred_at >= :from AND occurred_at < :to
                AND id > :afterId
              ORDER BY id LIMIT :limit''')
    List<PaymentLedger> findMoneyMovementsAfter(Instant from, Instant to, long afterId, int limit)

    /** 对账差异防重：同一支付单在同一对账窗口内只留一条 RECONCILE_MISMATCH。 */
    @Query('''SELECT COUNT(*) FROM payment_ledger
              WHERE payment_id = :paymentId AND action = 'RECONCILE_MISMATCH'
                AND occurred_at >= :since''')
    long countReconcileMismatchSince(Long paymentId, Instant since)

    /** 防重：同一支付单同一动作是否已留痕（查单兜底路径用它避免重复入账）。 */
    @Query('''SELECT COUNT(*) FROM payment_ledger
              WHERE payment_id = :paymentId AND action = :action''')
    long countByPaymentIdAndAction(Long paymentId, PaymentLedger.Action action)
}
