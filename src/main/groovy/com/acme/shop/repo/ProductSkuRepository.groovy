package com.acme.shop.repo

import com.acme.shop.domain.ProductSku
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface ProductSkuRepository extends CrudRepository<ProductSku, Long> {

    @Query('SELECT * FROM product_sku WHERE tenant_id = :tenantId AND product_id = :productId AND active = TRUE ORDER BY id LIMIT :limit')
    List<ProductSku> findActiveByProductId(String tenantId, Long productId, int limit)

    @Query('SELECT * FROM product_sku WHERE tenant_id = :tenantId AND sku_code = :skuCode AND active = TRUE')
    Optional<ProductSku> findActiveBySkuCode(String tenantId, String skuCode)

    @Query('SELECT * FROM product_sku WHERE tenant_id = :tenantId AND id = :id')
    Optional<ProductSku> findByTenantAndId(String tenantId, Long id)
}
