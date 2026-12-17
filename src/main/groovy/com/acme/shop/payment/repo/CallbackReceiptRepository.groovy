package com.acme.shop.payment.repo

import com.acme.shop.payment.CallbackReceipt
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

/**
 * 回调收据仓储。插入靠唯一索引 uk_payment_channel_event 挡重放：
 * 冲突时底层抛 DuplicateKeyException，由 PaymentService 翻译成「重复通知」。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface CallbackReceiptRepository extends CrudRepository<CallbackReceipt, Long> {

    Optional<CallbackReceipt> findByTenantIdAndChannelAndEventId(String tenantId, String channel, String eventId)

    boolean existsByTenantIdAndChannelAndEventId(String tenantId, String channel, String eventId)

    /** 审计：同一 payment 收到的所有通知（含重放），排查渠道重复投递用。 */
    List<CallbackReceipt> findByPaymentIdOrderById(Long paymentId)

    @Query('DELETE FROM payment_callback_receipt WHERE created_at < :before')
    int deleteOlderThan(java.time.Instant before)
}
