package com.acme.shop.repo

import com.acme.shop.domain.Order
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

/**
 * 订单仓储。
 *
 * <p><b>状态迁移一律走 {@link #transition}</b>：带 from 状态的条件 UPDATE，
 * 受影响行数 1 = 本次调用方赢得竞争，0 = 已被别的流程（正常完成或对账）处理过。
 * 这是无锁幂等的关键 —— 多实例、定时任务与请求线程并发时不需要任何分布式锁。
 *
 * <p>方言：工程默认 H2（PostgreSQL 模式）。H2 中不识别 BOOLEAN 文本列，
 * 因此状态列以 VARCHAR 存储，枚举在 Java 侧转换，双库行为一致。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface OrderRepository extends CrudRepository<Order, Long> {

    Optional<Order> findByTenantIdAndOrderNo(String tenantId, String orderNo)

    /** 开票等串行化场景：对订单行加排他行锁（须在 @Transactional 内调用）。 */
    @Query('SELECT * FROM shop_order WHERE tenant_id = :tenantId AND order_no = :orderNo FOR UPDATE')
    Optional<Order> findForUpdateByOrderNo(String tenantId, String orderNo)

    /** 支付成功迁移：同事务写入支付时间 paid_at，供发货超时按支付后起算窗口。 */
    @Query('''UPDATE shop_order
              SET status = :to, version = version + 1, paid_at = :paidAt
              WHERE id = :id AND tenant_id = :tenantId AND status = :from''')
    int transitionPaid(String tenantId, Long id, Order.Status from, Order.Status to, Instant paidAt)

    Optional<Order> findByTenantIdAndId(String tenantId, Long id)

    /** 测试辅助：把订单创建时间推到指定时刻（对账宽限期用） */
    @Query('UPDATE shop_order SET created_at = :when WHERE id = :id')
    int backdate(Long id, Instant when)

    /** 测试辅助：把订单发货时间推到指定时刻（自动确认收货超时判定用） */
    @Query('UPDATE shop_order SET fulfilled_at = :when WHERE id = :id')
    int backdateFulfilled(Long id, Instant when)

    Optional<Order> findByTenantIdAndIdempotencyKey(String tenantId, String idempotencyKey)

    List<Order> findByTenantIdAndCustomerIdOrderByCreatedAtDesc(String tenantId, String customerId)

    /**
     * 订单分页查询（按创建时间、主键倒序，保证分页稳定）。
     *
     * <p>可选过滤：customerId（归属）、status（状态名）、[fromTime, toTime) 创建时间窗、
     * orderNoPattern（已转大写并转义 LIKE 通配符的模糊匹配串，与全大写单号直接 LIKE 匹配）。
     * 默认值由 Service 填充（EPOCH / 9999 年），避免数据库对 NULL 时间参数的类型推断差异。
     */
    @Query('''SELECT * FROM shop_order
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND created_at >= :fromTime
                AND created_at < :toTime
                AND (:orderNoPattern IS NULL OR order_no LIKE :orderNoPattern ESCAPE '\\')
              ORDER BY created_at DESC, id DESC
              LIMIT :limit OFFSET :offset''')
    List<Order> searchPage(String tenantId, @Nullable String customerId, @Nullable String status,
                           Instant fromTime, Instant toTime, @Nullable String orderNoPattern,
                           int limit, int offset)

    /** 与 {@link #searchPage} 相同过滤条件的总数统计。 */
    @Query('''SELECT COUNT(*) FROM shop_order
              WHERE tenant_id = :tenantId
                AND (:customerId IS NULL OR customer_id = :customerId)
                AND (:status IS NULL OR status = :status)
                AND created_at >= :fromTime
                AND created_at < :toTime
                AND (:orderNoPattern IS NULL OR order_no LIKE :orderNoPattern ESCAPE '\\')''')
    long countSearch(String tenantId, @Nullable String customerId, @Nullable String status,
                     Instant fromTime, Instant toTime, @Nullable String orderNoPattern)

    /** 幂等兜底：同 tenant + 同 key 只插一次，靠唯一索引 uk_order_tenant_idem 挡住。 */
    boolean existsByTenantIdAndIdempotencyKey(String tenantId, String idempotencyKey)

    /**
     * 条件状态迁移。{@code from} 为 null 表示不校验原状态（仅限内部修复工具使用）。
     * @return 受影响行数
     */
    @Query('''UPDATE shop_order
              SET status = :to, version = version + 1, cancel_reason = :cancelReason
              WHERE id = :id AND tenant_id = :tenantId AND status = :from''')
    int transition(String tenantId, Long id, Order.Status from, Order.Status to, @Nullable String cancelReason)

    /**
     * 发货迁移（v4.3）：仅当当前状态等于 from 时更新为 to，并写入物流单号与发货时间。
     * 并发重复发货只有一个能成功（返回 1），其余返回 0。
     */
    @Query('''UPDATE shop_order
              SET status = :to, version = version + 1, tracking_no = :trackingNo, fulfilled_at = :fulfilledAt
              WHERE id = :id AND tenant_id = :tenantId AND status = :from''')
    int transitionFulfilled(String tenantId, Long id, Order.Status from, Order.Status to,
                            @Nullable String trackingNo, Instant fulfilledAt)

    /**
     * 确认收货迁移（v4.4）：仅当当前状态等于 from 时更新为 to，并写入收货时间。
     * 并发重复确认只有一个能成功（返回 1），其余返回 0。
     */
    @Query('''UPDATE shop_order
              SET status = :to, version = version + 1, received_at = :receivedAt
              WHERE id = :id AND tenant_id = :tenantId AND status = :from''')
    int transitionCompleted(String tenantId, Long id, Order.Status from, Order.Status to, Instant receivedAt)

    /**
     * 多源状态迁移：仅当当前状态在 froms 中才迁移（一次 SQL、原子判断）。
     * 用 IN 而不是两条独立 UPDATE，避免第一个 UPDATE 成功第二个失败时状态不确定。
     */
    @Query('''UPDATE shop_order SET status = :to, version = version + 1, cancel_reason = :cancelReason
              WHERE id = :id AND tenant_id = :tenantId AND status IN (:froms)''')
    int transitionAny(String tenantId, Long id, Collection<Order.Status> froms, Order.Status to, String cancelReason)

    /** 无 tenant 上下文的系统级迁移（对账任务已在订单自己的租户上下文内运行时也可用带 tenant 版本）。 */
    @Query('''UPDATE shop_order SET status = :to, version = version + 1
              WHERE id = :id AND status = :from''')
    int transitionSystem(Long id, Order.Status from, Order.Status to)

    /** 乐观锁版本迁移，供领域对象自身校验路径使用。 */
    @Query('''UPDATE shop_order SET status = :status, version = version + 1
              WHERE tenant_id = :tenantId AND id = :id AND version = :expectedVersion''')
    int updateStatusIfVersionMatches(String tenantId, Long id, Order.Status status, long expectedVersion)

    /** 对账扫描：取超过宽限期仍未确认的订单。status 用文本比较，H2/PG 均可。 */
    @Query('''SELECT * FROM shop_order
              WHERE status = 'PENDING_STOCK' AND created_at < :deadline
              ORDER BY created_at
              LIMIT :limit''')
    List<Order> findStalePendingOrders(Instant deadline, int limit)

    /**
     * 支付超时扫描（v4.11）：PENDING_STOCK 且 expires_at 已过。
     * 用户下单后超过支付窗口（通常 30 分钟）未完成支付，预留库存应自动释放。
     */
    @Query('''SELECT * FROM shop_order
              WHERE status = 'PENDING_STOCK' AND expires_at IS NOT NULL AND expires_at < :now
              ORDER BY expires_at, id
              LIMIT :limit''')
    List<Order> findExpiredPendingOrders(Instant now, int limit)

    /**
     * 发货超时扫描（v4.11）：PAID 超过发货窗口未发货。
     * 以支付时间 paid_at 起算，避免「下单后很晚才支付」被提前判超时；
     * V15 迁移已回填存量 PAID 行的 paid_at，故可直接走 (status, paid_at, id) 索引，无需 COALESCE。
     */
    @Query('''SELECT * FROM shop_order
              WHERE status = 'PAID' AND paid_at < :deadline
              ORDER BY paid_at, id
              LIMIT :limit''')
    List<Order> findStalePaidOrders(Instant deadline, int limit)

    /** 自动确认收货扫描：取发货时间超过截止时刻的 FULFILLED 订单（全租户）。 */
    @Query('''SELECT * FROM shop_order
              WHERE status = 'FULFILLED' AND fulfilled_at IS NOT NULL AND fulfilled_at < :cutoff
              ORDER BY fulfilled_at, id
              LIMIT :limit''')
    List<Order> findFulfilledBefore(Instant cutoff, int limit)

    /** 自动确认收货扫描：指定租户的 FULFILLED 订单（v4.8 租户级配置用）。 */
    @Query('''SELECT * FROM shop_order
              WHERE tenant_id = :tenantId
                AND status = 'FULFILLED' AND fulfilled_at IS NOT NULL AND fulfilled_at < :cutoff
              ORDER BY fulfilled_at, id
              LIMIT :limit''')
    List<Order> findFulfilledByTenantBefore(String tenantId, Instant cutoff, int limit)

    /** 自动确认收货：取有 FULFILLED 订单的租户列表（按租户级配置扫描用）。 */
    @Query('''SELECT DISTINCT tenant_id FROM shop_order
              WHERE status = 'FULFILLED' AND fulfilled_at IS NOT NULL
              LIMIT :limit''')
    List<String> findTenantsWithFulfilledOrders(int limit)

    /** 兼容 v3 的旧扫描：CREATED 超时订单（v3.1 起新单不再停留于 CREATED，保留给存量数据收敛）。 */
    @Query('''SELECT * FROM shop_order
              WHERE status = 'CREATED' AND expires_at < :now
              ORDER BY created_at
              LIMIT :limit''')
    List<Order> findExpiredCreatedOrders(Instant now, int limit)

    /** 运维：统计各状态数量（低基数，可进指标）。 */
    @Query('SELECT status, COUNT(*) FROM shop_order WHERE tenant_id = :tenantId GROUP BY status')
    List<Object[]> countByStatusForTenant(String tenantId)

    /** 承运商物流自动同步：取 FULFILLED/COMPLETED 状态、有承运商和物流单号的订单。 */
    @Query('''SELECT * FROM shop_order
              WHERE tenant_id = :tenantId
                AND status IN ('FULFILLED', 'COMPLETED')
                AND carrier IS NOT NULL AND carrier != ''
                AND tracking_no IS NOT NULL AND tracking_no != ''
              ORDER BY fulfilled_at, id
              LIMIT :limit''')
    List<Order> findActiveForCarrierSync(String tenantId, int limit)

    /** 承运商物流自动同步的游标分页：按 id 递增，避免固定取前 N 条导致后续订单饥饿。 */
    @Query('''SELECT * FROM shop_order
              WHERE tenant_id = :tenantId
                AND status IN ('FULFILLED', 'COMPLETED')
                AND carrier IS NOT NULL AND carrier != ''
                AND tracking_no IS NOT NULL AND tracking_no != ''
                AND id > :afterId
              ORDER BY id
              LIMIT :limit''')
    List<Order> findActiveForCarrierSyncAfter(String tenantId, long afterId, int limit)

    /** 承运商同步：取有活跃物流订单的租户列表。 */
    @Query('''SELECT DISTINCT tenant_id FROM shop_order
              WHERE status IN ('FULFILLED', 'COMPLETED')
                AND carrier IS NOT NULL AND carrier != ''
                AND tracking_no IS NOT NULL AND tracking_no != ''
              LIMIT :limit''')
    List<String> findTenantsWithActiveTracking(int limit)
}
