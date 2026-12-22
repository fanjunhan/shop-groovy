package com.acme.shop.payment.repo

import com.acme.shop.payment.Refund
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

/**
 * 退款单仓储。状态推进一律条件 UPDATE（from=PENDING），返回 1 才允许继续后续副作用，
 * 这与支付单/预留在并发模型上保持一致。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface RefundRepository extends CrudRepository<Refund, Long> {

    /** 回调用：渠道不带租户头，必须通过 refundNo 反查。 */
    Optional<Refund> findByRefundNo(String refundNo)

    Optional<Refund> findByTenantIdAndRefundNo(String tenantId, String refundNo)

    List<Refund> findByTenantIdAndOrderIdOrderByIdDesc(String tenantId, Long orderId)

    List<Refund> findByTenantIdAndOrderNoOrderByIdDesc(String tenantId, String orderNo)

    /** 补偿任务用：扫描创建时间早于 cutoff 的 PENDING 退款单。 */
    @Query('''SELECT * FROM shop_refund
              WHERE status = 'PENDING' AND created_at < :cutoff
              ORDER BY id
              LIMIT :limit''')
    List<Refund> findPendingCreatedBefore(Instant cutoff, int limit)

    /**
     * 退款单分页查询：customerId / status / 创建时间窗 [fromTime, toTime) /
     * orderNo、payNo 模糊搜索（pattern 已转义）均可为空表示不过滤。
     */
    @Query('''SELECT * FROM shop_refund
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND created_at >= :fromTime AND created_at < :toTime
                AND (:orderNoPattern IS NULL OR LOWER(order_no) LIKE :orderNoPattern ESCAPE '\\')
                AND (:payNoPattern IS NULL OR LOWER(pay_no) LIKE :payNoPattern ESCAPE '\\')
              ORDER BY id DESC
              LIMIT :limit OFFSET :offset''')
    List<Refund> searchPage(String tenantId, @Nullable String customerId, @Nullable String status,
                            Instant fromTime, Instant toTime,
                            @Nullable String orderNoPattern, @Nullable String payNoPattern,
                            int limit, int offset)

    @Query('''SELECT COUNT(*) FROM shop_refund
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND created_at >= :fromTime AND created_at < :toTime
                AND (:orderNoPattern IS NULL OR LOWER(order_no) LIKE :orderNoPattern ESCAPE '\\')
                AND (:payNoPattern IS NULL OR LOWER(pay_no) LIKE :payNoPattern ESCAPE '\\')''')
    long countSearch(String tenantId, @Nullable String customerId, @Nullable String status,
                     Instant fromTime, Instant toTime,
                     @Nullable String orderNoPattern, @Nullable String payNoPattern)

    /** PENDING → SUCCEEDED。 */
    @Query('''UPDATE shop_refund
              SET status = 'SUCCEEDED', channel_refund_no = :channelRefundNo, failure_message = NULL,
                  updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING' ''')
    int markSucceeded(String tenantId, Long id, @Nullable String channelRefundNo, Instant now)

    /** PENDING → FAILED。 */
    @Query('''UPDATE shop_refund
              SET status = 'FAILED', failure_message = :message,
                  updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING' ''')
    int markFailed(String tenantId, Long id, @Nullable String message, Instant now)
}
