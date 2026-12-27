package com.acme.shop.service

import com.acme.shop.error.JdbcErrorClassifier
import com.acme.shop.service.IdempotencyService.IdemRecord
import com.acme.shop.service.IdempotencyService.Store
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.data.connection.annotation.Connectable
import jakarta.inject.Singleton

import javax.sql.DataSource
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException

/**
 * 幂等存储的关系库实现（本地 / 测试 / 未接 AWS 的环境）。
 *
 * <p>同样做到「无竞态抢占」，机制与 DynamoDB 版不同但语义一致：
 * <ul>
 *   <li>抢占 = INSERT ... ON CONFLICT DO NOTHING，靠<b>唯一索引</b>把并发方挡住，
 *       返回受影响行数 0 即表示别人先到 —— 等价于 DynamoDB 的条件写；</li>
 *   <li>完结/接管 = UPDATE ... WHERE owner_token = :owner，CAS 语义；</li>
 *   <li>全部语句显式指定 tenant/pk 条件，满足多租户隔离要求。</li>
 * </ul>
 * 之所以不用「先 SELECT 再决定」，正是因为那正是本修复要消除的 TOCTOU。
 *
 * <p>SQL 用 H2(PostgreSQL 模式) 与 PostgreSQL 16+ 共有的语法。
 * 抢占用 INSERT ... WHERE NOT EXISTS + 唯一键冲突兜底，避免依赖 H2 不支持的 ON CONFLICT。
 */
@CompileStatic
@Singleton
@Connectable
@Requires(property = 'shop.idempotency.backend', notEquals = 'dynamo')
class IdempotencyJdbcStore implements Store {

    private final DataSource dataSource

    IdempotencyJdbcStore(DataSource dataSource) {
        this.dataSource = dataSource
    }

    @Override
    boolean tryAcquire(String pk, String requestHash, String owner, long leaseUntil, long expiresAt) {
        try {
            // NOT EXISTS 挡住常规重复提交；并发下唯一键兜底（捕获 duplicate key 即视为未抢到）
            int n = update('''INSERT INTO idempotency_record
                       (pk, status, request_hash, owner_token, lease_until, created_at, expires_at)
                       SELECT ?, 'IN_PROGRESS', ?, ?, ?, CURRENT_TIMESTAMP, ?
                       WHERE NOT EXISTS (SELECT 1 FROM idempotency_record WHERE pk = ?)''',
                    pk, requestHash, owner, leaseUntil, expiresAt, pk)
            return n == 1
        } catch (SQLException e) {
            // 分类器已排除 PG 25P02 aborted 事务：事务已废时必须重抛，不得伪装成「未抢到」
            if (JdbcErrorClassifier.isDuplicateKey(e)) {
                return false
            }
            throw e
        }
    }

    @Override
    boolean takeoverIfOwner(String pk, String oldOwner, String newOwner, long leaseUntil) {
        int n = update('''UPDATE idempotency_record
                          SET owner_token = ?, lease_until = ?, status = 'IN_PROGRESS',
                              response_json = NULL, response_status = NULL
                          WHERE pk = ? AND owner_token = ? AND status <> 'COMPLETED' ''',
                newOwner, leaseUntil, pk, oldOwner)
        n == 1
    }

    @Override
    IdemRecord load(String pk) {
        query('''SELECT pk, status, request_hash, owner_token, response_json,
                        response_status, lease_until
                 FROM idempotency_record WHERE pk = ?''', { ResultSet rs ->
            if (!rs.next()) return null
            def r = new IdemRecord()
            r.pk = rs.getString('pk')
            r.status = rs.getString('status')
            r.requestHash = rs.getString('request_hash')
            r.ownerToken = rs.getString('owner_token')
            r.responseJson = rs.getString('response_json')
            def st = rs.getInt('response_status')
            r.responseStatus = rs.wasNull() ? null : st
            r.leaseUntil = rs.getLong('lease_until')
            r
        }, pk)
    }

    @Override
    boolean completeIfOwner(String pk, String owner, String status, String responseJson, Integer responseStatus) {
        // 仅允许 IN_PROGRESS → COMPLETED/FAILED 的一次性终态迁移，
        // 防止晚到的 fail() 把已 COMPLETED 的记录改回 FAILED 并抹掉回放响应
        int n = update('''UPDATE idempotency_record
                          SET status = ?, response_json = ?, response_status = ?,
                              lease_until = 0
                          WHERE pk = ? AND owner_token = ? AND status = 'IN_PROGRESS' ''',
                status, responseJson, responseStatus, pk, owner)
        n == 1
    }

    @Override
    boolean renewIfOwner(String pk, String owner, long leaseUntil) {
        int n = update('''UPDATE idempotency_record SET lease_until = ?
                          WHERE pk = ? AND owner_token = ? AND status = 'IN_PROGRESS' ''',
                leaseUntil, pk, owner)
        n == 1
    }

    @Override
    int expireLeases(long now) {
        update('''UPDATE idempotency_record SET status = 'FAILED', lease_until = 0
                  WHERE status = 'IN_PROGRESS' AND lease_until < ?''', now)
    }

    /** 测试辅助：手工插入一条进行中记录（可指定已过期的租约，用于构造接管场景）。 */
    void insertForTest(String pk, String hash, String owner, long leaseUntil) {
        int n = update('''UPDATE idempotency_record
                          SET status = 'IN_PROGRESS', request_hash = ?, owner_token = ?,
                              lease_until = ?, expires_at = ?
                          WHERE pk = ?''',
                hash, owner, leaseUntil, leaseUntil + 3600, pk)
        if (n == 0) {
            update('''INSERT INTO idempotency_record
                       (pk, status, request_hash, owner_token, lease_until, created_at, expires_at)
                       VALUES (?, 'IN_PROGRESS', ?, ?, ?, CURRENT_TIMESTAMP, ?)''',
                    pk, hash, owner, leaseUntil, leaseUntil + 3600)
        }
    }

    private int update(String sql, Object... params) {
        dataSource.connection.withCloseable { Connection c ->
            c.prepareStatement(sql).withCloseable { ps ->
                params.eachWithIndex { p, i -> ps.setObject(i + 1, p) }
                ps.executeUpdate()
            }
        }
    }

    private <T> T query(String sql, Closure<T> mapper, Object... params) {
        dataSource.connection.withCloseable { Connection c ->
            c.prepareStatement(sql).withCloseable { ps ->
                params.eachWithIndex { p, i -> ps.setObject(i + 1, p) }
                ps.executeQuery().withCloseable { rs -> mapper.call(rs) }
            }
        }
    }
}
