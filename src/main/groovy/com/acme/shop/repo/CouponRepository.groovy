package com.acme.shop.repo

import com.acme.shop.domain.Coupon
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface CouponRepository extends CrudRepository<Coupon, Long> {

    @Query('SELECT * FROM coupon WHERE tenant_id = :tenantId AND code = :code AND active = TRUE')
    Optional<Coupon> findActiveByCode(String tenantId, String code)

    @Query('SELECT * FROM coupon WHERE tenant_id = :tenantId AND active = TRUE ORDER BY id LIMIT :limit')
    List<Coupon> findActive(String tenantId, int limit)

    /** 条件 UPDATE：claimed_count +1，仅当 claimed_count < total_count（原子占发行名额，防超发）。 */
    @Query('UPDATE coupon SET claimed_count = claimed_count + 1 WHERE tenant_id = :tenantId AND id = :id AND claimed_count < total_count')
    int claimQuota(String tenantId, Long id)

    /** 条件 UPDATE：used_count +1，仅当 used_count < total_count。返回 1 表示成功。 */
    @Query('UPDATE coupon SET used_count = used_count + 1 WHERE tenant_id = :tenantId AND id = :id AND used_count < total_count')
    int incrementUsedCount(String tenantId, Long id)
}
