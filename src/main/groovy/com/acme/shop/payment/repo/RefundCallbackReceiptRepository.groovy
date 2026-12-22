package com.acme.shop.payment.repo

import com.acme.shop.payment.RefundCallbackReceipt
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

/**
 * 退款回调收据仓储。插入靠唯一索引 uk_refund_callback_event 挡重放：
 * 冲突时底层抛 DuplicateKeyException，由 RefundCallbackController 翻译成「重复通知」。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface RefundCallbackReceiptRepository extends CrudRepository<RefundCallbackReceipt, Long> {

    Optional<RefundCallbackReceipt> findByTenantIdAndChannelAndEventId(String tenantId, String channel, String eventId)

    boolean existsByTenantIdAndChannelAndEventId(String tenantId, String channel, String eventId)

    List<RefundCallbackReceipt> findByRefundNoOrderById(String refundNo)

    @Query('DELETE FROM refund_callback_receipt WHERE created_at < :before')
    int deleteOlderThan(java.time.Instant before)
}
