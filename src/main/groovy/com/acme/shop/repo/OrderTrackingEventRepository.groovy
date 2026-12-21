package com.acme.shop.repo

import com.acme.shop.domain.OrderTrackingEvent
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface OrderTrackingEventRepository extends CrudRepository<OrderTrackingEvent, Long> {

    @Query('''SELECT * FROM order_tracking_event
              WHERE tenant_id = :tenantId AND order_no = :orderNo
              ORDER BY occurred_at ASC, id ASC''')
    List<OrderTrackingEvent> findEvents(String tenantId, String orderNo)
}
