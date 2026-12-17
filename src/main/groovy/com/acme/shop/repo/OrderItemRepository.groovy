package com.acme.shop.repo

import com.acme.shop.domain.OrderItem
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

/**
 * 订单项仓储。Micronaut Data JDBC 自动提供 save/findAll/delete 等基础方法。
 * 额外查询按 order 或 tenant + order 取条目。
 */
@JdbcRepository(dialect = Dialect.ANSI)
interface OrderItemRepository extends CrudRepository<OrderItem, Long> {

    List<OrderItem> findByOrderId(Long orderId)

    List<OrderItem> findByTenantIdAndOrderId(String tenantId, Long orderId)
}
