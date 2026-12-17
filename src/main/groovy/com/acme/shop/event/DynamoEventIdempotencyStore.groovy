package com.acme.shop.event

import com.acme.shop.dynamo.IdempotencyEntity
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable
import software.amazon.awssdk.enhanced.dynamodb.Expression
import software.amazon.awssdk.enhanced.dynamodb.TableSchema
import software.amazon.awssdk.enhanced.dynamodb.model.PutItemEnhancedRequest
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 事件消费去重的 DynamoDB 实现（生产）：attribute_not_exists(pk) 条件写抢占，TTL 7 天。
 *
 * <p>与 {@link JdbcEventIdempotencyStore} 语义一致，通过 shop.events.dedup=dynamo 切换。
 * 复用 idempotency 表，键为 IDEM#{tenantId}#evt#{eventId}。
 */
@CompileStatic
@Singleton
@Replaces(EventIdempotencyStore)
@Requires(beans = DynamoDbEnhancedClient)
@Requires(property = 'shop.events.dedup', value = 'dynamo')
class DynamoEventIdempotencyStore implements EventIdempotencyStore {

    private static final TableSchema<IdempotencyEntity> SCHEMA = TableSchema.fromBean(IdempotencyEntity)

    private final DynamoDbTable<IdempotencyEntity> table

    DynamoEventIdempotencyStore(DynamoDbEnhancedClient enhanced,
                                @Value('${shop.idempotency.table:shop-idempotency}') String tableName) {
        this.table = enhanced.table(tableName, SCHEMA)
    }

    @Override
    boolean claim(String tenantId, String eventId) {
        def entity = new IdempotencyEntity(
                pk: IdempotencyEntity.eventKeyOf(tenantId, eventId),
                status: 'CONSUMED',
                expireAt: Instant.now().plus(7, ChronoUnit.DAYS).epochSecond)
        try {
            table.putItem(PutItemEnhancedRequest.builder(IdempotencyEntity)
                    .item(entity)
                    .conditionExpression(Expression.builder()
                            .expression('attribute_not_exists(pk)')
                            .build())
                    .build())
            return true
        } catch (ConditionalCheckFailedException ignored) {
            return false
        }
    }
}
