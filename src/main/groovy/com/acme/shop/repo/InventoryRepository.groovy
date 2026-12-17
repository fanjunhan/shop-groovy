package com.acme.shop.repo

import com.acme.shop.domain.InventoryItem
import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository

@JdbcRepository(dialect = Dialect.ANSI)
interface InventoryRepository extends CrudRepository<InventoryItem, Long> {

    List<InventoryItem> findByTenantIdAndProductId(String tenantId, Long productId)

    void deleteByTenantIdAndProductId(String tenantId, Long productId)

    @Query('SELECT COALESCE(SUM(available), 0) FROM inventory_item WHERE tenant_id = :tenantId AND product_id = :productId')
    int sumAvailable(String tenantId, Long productId)

    /**
     * 条件更新：只有 available 足够才扣减。等价于 DynamoDB UpdateItem + ConditionExpression。
     * 返回受影响行数：1=扣减成功，0=库存不足或版本冲突 → 调用方换桶重试。
     */
    @Query('''UPDATE inventory_item
              SET available = available - :qty, reserved = reserved + :qty, version = version + 1
              WHERE tenant_id = :tenantId AND product_id = :productId
                AND bucket = :bucket AND available >= :qty''')
    int tryReserve(String tenantId, Long productId, int bucket, int qty)

    @Query('''UPDATE inventory_item
              SET available = available + :qty, reserved = reserved - :qty, version = version + 1
              WHERE tenant_id = :tenantId AND product_id = :productId AND bucket = :bucket''')
    int release(String tenantId, Long productId, int bucket, int qty)
}
