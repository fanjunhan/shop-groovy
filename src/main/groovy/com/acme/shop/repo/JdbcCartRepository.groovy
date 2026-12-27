package com.acme.shop.repo

import com.acme.shop.domain.CartItem
import com.acme.shop.error.ApiException
import com.acme.shop.error.JdbcErrorClassifier
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.data.connection.annotation.Connectable
import jakarta.inject.Singleton

import javax.sql.DataSource
import java.sql.Connection
import java.sql.SQLException
import java.sql.Savepoint

/**
 * JDBC 购物车实现（H2/Aurora）。生产环境替换为 DynamoDB：
 * PK=TENANT#t#CUSTOMER#c, SK=CART#ACTIVE, TTL=30d，并加 Redis 二级缓存。
 */
@CompileStatic
@Singleton
@Connectable
@Requires(beans = DataSource)
class JdbcCartRepository implements CartRepository {

    private final DataSource dataSource

    JdbcCartRepository(DataSource dataSource) { this.dataSource = dataSource }

    @Override
    List<CartItem> load(String tenantId, String customerId) {
        withConn { c ->
            c.prepareStatement(
                'SELECT product_id, sku, name, qty, unit_price_cents FROM cart_item ' +
                'WHERE tenant_id = ? AND customer_id = ? ORDER BY id').withCloseable { ps ->
                ps.setString(1, tenantId); ps.setString(2, customerId)
                ps.executeQuery().withCloseable { rs ->
                    def out = [] as List<CartItem>
                    while (rs.next()) {
                        out << new CartItem(rs.getLong(1), rs.getString(2), rs.getString(3),
                                            rs.getInt(4), rs.getLong(5))
                    }
                    out
                }
            }
        }
    }

    @Override
    CartItem add(String tenantId, String customerId, Long productId, String sku, String name,
                 long unitPriceCents, int qty) {
        withConn { c ->
            // 注意：Groovy 的 return 只从当前闭包返回，不能从 withCloseable/withConn 所在的外部方法返回；
            // 因此这里用局部接收返回值，避免 UPDATE 成功后继续执行下面的 INSERT 触发唯一索引冲突。
            CartItem updated = incrementAndLoad(c, tenantId, customerId, productId, sku, name, unitPriceCents, qty)
            if (updated != null) return updated
            // 不存在则插入，并用传入的商品快照填充 sku/name/price。
            // 并发两个请求同时 INSERT 时只有一个成功，另一个撞唯一键；用 savepoint 回滚
            // （PG 事务内唯一键失败会进入 25P02 aborted，必须 rollback savepoint 才能继续 SQL）
            // 后改为增量 UPDATE，结果与串行执行一致，不把竞态漏成 500。
            Savepoint sp = c.autoCommit ? null : c.setSavepoint()
            try {
                c.prepareStatement(
                    'INSERT INTO cart_item(tenant_id, customer_id, product_id, sku, name, qty, unit_price_cents) ' +
                    'VALUES(?,?,?,?,?,?,?)').withCloseable { ins ->
                    ins.setString(1, tenantId); ins.setString(2, customerId); ins.setLong(3, productId)
                    ins.setString(4, sku); ins.setString(5, name); ins.setInt(6, qty); ins.setLong(7, unitPriceCents)
                    ins.executeUpdate()
                }
            } catch (SQLException e) {
                if (!rollbackDuplicateInsert(c, e, sp)) throw e
                CartItem concurrent = incrementAndLoad(c, tenantId, customerId, productId, sku, name, unitPriceCents, qty)
                if (concurrent != null) return concurrent
                throw e
            }
            new CartItem(productId, sku, name, qty, unitPriceCents)
        }
    }

    @Override
    void updateQty(String tenantId, String customerId, Long productId, int qty) {
        withConn { c ->
            if (qty <= 0) {
                c.prepareStatement(
                    'DELETE FROM cart_item WHERE tenant_id = ? AND customer_id = ? AND product_id = ?').withCloseable { d ->
                    d.setString(1, tenantId); d.setString(2, customerId); d.setLong(3, productId)
                    d.executeUpdate()
                }
                return
            }
            int updated = c.prepareStatement(
                'UPDATE cart_item SET qty = ? WHERE tenant_id = ? AND customer_id = ? AND product_id = ?').withCloseable { u ->
                u.setInt(1, qty); u.setString(2, tenantId); u.setString(3, customerId); u.setLong(4, productId)
                u.executeUpdate()
            }
            if (updated > 0) return
            // PUT 语义是幂等 upsert：空购物车也应按 productId 插入，
            // 否则 UPDATE 0 行静默返回 200 会让后续结算报 CART_EMPTY。
            def snap = c.prepareStatement(
                'SELECT sku, name, price_cents FROM product WHERE tenant_id = ? AND id = ? AND active = TRUE').withCloseable { q ->
                q.setString(1, tenantId); q.setLong(2, productId)
                q.executeQuery().withCloseable { rs ->
                    rs.next() ? [sku: rs.getString(1), name: rs.getString(2), price: rs.getLong(3)] : null
                }
            }
            if (snap == null) {
                throw new ApiException.NotFound("商品 ${productId} 不存在或已下架", 'PRODUCT_NOT_FOUND')
            }
            Savepoint sp = c.autoCommit ? null : c.setSavepoint()
            try {
                c.prepareStatement(
                    'INSERT INTO cart_item(tenant_id, customer_id, product_id, sku, name, qty, unit_price_cents) ' +
                    'VALUES(?,?,?,?,?,?,?)').withCloseable { ins ->
                    ins.setString(1, tenantId); ins.setString(2, customerId); ins.setLong(3, productId)
                    ins.setString(4, (String) snap.sku); ins.setString(5, (String) snap.name)
                    ins.setInt(6, qty); ins.setLong(7, (Long) snap.price)
                    ins.executeUpdate()
                }
            } catch (SQLException e) {
                if (!rollbackDuplicateInsert(c, e, sp)) throw e
                // PUT 语义：并发插入胜出后以本次 qty 覆盖，而不是叠加
                int retried = c.prepareStatement(
                    'UPDATE cart_item SET qty = ? WHERE tenant_id = ? AND customer_id = ? AND product_id = ?').withCloseable { u ->
                    u.setInt(1, qty); u.setString(2, tenantId); u.setString(3, customerId); u.setLong(4, productId)
                    u.executeUpdate()
                }
                if (retried <= 0) throw e
            }
        }
    }

    @Override
    void clear(String tenantId, String customerId) {
        withConn { c ->
            c.prepareStatement('DELETE FROM cart_item WHERE tenant_id = ? AND customer_id = ?').withCloseable { d ->
                d.setString(1, tenantId); d.setString(2, customerId)
                d.executeUpdate()
            }
        }
    }

    /** 条件增量并只回查当前商品这一行；不存在返回 null。 */
    private static CartItem incrementAndLoad(Connection c, String tenantId, String customerId,
                                             Long productId, String sku, String name,
                                             long unitPriceCents, int qty) {
        int updated = c.prepareStatement(
            'UPDATE cart_item SET qty = qty + ? WHERE tenant_id = ? AND customer_id = ? AND product_id = ?').withCloseable { up ->
            up.setInt(1, qty); up.setString(2, tenantId); up.setString(3, customerId); up.setLong(4, productId)
            up.executeUpdate()
        }
        if (updated <= 0) return null
        c.prepareStatement(
                'SELECT qty FROM cart_item WHERE tenant_id = ? AND customer_id = ? AND product_id = ?').withCloseable { q ->
            q.setString(1, tenantId); q.setString(2, customerId); q.setLong(3, productId)
            q.executeQuery().withCloseable { rs ->
                int finalQty = rs.next() ? rs.getInt(1) : qty
                new CartItem(productId, sku, name, finalQty, unitPriceCents)
            }
        }
    }

    /**
     * 回滚 INSERT 前的 savepoint 以解除 PG 25P02 aborted 状态，并判定是否为并发唯一键冲突。
     * autoCommit 模式下没有 savepoint（单语句独立事务），直接按 SQLState 分类。
     */
    private static boolean rollbackDuplicateInsert(Connection c, SQLException e, Savepoint sp) {
        if (sp != null) c.rollback(sp)
        JdbcErrorClassifier.isDuplicateKey(e)
    }

    private <T> T withConn(Closure<T> block) {
        Connection c = dataSource.connection
        try {
            // 不要在这里改 autoCommit：若处于 @Transactional 内，连接由事务管理器持有，
            // 改成 true 会让 SQL 立即提交并导致后续 rollback 失败。
            return block.call(c)
        } finally {
            c.close()
        }
    }
}
