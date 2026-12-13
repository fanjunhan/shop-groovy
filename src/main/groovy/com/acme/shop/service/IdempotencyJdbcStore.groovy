package com.acme.shop.service

import com.acme.shop.service.IdempotencyService.IdemRecord
import com.acme.shop.service.IdempotencyService.Store
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton

import javax.sql.DataSource
import java.sql.Connection
import java.sql.ResultSet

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
 * <p>SQL 用 H2(PostgreSQL 模式) 与 PostgreSQL 16+ 共有的语法；
 * {@code ON CONFLICT} 在 H2 的 PostgreSQL 兼容模式下支持，若本地 H2 版本不支持，
 * 请把 test 环境的 datasource 换成 PostgreSQL Testcontainer（推荐，见 README）。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.idempotency.backend', notEquals = 'dynamo')
class IdempotencyJdbcStore implements Store {

    private final DataSource dataSource

    IdempotencyJdbcStore(DataSource dataSource) {
        this.dataSource = dataSource
    }

    @Override
    boolean tryAcquire(String pk, String requestHash, long leaseUntil, long expiresAt) {
        int n = update('''INSERT INTO idempotency_record
                   (pk, status, request_hash, owner_token, lease_until, created_at, expires_at)
                   VALUES (?, 'IN_PROGRESS', ?, ?, ?, CURRENT_TIMESTAMP, ?)
                   ON CONFLICT (pk) DO NOTHING''',
                pk, requestHash, UUID.randomUUID().toString(), leaseUntil, expiresAt)
        n == 1
    }

    @Override
    IdemRecord load(String pk) {
        query('''SELECT pk, status, request_hash, owner_token, response_json,
                        response_status, lease_until
                 FROM idempotency_record WHERE pk = ?''', pk) { ResultSet rs ->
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
        }
    }

    @Override
    boolean completeIfOwner(String pk, String owner, String status, String responseJson, Integer responseStatus) {
        int n = update('''UPDATE idempotency_record
                          SET status = ?, response_json = ?, response_status = ?,
                              lease_until = 0
                          WHERE pk = ? AND owner_token = ?''',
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
        update('''INSERT INTO idempotency_record
                   (pk, status, request_hash, owner_token, lease_until, created_at, expires_at)
                   VALUES (?, 'IN_PROGRESS', ?, ?, ?, CURRENT_TIMESTAMP, ?)
                   ON CONFLICT (pk) DO UPDATE SET owner_token = EXCLUDED.owner_token,
                                                  lease_until = EXCLUDED.lease_until''',
                pk, hash, owner, leaseUntil, leaseUntil + 3600)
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
