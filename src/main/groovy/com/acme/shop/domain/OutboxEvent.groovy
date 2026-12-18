package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.GeneratedValue
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 事务性发件箱（修复项 2）。
 *
 * 与订单状态迁移在<b>同一个数据库事务</b>内写入，由 OutboxRelay 在事务外投递到
 * EventBridge，投递成功置 SENT，失败按指数退避重试，超限置 DEAD 等人工重放。
 * 这样消除「订单已提交但事件丢失」的窗口 —— 投递失败不再等于业务数据不一致。
 */
@CompileStatic
@MappedEntity('outbox_event')
class OutboxEvent {

    static enum Status {
        /** 待投递 */
        PENDING,
        /** 已被某个 relay 实例认领，投递中（崩溃后由僵尸回收归还 PENDING） */
        CLAIMED,
        /** 投递成功 */
        SENT,
        /** 超过最大重试次数，需人工介入 */
        DEAD
    }

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('aggregate_type')
    String aggregateType

    @MappedProperty('aggregate_id')
    String aggregateId

    @MappedProperty('event_type')
    String eventType

    /** 已序列化的事件 JSON，投递时直接作为 EventBridge detail，避免二次序列化差异 */
    @MappedProperty(value = 'payload', definition = 'VARCHAR(4000)')
    String payload

    @MappedProperty('status')
    Status status = Status.PENDING

    @MappedProperty('attempts')
    int attempts = 0

    /**
     * 截断到微秒：H2 TIMESTAMP(6) 对纳秒部分四舍五入，若向上进位会让刚写入的事件
     * 在紧接着的 drain 中大于 Instant.now()，被误判为“未到重试时间”而漏投。
     */
    @MappedProperty('next_attempt_at')
    Instant nextAttemptAt = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @MappedProperty('claimed_by')
    @Nullable
    String claimedBy

    @MappedProperty('claimed_at')
    @Nullable
    Instant claimedAt

    @MappedProperty(value = 'last_error', definition = 'VARCHAR(600)')
    @Nullable
    String lastError

    @MappedProperty('created_at')
    Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS)

    OutboxEvent() {}

    OutboxEvent(String tenantId, String aggregateType, String aggregateId, String eventType, String payload) {
        this.tenantId = tenantId
        this.aggregateType = aggregateType
        this.aggregateId = aggregateId
        this.eventType = eventType
        this.payload = payload
    }
}
