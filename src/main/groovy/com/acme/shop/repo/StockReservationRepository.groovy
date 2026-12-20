package com.acme.shop.repo

import com.acme.shop.domain.StockReservation
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

/**
 * 预留租约仓储。所有状态变更都走<b>条件更新</b>（带 from 状态），
 * 返回受影响行数：1 = 本次调用方赢得竞争，0 = 已被别人处理 —— 调用方据此决定是否释放库存，
 * 从而保证同一条预留只会被回补一次，无需分布式锁。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface StockReservationRepository extends CrudRepository<StockReservation, Long> {

    List<StockReservation> findByTenantIdAndOrderId(String tenantId, Long orderId)

    List<StockReservation> findByOrderId(Long orderId)

    /** 对账扫描：取过期的、仍未被确认的预留。 */
    @Query('''SELECT * FROM stock_reservation
              WHERE status = 'RESERVED' AND expires_at < :now
              ORDER BY id
              LIMIT :limit''')
    List<StockReservation> findExpiredReservations(Instant now, int limit)

    /** 扣减成功后回填桶号（此时才真正占用了库存行）。 */
    @Query('''UPDATE stock_reservation SET bucket_index = :bucketIndex
              WHERE id = :id AND status = 'RESERVED' ''')
    int updateBucket(Long id, int bucketIndex)

    /** RESERVED → COMMITTED，仅对账/确认路径调用。 */
    @Query('''UPDATE stock_reservation SET status = 'COMMITTED'
              WHERE id = :id AND status = 'RESERVED' ''')
    int markCommitted(Long id)

    /** RESERVED → RELEASED。返回 1 才允许调用 inventory.release。 */
    @Query('''UPDATE stock_reservation SET status = 'RELEASED'
              WHERE id = :id AND status = 'RESERVED' ''')
    int markReleased(Long id)

    /** 订单级批量释放（订单取消时）。 */
    @Query('''UPDATE stock_reservation SET status = 'RELEASED'
              WHERE order_id = :orderId AND status = 'RESERVED' ''')
    int releaseByOrder(Long orderId)

    /** 退款回补用：取该订单已确认（COMMITTED）且带桶号的预留。 */
    @Query('''SELECT * FROM stock_reservation
              WHERE tenant_id = :tenantId AND order_id = :orderId
                AND status = 'COMMITTED' AND bucket_index >= 0''')
    List<StockReservation> findCommittedByOrder(String tenantId, Long orderId)

    /** COMMITTED → RELEASED（退款成功回补库存）。返回 1 才允许调用 inventory.release。 */
    @Query('''UPDATE stock_reservation SET status = 'RELEASED'
              WHERE id = :id AND status = 'COMMITTED' ''')
    int markCommittedReleased(Long id)

    /** 对账用：按订单取出仍可释放的预留（含桶号）。 */
    @Query('''SELECT * FROM stock_reservation
              WHERE order_id = :orderId AND status = 'RESERVED' AND bucket_index >= 0''')
    List<StockReservation> findReleasableByOrder(Long orderId)
}
