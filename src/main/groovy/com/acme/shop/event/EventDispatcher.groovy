package com.acme.shop.event

import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * 进程内事件分发器：按 event.type() 路由到已注册的 DomainEventHandler。
 *
 * <p>消费者入口（SqsEventConsumer）与测试共用本类，保证路由、异常传播语义一致。
 */
@CompileStatic
@Singleton
class EventDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(EventDispatcher)

    private final Map<String, List<DomainEventHandler>> handlers

    EventDispatcher(List<DomainEventHandler> handlers) {
        Map<String, List<DomainEventHandler>> grouped = [:]
        handlers.each { DomainEventHandler h ->
            grouped.computeIfAbsent(h.eventType()) { [] }.add(h)
        }
        this.handlers = grouped
    }

    /**
     * @return true 表示存在处理器并完成调用；false 表示没有处理器
     */
    boolean dispatch(DomainEvent event) {
        def list = handlers.get(event.type())
        if (list == null || list.isEmpty()) {
            LOG.warn('no handler for event type={} eventId={}', event.type(), event.eventId())
            return false
        }
        list.each { DomainEventHandler h -> h.handle(event) }
        true
    }

    boolean hasHandler(String eventType) {
        handlers.containsKey(eventType)
    }

    Set<String> supportedTypes() {
        Collections.unmodifiableSet(handlers.keySet())
    }
}
