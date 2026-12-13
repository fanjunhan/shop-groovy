package com.acme.shop.repo

import com.acme.shop.domain.CartItem
import com.acme.shop.dynamo.CartItemEntity
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable
import software.amazon.awssdk.enhanced.dynamodb.Key
import software.amazon.awssdk.enhanced.dynamodb.TableSchema
import software.amazon.awssdk.enhanced.dynamodb.model.UpdateItemEnhancedRequest
import software.amazon.awssdk.services.dynamodb.model.AttributeValue

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * DynamoDB 购物车：PK=TENANT#{t}#CUSTOMER#{c}, SK=CART#ACTIVE, TTL=30d。
 * 仅当 classpath 有 DynamoDbEnhancedClient 且 shop.cart.backend=dynamo 时装配，
 * 否则回落到 JdbcCartRepository（本地/H2 测试）。
 *
 * 注意：这里一行一购物车（SK 固定），适合演示；生产若一个客户购物车商品多、
 * 或多人并发改同一购物车，建议改为每商品一行（SK=PRODUCT#{productId}），
 * 用 TransactWriteItems 保证一致性。
 */
@CompileStatic
@Singleton
@Requires(beans = DynamoDbEnhancedClient)
@Requires(property = 'shop.cart.backend', value = 'dynamo')
class DynamoCartRepository implements CartRepository {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DynamoCartRepository)
    private static final TableSchema<CartItemEntity> SCHEMA = TableSchema.fromBean(CartItemEntity)

    private final DynamoDbTable<CartItemEntity> table
    private final int ttlDays

    DynamoCartRepository(DynamoDbEnhancedClient client,
                         @Value('${shop.cart.table:shop-cart}') String tableName,
                         @Value('${shop.cart.ttl-days:30}') int ttlDays) {
        this.table = client.table(tableName, SCHEMA)
        this.ttlDays = ttlDays
    }

    static String pk(String tenantId, String customerId) { "TENANT#$tenantId#CUSTOMER#$customerId" }
    static String sk() { 'CART#ACTIVE' }

    static Key keyOf(String tenantId, String customerId) {
        Key.builder().partitionValue(pk(tenantId, customerId)).sortValue(sk()).build()
    }

    @Timed('cart.dynamo.load')
    @Override
    List<CartItem> load(String tenantId, String customerId) {
        def e = table.getItem(keyOf(tenantId, customerId))
        if (e == null || e.productId == null) return []
        [new CartItem(e.productId, e.sku, e.name, e.qty, e.unitPriceCents)]
    }

    /** 同一商品：qty 原子累加；换商品：整行覆盖。并发下不丢更新（ADD 语义）。 */
    @Timed('cart.dynamo.add')
    @Override
    CartItem add(String tenantId, String customerId, Long productId, String sku, String name,
                 long unitPriceCents, int qty) {
        def now = Instant.now()
        table.updateItem(UpdateItemEnhancedRequest.builder(CartItemEntity)
            .key(keyOf(tenantId, customerId))
            .ignoreNulls(true)
            .item(new CartItemEntity(pk: pk(tenantId, customerId), sk: sk(), productId: productId,
                sku: sku, name: name, qty: qty, unitPriceCents: unitPriceCents,
                updatedAt: now.toString(), expireAt: now.plus(ttlDays, ChronoUnit.DAYS).epochSecond))
            .updateExpression('SET #pid = :pid, #sku = :sku, #name = :name, #price = :price, ' +
                '#u = :u, #exp = :exp ADD #qty :q')
            .expressionNames(['#pid': 'productId', '#sku': 'sku', '#name': 'name', '#price': 'unitPriceCents',
                '#u': 'updatedAt', '#exp': 'expireAt', '#qty': 'qty'])
            .expressionValues([':pid': AttributeValue.builder().n(productId.toString()).build(),
                ':sku': AttributeValue.builder().s(sku).build(),
                ':name': AttributeValue.builder().s(name).build(),
                ':price': AttributeValue.builder().n(unitPriceCents.toString()).build(),
                ':u': AttributeValue.builder().s(now.toString()).build(),
                ':exp': AttributeValue.builder().n(now.plus(ttlDays, ChronoUnit.DAYS).epochSecond.toString()).build(),
                ':q': AttributeValue.builder().n(qty.toString()).build()])
            .build())
        new CartItem(productId, sku, name, qty, unitPriceCents)
    }

    @Override
    void updateQty(String tenantId, String customerId, Long productId, int qty) {
        if (qty <= 0) { clear(tenantId, customerId); return }
        def now = Instant.now().toString()
        table.updateItem(UpdateItemEnhancedRequest.builder(CartItemEntity)
            .key(keyOf(tenantId, customerId))
            .ignoreNulls(true)
            .item(new CartItemEntity(pk: pk(tenantId, customerId), sk: sk(), productId: productId, qty: qty))
            .updateExpression('SET #qty = :q, #u = :u')
            .expressionNames(['#qty': 'qty', '#u': 'updatedAt'])
            .expressionValues([':q': AttributeValue.builder().n(qty.toString()).build(),
                ':u': AttributeValue.builder().s(now).build()])
            .build())
    }

    @Override
    void clear(String tenantId, String customerId) {
        table.deleteItem(keyOf(tenantId, customerId))
    }
}
