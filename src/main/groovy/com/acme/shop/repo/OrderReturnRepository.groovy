package com.acme.shop.repo

import com.acme.shop.domain.OrderReturn
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

/**
 * 售后退货单仓储。状态推进一律带 from 状态条件 UPDATE，返回 1 才允许继续副作用。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface OrderReturnRepository extends CrudRepository<OrderReturn, Long> {

    Optional<OrderReturn> findByTenantIdAndReturnNo(String tenantId, String returnNo)

    List<OrderReturn> findByTenantIdAndOrderNoOrderByIdDesc(String tenantId, String orderNo)

    @Query('''SELECT * FROM order_return
              WHERE tenant_id = :tenantId AND order_id = :orderId
              ORDER BY id DESC
              LIMIT 1''')
    Optional<OrderReturn> findLatestByTenantIdAndOrderId(String tenantId, Long orderId)

    /** 退货单分页查询：customerId / status / orderNo 模糊搜索均可为空表示不过滤。 */
    @Query('''SELECT * FROM order_return
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND (:orderNoPattern IS NULL OR LOWER(order_no) LIKE :orderNoPattern ESCAPE '\\')
              ORDER BY id DESC
              LIMIT :limit OFFSET :offset''')
    List<OrderReturn> searchPage(String tenantId, @Nullable String customerId, @Nullable String status,
                                 @Nullable String orderNoPattern, int limit, int offset)

    @Query('''SELECT COUNT(*) FROM order_return
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND (:orderNoPattern IS NULL OR LOWER(order_no) LIKE :orderNoPattern ESCAPE '\\')''')
    long countSearch(String tenantId, @Nullable String customerId, @Nullable String status,
                     @Nullable String orderNoPattern)

    @Query('''UPDATE order_return
              SET status = 'APPROVED', approved_at = :now, updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = 'REQUESTED' ''')
    int markApproved(String tenantId, Long id, Instant now)

    @Query('''UPDATE order_return
              SET status = 'REJECTED', reject_reason = :reason, rejected_at = :now, updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = 'REQUESTED' ''')
    int markRejected(String tenantId, Long id, @Nullable String reason, Instant now)

    /** APPROVED/RECEIVED → REFUNDING：记录最新退款单号、可选寄回物流单号与收货时间。 */
    @Query('''UPDATE order_return
              SET status = 'REFUNDING', refund_no = :refundNo,
                  return_tracking_no = COALESCE(:returnTrackingNo, return_tracking_no),
                  received_at = COALESCE(received_at, :now), failure_message = NULL,
                  updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = :fromStatus''')
    int markRefunding(String tenantId, Long id, OrderReturn.Status fromStatus, String refundNo,
                      @Nullable String returnTrackingNo, Instant now)

    @Query('''UPDATE order_return
              SET status = 'REFUNDED', refund_no = :refundNo, failure_message = NULL,
                  refunded_at = :now, updated_at = :now, version = version + 1
              WHERE tenant_id = :tenantId AND return_no = :returnNo AND status = 'REFUNDING' ''')
    int markRefunded(String tenantId, String returnNo, String refundNo, Instant now)

    /** REFUNDING → RECEIVED：渠道退款失败，商品已收货但退款未成功，可重试退款。 */
    @Query('''UPDATE order_return
              SET status = 'RECEIVED', refund_no = :refundNo, failure_message = :failure,
                  updated_at = :now, version = version + 1
              WHERE tenant_id = :tenantId AND return_no = :returnNo AND status = 'REFUNDING' ''')
    int markRefundFailed(String tenantId, String returnNo, String refundNo, @Nullable String failure, Instant now)
}
