package com.acme.shop.repo

import com.acme.shop.domain.CartItem

/** 购物车仓储抽象。JDBC 实现用于本地/测试，生产切 DynamoDB 实现。 */
interface CartRepository {

    List<CartItem> load(String tenantId, String customerId)

    CartItem add(String tenantId, String customerId, Long productId, String sku, String name,
                 long unitPriceCents, int qty)

    void updateQty(String tenantId, String customerId, Long productId, int qty)

    void clear(String tenantId, String customerId)
}
