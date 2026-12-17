package com.acme.shop

import com.acme.shop.event.EventMessageConsumer
import com.acme.shop.event.SqsEventConsumer
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest
import software.amazon.awssdk.services.sqs.model.Message
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse
import spock.lang.Specification

/**
 * SQS 消费者 ack/重试语义测试（不依赖真实 AWS）：
 * 处理成功才删除消息；处理失败保留消息等待重投/DLQ。
 */
class SqsEventConsumerSpec extends Specification {

    SqsClient sqs = Mock()
    EventMessageConsumer processor = Mock()
    SqsEventConsumer consumer = new SqsEventConsumer(sqs, processor, 'https://sqs.local/queue', 10, '20s')

    private static Message msg(String id, String receipt, String body = '{}') {
        Message.builder().messageId(id).receiptHandle(receipt).body(body).build()
    }

    def '处理成功才调用 deleteMessage ack，失败的消息保留给重投/DLQ'() {
        given:
        def ok = msg('m-ok', 'rh-ok', '{"detail-type":"order.placed","detail":{}}')
        def bad = msg('m-bad', 'rh-bad', 'broken')
        sqs.receiveMessage(_ as ReceiveMessageRequest) >> ReceiveMessageResponse.builder().messages([ok, bad]).build()

        when:
        int acked = consumer.poll()

        then:
        1 * processor.process('{"detail-type":"order.placed","detail":{}}', _) >> null
        1 * processor.process('broken', _) >> { throw new IllegalArgumentException('bad message') }
        1 * sqs.deleteMessage({ DeleteMessageRequest r -> r.receiptHandle() == 'rh-ok' })
        0 * sqs.deleteMessage({ DeleteMessageRequest r -> r.receiptHandle() == 'rh-bad' })
        acked == 1
    }

    def '长轮询失败时本轮返回 0 且不抛异常，等待下次调度'() {
        given:
        sqs.receiveMessage(_ as ReceiveMessageRequest) >> { throw new RuntimeException('network down') }

        expect:
        consumer.poll() == 0
    }

    def 'enabled 但缺少 queue-url 时启动即失败'() {
        when:
        new SqsEventConsumer(sqs, processor, '  ', 10, '20s')

        then:
        thrown(IllegalStateException)
    }

    def 'wait-time 解析并限制在 SQS 允许的 0~20 秒'() {
        expect:
        SqsEventConsumer.parseSeconds('20s') == 20
        SqsEventConsumer.parseSeconds('30s') == 20
        SqsEventConsumer.parseSeconds('bad') == 20
        SqsEventConsumer.parseSeconds('0s') == 0
    }
}
