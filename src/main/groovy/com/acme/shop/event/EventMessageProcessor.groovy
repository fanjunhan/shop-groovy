package com.acme.shop.event

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * SQS 消息体解析 + 分发。
 *
 * <p>支持两种消息格式：
 * <ul>
 *   <li>EventBridge 标准 envelope：{@code {"detail-type":"order.placed","detail":{...}}}</li>
 *   <li>直投 JSON：消息体本身就是事件 JSON，事件类型来自 SQS 消息属性 {@code eventType}
 *       或消息体内的 {@code type}/{@code eventType} 字段</li>
 * </ul>
 *
 * <p>解析失败或找不到处理器时抛异常，调用方（SQS 消费者）不删除消息，
 * 由队列的 visibility timeout 重投，超过 maxReceiveCount 后进入 DLQ，避免静默丢消息。
 */
@CompileStatic
@Singleton
class EventMessageProcessor implements EventMessageConsumer {

    private static final Logger LOG = LoggerFactory.getLogger(EventMessageProcessor)

    private final EventTypeRegistry registry
    private final EventDispatcher dispatcher
    private final JsonSlurper jsonSlurper = new JsonSlurper()

    EventMessageProcessor(EventTypeRegistry registry, EventDispatcher dispatcher) {
        this.registry = registry
        this.dispatcher = dispatcher
    }

    /**
     * 解析并分发一条消息。
     *
     * @param body                 SQS 消息体
     * @param eventTypeAttribute   可选的 SQS 消息属性 eventType（直投 JSON 时使用）
     * @return 解析出的事件
     */
    DomainEvent process(String body, @Nullable String eventTypeAttribute = null) {
        Parsed parsed = resolve(body, eventTypeAttribute)
        DomainEvent event = registry.fromJson(parsed.type, parsed.payloadJson)
        if (event == null) {
            throw new IllegalArgumentException("无法解析事件 type=${parsed.type}")
        }
        boolean dispatched = dispatcher.dispatch(event)
        if (!dispatched) {
            throw new IllegalArgumentException("没有事件处理器 type=${event.type()}")
        }
        LOG.debug('processed event type={} eventId={} tenant={}', event.type(), event.eventId(), event.tenantId())
        event
    }

    private Parsed resolve(String body, @Nullable String eventTypeAttribute) {
        if (body == null || body.trim().isEmpty()) {
            throw new IllegalArgumentException('消息体为空')
        }
        Object parsed
        try {
            parsed = jsonSlurper.parseText(body)
        } catch (Exception e) {
            throw new IllegalArgumentException("消息体不是合法 JSON: ${e.message}")
        }
        if (!(parsed instanceof Map)) {
            throw new IllegalArgumentException('消息体必须是 JSON 对象')
        }
        Map root = (Map) parsed

        // 1. EventBridge envelope：detail-type + detail
        Object detailType = root.get('detail-type')
        if (detailType != null) {
            Object detail = root.get('detail')
            if (detail == null) {
                throw new IllegalArgumentException('EventBridge 消息缺少 detail')
            }
            String payloadJson = (detail instanceof String) ? (String) detail : JsonOutput.toJson(detail)
            return new Parsed(String.valueOf(detailType), payloadJson)
        }

        // 2. 直投 JSON：类型来自消息属性或消息体字段
        Object type = root.get('eventType') ?: root.get('type') ?: eventTypeAttribute
        if (type == null) {
            throw new IllegalArgumentException('缺少 detail-type 或 eventType')
        }
        String payloadJson
        if (root.containsKey('eventType') || root.containsKey('type')) {
            // 去掉信封字段，避免反序列化未知属性
            Map copy = new LinkedHashMap(root)
            copy.remove('eventType')
            copy.remove('type')
            payloadJson = JsonOutput.toJson(copy)
        } else {
            payloadJson = body
        }
        return new Parsed(String.valueOf(type), payloadJson)
    }

    private static final class Parsed {
        final String type
        final String payloadJson

        Parsed(String type, String payloadJson) {
            this.type = type
            this.payloadJson = payloadJson
        }
    }
}
