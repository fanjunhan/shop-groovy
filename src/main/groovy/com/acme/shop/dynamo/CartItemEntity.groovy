package com.acme.shop.dynamo

import groovy.transform.CompileStatic
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbAttribute
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbPartitionKey
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbSortKey

/**
 * 购物车行：PK=TENANT#{tenantId}#CUSTOMER#{customerId}, SK=CART#ACTIVE。
 * 生产按架构方案可改为按 SKU 分行（SK=CART#ACTIVE#{productId}）以支持部分更新；
 * 这里保持单文档，配合 UpdateItem 的 ADD 语义做原子累加。
 */
@CompileStatic
@DynamoDbBean
class CartItemEntity {

    private String pk
    private String sk
    private Long productId
    private String sku
    private String name
    private int qty
    private long unitPriceCents
    private String updatedAt
    private Long expireAt   // TTL 属性（epoch 秒）

    @DynamoDbPartitionKey
    @DynamoDbAttribute('pk')
    String getPk() { pk }
    void setPk(String v) { pk = v }

    @DynamoDbSortKey
    @DynamoDbAttribute('sk')
    String getSk() { sk }
    void setSk(String v) { sk = v }

    Long getProductId() { productId }
    void setProductId(Long v) { productId = v }

    String getSku() { sku }
    void setSku(String v) { sku = v }

    String getName() { name }
    void setName(String v) { name = v }

    int getQty() { qty }
    void setQty(int v) { qty = v }

    long getUnitPriceCents() { unitPriceCents }
    void setUnitPriceCents(long v) { unitPriceCents = v }

    String getUpdatedAt() { updatedAt }
    void setUpdatedAt(String v) { updatedAt = v }

    @DynamoDbAttribute('expireAt')
    Long getExpireAt() { expireAt }
    void setExpireAt(Long v) { expireAt = v }
}
