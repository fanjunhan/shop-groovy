package com.acme.shop.event

import com.acme.shop.dynamo.IdempotencyEntity
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable
import software.amazon.awssdk.enhanced.dynamodb.Expression
import software.amazon.awssdk.enhanced.dynamodb.TableSchema
import software.amazon.awssdk.enhanced.dynamodb.model.PutItemEnhancedRequest
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * order.placed 的 SQS 消费者（示例：履约/邮件 fanout 之一）。
 * 通过 DynamoDB 幂等表（TTL 7 天）保证 at-least-once 投递下的精确一次处理。
 * 生产上会拆成多个独立队列 + 独立 DLQ，这里合并为一个示例消费者。
 */
@CompileStatic
@Singleton
@Requires(beans = DynamoDbEnhancedClient)
@Requires(property = 'shop.events.backend', value = 'eventbridge')
class OrderPlacedConsumer {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(OrderPlacedConsumer)
    private static final TableSchema<IdempotencyEntity> SCHEMA = TableSchema.fromBean(IdempotencyEntity)

    private final DynamoDbTable<IdempotencyEntity> table

    OrderPlacedConsumer(DynamoDbEnhancedClient enhanced,
                        @Value('${shop.idempotency.table:shop-idempotency}') String tableName) {
        this.table = enhanced.table(tableName, SCHEMA)
    }

    /**
     * 处理一条 SQS 消息体（EventBridge envelope 或直投 JSON 均可，这里按 detail 解析）。
     * @return true 表示已处理；false 表示重复消息，可直接 ack 不投递 DLQ。
     */
    boolean handle(String eventId, String tenantId, String orderNo, String body) {
        def entity = new IdempotencyEntity(
            pk: IdempotencyEntity.keyOf(tenantId ?: 'public', "evt#$eventId"),
            orderNo: orderNo,
            expireAt: Instant.now().plus(7, ChronoUnit.DAYS).epochSecond)
        try {
            table.putItem(PutItemEnhancedRequest.builder(IdempotencyEntity)
                .item(entity)
                .conditionExpression(Expression.builder()
                    .expression('attribute_not_exists(pk)')
                    .build())
                .build())
        } catch (ConditionalCheckFailedException e) {
            LOG.info('duplicate event {} order={} skipped', eventId, orderNo)
            return false
        }
        LOG.info('handle order.placed order={} tenant={} body={}', orderNo, tenantId, body?.take(200))
        true
    }
}
