package com.acme.shop.repo

import com.acme.shop.domain.CartItem
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.data.connection.annotation.Connectable
import jakarta.inject.Singleton

import javax.sql.DataSource
import java.sql.Connection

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
            def ps = c.prepareStatement(
                'SELECT product_id, sku, name, qty, unit_price_cents FROM cart_item ' +
                'WHERE tenant_id = ? AND customer_id = ? ORDER BY id')
            ps.setString(1, tenantId); ps.setString(2, customerId)
            def rs = ps.executeQuery()
            def out = []
            while (rs.next()) {
                out << new CartItem(rs.getLong(1), rs.getString(2), rs.getString(3),
                                    rs.getInt(4), rs.getLong(5))
            }
            out
        }
    }

    @Override
    CartItem add(String tenantId, String customerId, Long productId, String sku, String name,
                 long unitPriceCents, int qty) {
        withConn { c ->
            def up = c.prepareStatement(
                'UPDATE cart_item SET qty = qty + ? WHERE tenant_id = ? AND customer_id = ? AND product_id = ?')
            up.setInt(1, qty); up.setString(2, tenantId); up.setString(3, customerId); up.setLong(4, productId)
            if (up.executeUpdate() > 0) {
                return load(tenantId, customerId).find { it.productId == productId }
            }
            def ins = c.prepareStatement(
                'INSERT INTO cart_item(tenant_id, customer_id, product_id, sku, name, qty, unit_price_cents) ' +
                'VALUES(?,?,?,?,?,?,?)')
            ins.setString(1, tenantId); ins.setString(2, customerId); ins.setLong(3, productId)
            ins.setString(4, sku); ins.setString(5, name); ins.setInt(6, qty); ins.setLong(7, unitPriceCents)
            ins.executeUpdate()
            new CartItem(productId, sku, name, qty, unitPriceCents)
        }
    }

    @Override
    void updateQty(String tenantId, String customerId, Long productId, int qty) {
        withConn { c ->
            if (qty <= 0) {
                def d = c.prepareStatement(
                    'DELETE FROM cart_item WHERE tenant_id = ? AND customer_id = ? AND product_id = ?')
                d.setString(1, tenantId); d.setString(2, customerId); d.setLong(3, productId)
                d.executeUpdate()
            } else {
                def u = c.prepareStatement(
                    'UPDATE cart_item SET qty = ? WHERE tenant_id = ? AND customer_id = ? AND product_id = ?')
                u.setInt(1, qty); u.setString(2, tenantId); u.setString(3, customerId); u.setLong(4, productId)
                u.executeUpdate()
            }
        }
    }

    @Override
    void clear(String tenantId, String customerId) {
        withConn { c ->
            def d = c.prepareStatement('DELETE FROM cart_item WHERE tenant_id = ? AND customer_id = ?')
            d.setString(1, tenantId); d.setString(2, customerId)
            d.executeUpdate()
        }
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
