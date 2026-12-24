package com.acme.shop.repo

import com.acme.shop.domain.CustomerCoupon
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface CustomerCouponRepository extends CrudRepository<CustomerCoupon, Long> {

    @Query('SELECT * FROM customer_coupon WHERE tenant_id = :tenantId AND customer_id = :customerId AND status = \'UNUSED\' ORDER BY claimed_at DESC')
    List<CustomerCoupon> findUnused(String tenantId, String customerId)

    @Query('SELECT * FROM customer_coupon WHERE tenant_id = :tenantId AND customer_id = :customerId AND coupon_id = :couponId')
    Optional<CustomerCoupon> findByCustomerAndCoupon(String tenantId, String customerId, Long couponId)

    /** 条件迁移：UNUSED → USED，返回 1 表示成功。 */
    @Query('UPDATE customer_coupon SET status = \'USED\', order_no = :orderNo, used_at = :usedAt WHERE tenant_id = :tenantId AND customer_id = :customerId AND coupon_id = :couponId AND status = \'UNUSED\'')
    int markUsed(String tenantId, String customerId, Long couponId, String orderNo, java.time.Instant usedAt)
}
