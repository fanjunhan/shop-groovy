package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.Id
import io.micronaut.data.annotation.MappedEntity
import io.micronaut.data.annotation.MappedProperty

import java.time.Instant

/**
 * 关系库版事件消费去重记录。
 *
 * <p>pk = IDEM#{tenantId}#evt#{eventId}，与 DynamoDB 幂等表键保持一致，
 * 本地/测试以及未启用 DynamoDB 的环境用于保证 at-least-once 投递下的精确一次消费。
 */
@CompileStatic
@MappedEntity('event_consume_record')
class EventConsumeRecord {

    static final int PK_MAX = 200
    static final int EVENT_ID_MAX = 96

    @Id
    @MappedProperty(value = 'pk', definition = 'VARCHAR(200)')
    String pk

    @MappedProperty(value = 'tenant_id', definition = 'VARCHAR(32)')
    String tenantId

    @MappedProperty(value = 'event_id', definition = 'VARCHAR(96)')
    String eventId

    @MappedProperty('consumed_at')
    Instant consumedAt = Instant.now()

    EventConsumeRecord() {}

    EventConsumeRecord(String pk, String tenantId, String eventId) {
        this.pk = pk
        this.tenantId = tenantId
        this.eventId = eventId
        this.consumedAt = Instant.now()
    }

    static String keyOf(String tenantId, String eventId) {
        "IDEM#${tenantId}#evt#${eventId}"
    }
}
