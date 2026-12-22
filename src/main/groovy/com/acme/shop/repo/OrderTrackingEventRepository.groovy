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

    /** 承运商自动同步去重：同一 carrierEventId 只追加一次。 */
    boolean existsByTenantIdAndCarrierEventId(String tenantId, String carrierEventId)

    Optional<OrderTrackingEvent> findByTenantIdAndCarrierEventId(String tenantId, String carrierEventId)
}
