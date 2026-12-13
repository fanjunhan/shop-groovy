package com.acme.shop.dynamo

import groovy.transform.CompileStatic
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbAttribute
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbPartitionKey

/**
 * 幂等表（v3.1 扩展）：PK = IDEM#{tenantId}#{clientKey}。
 *
 * <p>v3 只有 pk/orderNo/expireAt，无法表达「进行中」与「回放响应」，
 * 因此抢占只能靠一次 GetItem 判断，存在 TOCTOU 竞态。v3.1 补齐状态机所需字段：
 * status / requestHash / ownerToken / leaseUntil / responseJson / responseStatus，
 * 抢占改用 PutItem + ConditionExpression(attribute_not_exists(pk))，
 * 完结与接管改用 ownerToken 条件更新 —— 全部是服务端条件判断，无竞态窗口。
 *
 * <p>TTL 属性仍为 expireAt（DynamoDB TTL 要求 epoch second 数值）。
 * 注意 DynamoDB 清理是异步的、延迟可达 48h，读取侧必须自己按 leaseUntil 判断是否过期。
 */
@CompileStatic
@DynamoDbBean
class IdempotencyEntity {

    private String pk
    private String status
    private String requestHash
    private String ownerToken
    private String responseJson
    private Integer responseStatus
    private Long leaseUntil
    private Long expireAt

    /** 下单链路的幂等键（与 SQS 消费去重键区分开，后者仍用 evt# 前缀）。 */
    static String keyOf(String tenantId, String idempotencyKey) {
        "IDEM#$tenantId#$idempotencyKey"
    }

    /** SQS/事件消费去重键，保留 v3 语义。 */
    static String eventKeyOf(String tenantId, String eventId) {
        "IDEM#$tenantId#evt#$eventId"
    }

    @DynamoDbPartitionKey
    @DynamoDbAttribute('pk')
    String getPk() { pk }
    void setPk(String v) { pk = v }

    @DynamoDbAttribute('status')
    String getStatus() { status }
    void setStatus(String v) { status = v }

    @DynamoDbAttribute('requestHash')
    String getRequestHash() { requestHash }
    void setRequestHash(String v) { requestHash = v }

    @DynamoDbAttribute('ownerToken')
    String getOwnerToken() { ownerToken }
    void setOwnerToken(String v) { ownerToken = v }

    @DynamoDbAttribute('responseJson')
    String getResponseJson() { responseJson }
    void setResponseJson(String v) { responseJson = v }

    @DynamoDbAttribute('responseStatus')
    Integer getResponseStatus() { responseStatus }
    void setResponseStatus(Integer v) { responseStatus = v }

    @DynamoDbAttribute('leaseUntil')
    Long getLeaseUntil() { leaseUntil }
    void setLeaseUntil(Long v) { leaseUntil = v }

    @DynamoDbAttribute('expireAt')
    Long getExpireAt() { expireAt }
    void setExpireAt(Long v) { expireAt = v }
}
