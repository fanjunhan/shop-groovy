package com.acme.shop.repo

import com.acme.shop.domain.OutboxEvent
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

import java.time.Instant

/**
 * 发件箱仓储。
 *
 * <p>方言说明：工程默认方言为 H2（本地/测试），H2 在 PostgreSQL 兼容模式下<b>支持</b>
 * {@code FOR UPDATE SKIP LOCKED}，但不支持 {@code UPDATE ... RETURNING}。因此认领拆成
 * 两条语句（先 SELECT ... FOR UPDATE SKIP LOCKED 取主键，再按主键 UPDATE），
 * 两条都在同一个 {@link OutboxRepository#claimBatch} 事务里执行，语义等价且双库可跑。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface OutboxRepository extends CrudRepository<OutboxEvent, Long> {

    /** 取到期待投递事件的主键并加锁；SKIP LOCKED 让多实例并行认领互不阻塞。 */
    @Query('''SELECT id FROM outbox_event
              WHERE status = 'PENDING' AND next_attempt_at <= :now
              ORDER BY id
              LIMIT :limit
              FOR UPDATE SKIP LOCKED''')
    List<Long> lockDueIds(Instant now, int limit)

    /** 认领：仅当仍是 PENDING 才改为 CLAIMED，防止与僵尸回收竞态。 */
    @Query('''UPDATE outbox_event
              SET status = 'CLAIMED', claimed_by = :owner, claimed_at = :claimedAt,
                  attempts = attempts + 1
              WHERE id IN (:ids) AND status = 'PENDING' ''')
    int claim(List<Long> ids, String owner, Instant claimedAt)

    /** 投递成功。 */
    @Query('''UPDATE outbox_event SET status = 'SENT', claimed_by = NULL, claimed_at = NULL,
                                      last_error = NULL
              WHERE id = :id AND status = 'CLAIMED' ''')
    int markSent(Long id)

    /**
     * 投递失败：按退避时间重新排期，达到上限置 DEAD。
     * 仅当前认领者能回写，避免僵尸回收把它抢回 PENDING 后又被旧实例覆盖。
     */
    @Query('''UPDATE outbox_event
              SET status = :status, claimed_by = NULL, claimed_at = NULL,
                  next_attempt_at = :nextAttempt, last_error = :error
              WHERE id = :id AND claimed_by = :owner ''')
    int markFailed(Long id, String owner, String status, Instant nextAttempt, String error)

    /** 僵尸回收：认领超过超时时间仍未结束，视为实例崩溃，归还 PENDING。 */
    @Query('''UPDATE outbox_event SET status = 'PENDING', claimed_by = NULL, claimed_at = NULL
              WHERE status = 'CLAIMED' AND claimed_at < :deadline ''')
    int reclaimZombies(Instant deadline)

    /** 人工重放入口用：把 DEAD/SENT 事件重置为可投递。
     *  next_attempt_at 回拨 1 秒，避免数据库与应用时钟微差导致紧随其后的 drain 扑空。 */
    @Query('''UPDATE outbox_event SET status = 'PENDING', claimed_by = NULL, claimed_at = NULL,
                                      next_attempt_at = now() - INTERVAL '1' SECOND, last_error = NULL
              WHERE id = :id AND status IN ('DEAD', 'SENT') ''')
    int requeue(Long id)

    /** 批量重放：一条 UPDATE 重置多条 DEAD 事件，替代逐行 requeue 的 N 次写。 */
    @Query('''UPDATE outbox_event SET status = 'PENDING', claimed_by = NULL, claimed_at = NULL,
                                      next_attempt_at = now() - INTERVAL '1' SECOND, last_error = NULL
              WHERE tenant_id = :tenantId AND status = 'DEAD' AND id IN (:ids) ''')
    int requeueAll(String tenantId, List<Long> ids)

    /** 按租户隔离查询 DLQ。 */
    List<OutboxEvent> findByTenantIdAndStatusOrderByIdDesc(String tenantId, OutboxEvent.Status status, int limit)

    /** DLQ 分页查询：支持 offset 翻页，不再只取前 100 条。 */
    @Query('''SELECT * FROM outbox_event
              WHERE tenant_id = :tenantId AND status = :status
              ORDER BY id DESC LIMIT :limit OFFSET :offset''')
    List<OutboxEvent> findByTenantIdAndStatusPage(String tenantId, OutboxEvent.Status status, int limit, int offset)

    long countByTenantIdAndStatus(String tenantId, OutboxEvent.Status status)

    Optional<OutboxEvent> findByIdAndTenantId(Long id, String tenantId)

    /** 运维统计：本租户各状态计数（低基数，可直接进指标/看板）。 */
    @Query('SELECT status, COUNT(*) FROM outbox_event WHERE tenant_id = :tenantId GROUP BY status')
    List<Object[]> countByStatusForTenant(String tenantId)

    /** 按聚合根类型+ID 查事件（利用 idx_outbox_aggregate 索引，替代 listByAggregate 的全表 findAll）。
     *  tenantId 非空时附加租户隔离条件。 */
    @Query('''SELECT * FROM outbox_event
              WHERE aggregate_type = :aggregateType AND aggregate_id = :aggregateId
              AND (:tenantId IS NULL OR tenant_id = :tenantId)
              ORDER BY id ASC''')
    List<OutboxEvent> findByAggregateTypeAndAggregateIdOrderByIdAsc(String aggregateType, String aggregateId, @Nullable String tenantId)
}
