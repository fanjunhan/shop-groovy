package com.acme.shop.payment.repo

import com.acme.shop.payment.Payment
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

/**
 * 支付单仓储。所有状态推进走条件 UPDATE：受影响行数 1 = 本次赢得竞争，0 = 已被别人处理。
 * 这是无锁幂等的关键 —— 回调线程、查单任务、关单任务并发时无需任何分布式锁。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface PaymentRepository extends CrudRepository<Payment, Long> {

    Optional<Payment> findByTenantIdAndPayNo(String tenantId, String payNo)

    Optional<Payment> findByTenantIdAndId(String tenantId, Long id)

    /** 回调租户反查：渠道通知不带租户头，按 payNo 查所有可能租户，调用方需校验唯一性。 */
    @Query('SELECT DISTINCT tenant_id FROM shop_payment WHERE pay_no = :payNo')
    List<String> findTenantIdsByPayNo(String payNo)

    Optional<Payment> findByTenantIdAndIdempotencyKey(String tenantId, String idempotencyKey)

    Optional<Payment> findByChannelTradeNo(String channelTradeNo)

    List<Payment> findByTenantIdAndOrderIdOrderByIdDesc(String tenantId, Long orderId)

    /**
     * 支付单分页查询：customerId / status / channel / 创建时间窗 [fromTime, toTime) /
     * payNo、orderNo 模糊搜索（pattern 已转义）均可为空表示不过滤。
     */
    @Query('''SELECT * FROM shop_payment
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND (:channel IS NULL OR channel = :channel)
                AND created_at >= :fromTime AND created_at < :toTime
                AND (:payNoPattern IS NULL OR pay_no LIKE :payNoPattern ESCAPE '\\')
                AND (:orderNoPattern IS NULL OR order_no LIKE :orderNoPattern ESCAPE '\\')
              ORDER BY id DESC
              LIMIT :limit OFFSET :offset''')
    List<Payment> searchPage(String tenantId, @Nullable String customerId, @Nullable String status,
                             @Nullable String channel, Instant fromTime, Instant toTime,
                             @Nullable String payNoPattern, @Nullable String orderNoPattern,
                             int limit, int offset)

    @Query('''SELECT COUNT(*) FROM shop_payment
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND (:channel IS NULL OR channel = :channel)
                AND created_at >= :fromTime AND created_at < :toTime
                AND (:payNoPattern IS NULL OR pay_no LIKE :payNoPattern ESCAPE '\\')
                AND (:orderNoPattern IS NULL OR order_no LIKE :orderNoPattern ESCAPE '\\')''')
    long countSearch(String tenantId, @Nullable String customerId, @Nullable String status,
                     @Nullable String channel, Instant fromTime, Instant toTime,
                     @Nullable String payNoPattern, @Nullable String orderNoPattern)

    /** 订单当前是否有可支付的单。业务规则：只允许一条 PENDING。 */
    @Query('''SELECT COUNT(*) FROM shop_payment
              WHERE tenant_id = :tenantId AND order_id = :orderId AND status = 'PENDING' ''')
    long countPendingByOrder(String tenantId, Long orderId)

    /**
     * 回填渠道交易号。带 status='PENDING' 条件：若回调已抢先推进到 PAID，
     * 本更新不生效，避免用后到的预下单结果覆盖已入账的渠道交易号。
     */
    @Query('UPDATE shop_payment SET channel_trade_no = :channelTradeNo, updated_at = :now WHERE id = :id AND tenant_id = :tenantId AND status = \'PENDING\' AND (channel_trade_no IS NULL OR channel_trade_no = \'\')')
    int bindChannelTradeNo(String tenantId, Long id, @Nullable String channelTradeNo, Instant now)

    /** 预下单原子占位：PENDING 且无渠道交易号时写入唯一占位串，只有一个并发请求能拿到 1。 */
    @Query('''UPDATE shop_payment SET channel_trade_no = :placeholder, updated_at = :now
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING'
                AND (channel_trade_no IS NULL OR channel_trade_no = '')''')
    int claimCharge(String tenantId, Long id, String placeholder, Instant now)

    /** 占位替换为真实渠道交易号（null 表示渠道未分配交易号，同样释放占位）。 */
    @Query('''UPDATE shop_payment SET channel_trade_no = :channelTradeNo, updated_at = :now
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING'
                AND channel_trade_no = :placeholder''')
    int finalizeChannelTradeNo(String tenantId, Long id, String placeholder, @Nullable String channelTradeNo, Instant now)

    /** 渠道预下单失败时释放占位，允许后续重试。 */
    @Query('''UPDATE shop_payment SET channel_trade_no = NULL, updated_at = :now
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING'
                AND channel_trade_no = :placeholder''')
    int releaseChargeClaim(String tenantId, Long id, String placeholder, Instant now)

    /** PENDING → PAID。
    /**
     * 带 from 条件 + 回填渠道交易号与付款时间。
     * 并发回调只有一个能拿到 1，另一个走「重复回调」分支。
     */
    @Query('''UPDATE shop_payment
              SET status = 'PAID', channel_trade_no = :channelTradeNo, paid_at = :paidAt,
                  updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING' ''')
    int markPaid(String tenantId, Long id, @Nullable String channelTradeNo, @Nullable Instant paidAt, Instant now)

    /** PENDING → 终态（FAILED / CLOSED），一次 SQL 原子判断，供关单与失败回调共用。 */
    @Query('''UPDATE shop_payment
              SET status = :to, failure_code = :code, failure_message = :message,
                  updated_at = :now, version = version + 1
              WHERE id = :id AND tenant_id = :tenantId AND status = 'PENDING' ''')
    int markTerminal(String tenantId, Long id, Payment.Status to, @Nullable String code, @Nullable String message, Instant now)

    /** 关单任务扫描：过期的 PENDING 支付单。 */
    @Query('''SELECT * FROM shop_payment
              WHERE status = 'PENDING' AND expires_at < :now
              ORDER BY id LIMIT :limit''')
    List<Payment> findExpiredPending(Instant now, int limit)

    /** 查单兜底任务扫描：临近超时但仍未终态、且渠道侧结果未知的单。 */
    @Query('''SELECT * FROM shop_payment
              WHERE status = 'PENDING' AND updated_at < :staleBefore
              ORDER BY id LIMIT :limit''')
    List<Payment> findStalePending(Instant staleBefore, int limit)

    /** 运维：按状态统计（低基数，可进指标）。 */
    @Query('SELECT status, COUNT(*) FROM shop_payment WHERE tenant_id = :tenantId GROUP BY status')
    List<Object[]> countByStatusForTenant(String tenantId)
}
