package com.acme.shop.event

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest
import software.amazon.awssdk.services.sqs.model.Message
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest

/**
 * SQS 事件消费入口：长轮询队列 → 解析/分发 → 成功 ack（删除消息）。
 *
 * <p>失败处理约定：
 * <ul>
 *   <li>处理成功或重复消息：删除消息 ack；</li>
 *   <li>解析失败 / 无处理器 / 处理器抛异常：<b>不删除</b>消息，等 visibility timeout 到期重投，
 *       由 SQS 队列的 redrive policy 在超过 maxReceiveCount 后自动转入 DLQ。</li>
 * </ul>
 *
 * <p>仅在 shop.events.sqs.enabled=true 且容器中存在 SqsClient 时注册；
 * 默认本地/测试不启用，AWS 环境由 application-aws.yml 开启并强制要求 queue-url。
 */
@CompileStatic
@Singleton
@Requires(beans = SqsClient)
@Requires(property = 'shop.events.sqs.enabled', value = 'true')
class SqsEventConsumer {

    private static final Logger LOG = LoggerFactory.getLogger(SqsEventConsumer)

    private final SqsClient sqs
    private final EventMessageConsumer processor
    private final String queueUrl
    private final int maxMessages
    private final int waitTimeSeconds

    SqsEventConsumer(SqsClient sqs,
                     EventMessageConsumer processor,
                     @Property(name = 'shop.events.sqs.queue-url') String queueUrl,
                     @Nullable @Property(name = 'shop.events.sqs.max-messages', defaultValue = '10') Integer maxMessages,
                     @Nullable @Property(name = 'shop.events.sqs.wait-time', defaultValue = '20s') String waitTime) {
        if (!queueUrl || queueUrl.trim().isEmpty()) {
            throw new IllegalStateException('shop.events.sqs.enabled=true 时必须配置 shop.events.sqs.queue-url')
        }
        this.sqs = sqs
        this.processor = processor
        this.queueUrl = queueUrl.trim()
        this.maxMessages = Math.min(10, Math.max(1, maxMessages ?: 10))
        this.waitTimeSeconds = Math.min(20, Math.max(0, parseSeconds(waitTime)))
    }

    /** 主循环。fixedDelay 避免慢轮堆积；长轮询等待时间由 wait-time 控制。 */
    @Scheduled(fixedDelay = '${shop.events.sqs.poll-interval:1s}', initialDelay = '5s')
    int poll() {
        ReceiveMessageRequest request = ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(maxMessages)
                .waitTimeSeconds(waitTimeSeconds)
                .messageSystemAttributeNamesWithStrings(['ApproximateReceiveCount'])
                .messageAttributeNames(['All'])
                .build()

        List<Message> messages
        try {
            messages = sqs.receiveMessage(request).messages() ?: []
        } catch (Exception e) {
            LOG.warn('SQS receiveMessage failed queue={}: {}', queueUrl, e.message)
            return 0
        }

        int acked = 0
        for (Message msg : messages) {
            try {
                String typeAttr = msg.hasMessageAttributes()
                        ? msg.messageAttributes()?.get('eventType')?.stringValue()
                        : null
                processor.process(msg.body(), typeAttr)
                sqs.deleteMessage(DeleteMessageRequest.builder()
                        .queueUrl(queueUrl)
                        .receiptHandle(msg.receiptHandle())
                        .build())
                acked++
            } catch (Exception e) {
                String receiveCount = msg.hasAttributes()
                        ? msg.attributesAsStrings()?.get('ApproximateReceiveCount')
                        : null
                // 不删除消息：visibility timeout 到期后重投，超过 maxReceiveCount 由队列 redrive 进 DLQ
                LOG.error('SQS consume failed messageId={} receiveCount={} left for retry/DLQ: {}',
                        msg.messageId(), receiveCount ?: 'unknown', e.message)
            }
        }
        acked
    }

    static int parseSeconds(@Nullable String v) {
        if (!v) return 20
        def m = v =~ /^\s*(\d+)\s*(s|sec|m|min)?\s*$/
        if (!m.matches()) return 20
        long n = m.group(1).toLong()
        switch (m.group(2)) {
            case 'm': case 'min': return (int) Math.min(n * 60, 20)
            default: return (int) Math.min(n, 20)
        }
    }
}
