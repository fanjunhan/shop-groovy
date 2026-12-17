package com.acme.shop

import com.acme.shop.domain.EventConsumeRecord
import com.acme.shop.event.EventDispatcher
import com.acme.shop.event.EventMessageProcessor
import com.acme.shop.event.OrderPlaced
import com.acme.shop.event.OrderPlacedConsumer
import com.acme.shop.repo.EventConsumeRecordRepository
import groovy.json.JsonOutput
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

@MicronautTest(transactional = false)
class EventConsumerSpec extends Specification {

    @Inject EventMessageProcessor processor
    @Inject EventDispatcher dispatcher
    @Inject OrderPlacedConsumer orderPlacedConsumer
    @Inject EventConsumeRecordRepository consumeRecords

    def setup() {
        consumeRecords.deleteAll()
    }

    private static Map<String, Object> orderPlacedDetail(String eventId, String orderNo, String tenant = 'acme-corp') {
        [
                eventId   : eventId,
                tenantId  : tenant,
                occurredAt: '2026-12-17T01:00:00Z',
                orderNo   : orderNo,
                customerId: 'u-demo',
                totalCents: 19800L,
                currency  : 'CNY'
        ]
    }

    private static String envelope(String type, Map detail) {
        JsonOutput.toJson([
                'version'    : '0',
                'id'         : 'eb-' + UUID.randomUUID(),
                'detail-type': type,
                'source'     : 'com.acme.shop',
                'account'    : '123456789012',
                'time'       : '2026-12-17T01:00:00Z',
                'region'     : 'cn-north-1',
                'resources'  : [],
                'detail'     : detail
        ])
    }

    def 'EventBridge envelope 被解析为 OrderPlaced 并写入消费去重记录'() {
        given:
        String body = envelope('order.placed', orderPlacedDetail('evt-1', 'SO-1'))

        when:
        def event = processor.process(body)

        then:
        event instanceof OrderPlaced
        event.eventId() == 'evt-1'
        event.tenantId() == 'acme-corp'
        consumeRecords.count() == 1
        def record = consumeRecords.findById(EventConsumeRecord.keyOf('acme-corp', 'evt-1')).get()
        record.tenantId == 'acme-corp'
        record.eventId == 'evt-1'
    }

    def '重复投递同一事件只处理一次（幂等跳过并仍然返回成功）'() {
        given:
        String body = envelope('order.placed', orderPlacedDetail('evt-dup', 'SO-DUP'))

        when: '同一条消息被投递两次'
        def first = processor.process(body)
        def second = processor.process(body)

        then: '两次都正常返回，不抛异常（消费者应 ack）'
        first.eventId() == 'evt-dup'
        second.eventId() == 'evt-dup'
        consumeRecords.count() == 1
        orderPlacedConsumer.handle(first) == false
        consumeRecords.count() == 1
    }

    def '直投 JSON 配合 SQS eventType 消息属性也能消费'() {
        given:
        String body = JsonOutput.toJson(orderPlacedDetail('evt-direct', 'SO-DIRECT'))

        when:
        def event = processor.process(body, 'order.placed')

        then:
        event instanceof OrderPlaced
        event.orderNo == 'SO-DIRECT'
        consumeRecords.count() == 1
    }

    def '非法 JSON、缺少事件类型、未知类型都抛异常（不 ack → 重试/进 DLQ）'() {
        when:
        processor.process(body)

        then:
        thrown(IllegalArgumentException)

        where:
        body << [
                '{not-json',
                '',
                JsonOutput.toJson(['orderNo': 'SO-X']),
                envelope('unknown.event', ['eventId': 'e', 'tenantId': 'acme-corp']),
                envelope('order.cancelled', ['eventId': 'e', 'tenantId': 'acme-corp', 'orderNo': 'SO-X', 'customerId': 'c', 'reason': 'r'])
        ]
    }

    def '不同租户相同 eventId 互不影响（去重键包含租户隔离）'() {
        when:
        processor.process(envelope('order.placed', orderPlacedDetail('evt-shared', 'SO-A', 'tenant-a')))
        processor.process(envelope('order.placed', orderPlacedDetail('evt-shared', 'SO-B', 'tenant-b')))

        then:
        consumeRecords.count() == 2
    }

    def '事件分发器只声明已注册的 handler 类型'() {
        expect:
        dispatcher.hasHandler('order.placed')
        !dispatcher.hasHandler('payment.succeeded')
        dispatcher.supportedTypes().contains('order.placed')
    }
}
