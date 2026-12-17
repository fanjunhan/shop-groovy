package com.acme.shop.event

import com.acme.shop.domain.EventConsumeRecord
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.data.connection.annotation.Connectable
import jakarta.inject.Singleton

import javax.sql.DataSource
import java.sql.Connection
import java.sql.SQLException

/**
 * 事件消费去重的 JDBC 实现（本地 / 测试 / 无 DynamoDB 环境）。
 *
 * <p>插入用 INSERT ... SELECT ... WHERE NOT EXISTS + 唯一主键兜底：
 * 并发重复消费时只有一个请求能插入成功，其余返回 false，等价于 DynamoDB 条件写。
 */
@CompileStatic
@Singleton
@Connectable
@Requires(property = 'shop.events.dedup', notEquals = 'dynamo')
class JdbcEventIdempotencyStore implements EventIdempotencyStore {

    private final DataSource dataSource

    JdbcEventIdempotencyStore(DataSource dataSource) {
        this.dataSource = dataSource
    }

    @Override
    boolean claim(String tenantId, String eventId) {
        String pk = EventConsumeRecord.keyOf(tenantId, eventId)
        try {
            int n = update('''INSERT INTO event_consume_record (pk, tenant_id, event_id, consumed_at)
                              SELECT ?, ?, ?, CURRENT_TIMESTAMP
                              WHERE NOT EXISTS (SELECT 1 FROM event_consume_record WHERE pk = ?)''',
                    pk, tenantId, eventId, pk)
            return n == 1
        } catch (SQLException e) {
            if (isDuplicateKey(e)) return false
            throw e
        }
    }

    private static boolean isDuplicateKey(SQLException e) {
        String state = e.sqlState
        state == '23505' || state == '23000' || e.message?.toLowerCase()?.contains('unique')
    }

    private int update(String sql, Object... params) {
        dataSource.connection.withCloseable { Connection c ->
            c.prepareStatement(sql).withCloseable { ps ->
                params.eachWithIndex { p, i -> ps.setObject(i + 1, p) }
                ps.executeUpdate()
            }
        }
    }
}
