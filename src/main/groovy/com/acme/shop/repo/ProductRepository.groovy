package com.acme.shop.repo

import com.acme.shop.domain.Product
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface ProductRepository extends CrudRepository<Product, Long> {

    /** 所有读都带 tenantId 打头，杜绝跨租户读取。 */
    List<Product> findByTenantIdAndActiveTrueOrderByIdAsc(String tenantId)

    Optional<Product> findByTenantIdAndId(String tenantId, Long id)

    Optional<Product> findByTenantIdAndSku(String tenantId, String sku)

    boolean existsByTenantIdAndSku(String tenantId, String sku)

    @Query('''UPDATE product SET price_cents = :priceCents, version = version + 1
              WHERE tenant_id = :tenantId AND id = :id AND version = :expectedVersion''')
    int updatePriceIfVersionMatches(String tenantId, Long id, long priceCents, long expectedVersion)
}
