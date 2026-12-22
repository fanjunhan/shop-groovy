package com.acme.shop.event

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.ObjectMapper
import jakarta.inject.Singleton

/**
 * 域事件出口契约。
 *
 * <p><b>v3.1 语义变更</b>：{@link #publish} 在生产环境<b>不再直接投递</b>到 EventBridge，
 * 仅作为本地记录/测试断言的旁路。真正的外发通道是 outbox 表 + OutboxRelay，
 * 业务代码请调用 {@link OutboxAppender#append} 替代。
 */
interface DomainEventBus {

    void publish(DomainEvent event)

    /** 已发布事件快照，仅本地实现有意义；生产实现返回空列表。 */
    List<DomainEvent> published()
}

/**
 * 事件类型注册表：把 eventType 字符串映射回具体类，供 outbox 重放与消费者反序列化使用。
 * 新增事件必须在此登记，否则 relay 无法序列化、消费者无法还原类型。
 */
@CompileStatic
@Singleton
class EventTypeRegistry {

    private final Map<String, Class<? extends DomainEvent>> types
    private final ObjectMapper objectMapper

    EventTypeRegistry(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper
        this.types = [:]
        register(OrderPlaced)
        register(OrderCancelled)
        register(OrderExpired)
        register(OrderFulfilled)
        register(OrderCompleted)
        register(ReturnRequested)
        register(ReturnApproved)
        register(ReturnRejected)
        register(ReturnReceived)
        register(ReturnRefunded)
        // v3.2 支付域事件：relay 序列化与消费者反序列化都依赖此处登记
        register(com.acme.shop.payment.PaymentCreated)
        register(com.acme.shop.payment.PaymentSucceeded)
        register(com.acme.shop.payment.PaymentFailed)
        register(com.acme.shop.payment.RefundSucceeded)
        register(com.acme.shop.payment.RefundFailed)
    }

    void register(Class<? extends DomainEvent> clazz) {
        def probe = clazz.getDeclaredConstructor().newInstance()
        types.put(probe.type(), clazz)
    }

    Class<? extends DomainEvent> resolve(String type) {
        types.get(type)
    }

    /** 序列化为 outbox payload。UncheckedIOException 统一转成业务异常，避免事务里抛出非受检 IO 错误。 */
    String toJson(DomainEvent event) {
        try {
            objectMapper.writeValueAsString(event)
        } catch (IOException e) {
            throw new ApiException.Conflict("事件序列化失败: ${event.type()}", 'EVENT_SERIALIZE_FAILED')
        }
    }

    @Nullable
    DomainEvent fromJson(String type, String json) {
        def clazz = resolve(type)
        if (clazz == null || json == null) return null
        try {
            (DomainEvent) objectMapper.readValue(json, clazz)
        } catch (IOException e) {
            return null
        }
    }
}
