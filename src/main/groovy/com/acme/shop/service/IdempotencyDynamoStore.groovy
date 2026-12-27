package com.acme.shop.service

import com.acme.shop.dynamo.IdempotencyEntity
import com.acme.shop.service.IdempotencyService.IdemRecord
import com.acme.shop.service.IdempotencyService.Store
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable
import software.amazon.awssdk.enhanced.dynamodb.Expression
import software.amazon.awssdk.enhanced.dynamodb.Key
import software.amazon.awssdk.enhanced.dynamodb.TableSchema
import software.amazon.awssdk.enhanced.dynamodb.model.PutItemEnhancedRequest
import software.amazon.awssdk.enhanced.dynamodb.model.ScanEnhancedRequest
import software.amazon.awssdk.enhanced.dynamodb.model.UpdateItemEnhancedRequest
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 生产幂等存储：DynamoDB + 条件写抢占（修复项 1 的生产实现）。
 *
 * <p>抢占靠 {@code attribute_not_exists(pk)}，完结/接管靠 {@code ownerToken = :expected}，
 * 两者都是服务端条件判断，不存在「先读后写」的竞态窗口 —— 这是与 v3 唯一的本质差别。
 * TTL 由 DynamoDB 后台异步清理（延迟可达 48h），因此读取侧仍会看到过期记录，
 * 但租约判断基于 leaseUntil/创建时间，不会误放行。
 *
 * <p>仅在有 DynamoDbEnhancedClient 且 shop.idempotency.backend=dynamo 时生效，
 * 否则由 {@link IdempotencyJdbcStore} 兜底，本地测试不依赖 AWS。
 */
@CompileStatic
@Singleton
@Replaces(Store)
@Requires(beans = DynamoDbEnhancedClient)
@Requires(property = 'shop.idempotency.backend', value = 'dynamo')
class IdempotencyDynamoStore implements Store {

    private static final TableSchema<IdempotencyEntity> SCHEMA = TableSchema.fromBean(IdempotencyEntity)

    private final DynamoDbTable<IdempotencyEntity> table
    private final int leaseSeconds

    IdempotencyDynamoStore(DynamoDbEnhancedClient enhanced,
                           String tableName,
                           @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.idempotency.lease', defaultValue = '60s') String lease) {
        this.table = enhanced.table(tableName, SCHEMA)
        this.leaseSeconds = Math.max(5, parseSeconds(lease))
    }

    @Override
    boolean tryAcquire(String pk, String requestHash, String owner, long leaseUntil, long expiresAt) {
        def entity = new IdempotencyEntity(
                pk: pk,
                status: 'IN_PROGRESS',
                requestHash: requestHash,
                ownerToken: owner,
                leaseUntil: leaseUntil,
                expireAt: expiresAt)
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

    @Override
    boolean takeoverIfOwner(String pk, String oldOwner, String newOwner, long leaseUntil) {
        def e = new IdempotencyEntity(pk: pk, status: 'IN_PROGRESS', ownerToken: newOwner, leaseUntil: leaseUntil)
        try {
            table.updateItem(UpdateItemEnhancedRequest.builder(IdempotencyEntity)
                    .item(e).ignoreNulls(true)
                    .conditionExpression(Expression.builder()
                            .expression('#o = :owner AND #s <> :done')
                            .putExpressionName('#o', 'ownerToken')
                            .putExpressionName('#s', 'status')
                            .putExpressionValue(':owner', AttributeValue.builder().s(oldOwner).build())
                            .putExpressionValue(':done', AttributeValue.builder().s('COMPLETED').build())
                            .build())
                    .build())
            return true
        } catch (ConditionalCheckFailedException ignored) {
            return false
        }
    }

    @Override
    IdemRecord load(String pk) {
        def e = table.getItem(Key.builder().partitionValue(pk).build())
        if (e == null) return null
        def r = new IdemRecord()
        r.pk = e.pk
        r.status = e.status
        r.requestHash = e.requestHash
        r.ownerToken = e.ownerToken
        r.responseJson = e.responseJson
        r.responseStatus = e.responseStatus
        r.leaseUntil = e.leaseUntil ?: 0L
        r
    }

    @Override
    boolean completeIfOwner(String pk, String owner, String status, String responseJson, Integer responseStatus) {
        def e = new IdempotencyEntity(pk: pk, status: status, ownerToken: owner,
                responseJson: responseJson, responseStatus: responseStatus)
        try {
            table.updateItem(UpdateItemEnhancedRequest.builder(IdempotencyEntity)
                    .item(e)
                    .ignoreNulls(true)
                    // 仅允许 IN_PROGRESS → 终态，防止晚到的 fail() 覆写已 COMPLETED 的回放响应
                    .conditionExpression(Expression.builder()
                            .expression('#o = :owner AND #s = :st')
                            .putExpressionName('#o', 'ownerToken')
                            .putExpressionName('#s', 'status')
                            .putExpressionValue(':owner', AttributeValue.builder().s(owner).build())
                            .putExpressionValue(':st', AttributeValue.builder().s('IN_PROGRESS').build())
                            .build())
                    .build())
            return true
        } catch (ConditionalCheckFailedException ignored) {
            return false
        }
    }

    @Override
    boolean renewIfOwner(String pk, String owner, long leaseUntil) {
        def e = new IdempotencyEntity(pk: pk, ownerToken: owner, leaseUntil: leaseUntil)
        try {
            table.updateItem(UpdateItemEnhancedRequest.builder(IdempotencyEntity)
                    .item(e).ignoreNulls(true)
                    .conditionExpression(Expression.builder()
                            .expression('#o = :owner AND #s = :st')
                            .putExpressionName('#o', 'ownerToken')
                            .putExpressionName('#s', 'status')
                            .putExpressionValue(':owner', AttributeValue.builder().s(owner).build())
                            .putExpressionValue(':st', AttributeValue.builder().s('IN_PROGRESS').build())
                            .build())
                    .build())
            return true
        } catch (ConditionalCheckFailedException ignored) {
            return false
        }
    }

    /**
     * 扫描租约过期的 IN_PROGRESS 记录并置 FAILED。
     * 注意：全表扫描<b>只应</b>由低频兜底任务调用（分钟级），切勿放进请求链路。
     * 记录量增长后应改用 GSI（status + leaseUntil）或改由 DynamoDB TTL + Streams 驱动。
     */
    @Override
    int expireLeases(long now) {
        int n = 0
        def items = table.scan(ScanEnhancedRequest.builder().build()).items()
        for (def e : items) {
            if (e.status != 'IN_PROGRESS') continue
            if ((e.leaseUntil ?: 0L) > now) continue
            try {
                table.updateItem(UpdateItemEnhancedRequest.builder(IdempotencyEntity)
                        .item(new IdempotencyEntity(pk: e.pk, status: 'FAILED', ownerToken: e.ownerToken))
                        .ignoreNulls(true)
                        .conditionExpression(Expression.builder()
                                .expression('#o = :owner AND #s = :st')
                                .putExpressionName('#o', 'ownerToken')
                                .putExpressionName('#s', 'status')
                                .putExpressionValue(':owner', AttributeValue.builder().s(e.ownerToken).build())
                                .putExpressionValue(':st', AttributeValue.builder().s('IN_PROGRESS').build())
                                .build())
                        .build())
                n++
            } catch (ConditionalCheckFailedException ignored) {
                // 已被接管或完结，跳过
            }
        }
        n
    }

    int leaseSeconds() { leaseSeconds }

    /** 测试辅助：直接写一条记录，用于构造接管场景。 */
    void putForTest(IdempotencyEntity e) {
        table.putItem(PutItemEnhancedRequest.builder(IdempotencyEntity).item(e).build())
    }

    static int parseSeconds(String v) {
        if (!v) return 60
        def m = v =~ /^\s*(\d+)\s*(s|sec|m|min|h)?\s*$/
        if (!m.matches()) return 60
        long n = m.group(1).toLong()
        switch (m.group(2)) {
            case 'h': return (int) (n * 3600)
            case 's': case 'sec': return (int) n
            default: return (int) (n * 60)
        }
    }

    /** 供 sweep 计算 deadline 使用。 */
    static long deadlineEpoch(int seconds) {
        Instant.now().minus(seconds, ChronoUnit.SECONDS).epochSecond
    }
}
