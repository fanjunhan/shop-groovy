package com.acme.shop.event

import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 默认（本地/测试）事件总线：仅把事件留在内存里供断言，<b>不做任何外部投递</b>。
 *
 * <p>修复项 2 之后，生产投递不再走 DomainEventBus 直发：OrderService 只写 outbox 表，
 * 由 OutboxRelay 统一投递。因此这里不再需要 EventBridgePublisher 去 @Replaces 它 ——
 * 那个实现已在 v3.1 移除，避免「直发 + outbox」双通道导致下游收到两次事件。
 * 保留本类只是为了存量测试与本地联调能继续注入 DomainEventBus 并断言 published()。
 */
@CompileStatic
@Singleton
@Replaces(DomainEventBus)
@Requires(missingBeans = DomainEventBus)
class DefaultDomainEventBus implements DomainEventBus {

    private final List<DomainEvent> events = new CopyOnWriteArrayList<>()

    @Override
    void publish(DomainEvent event) {
        events << event
    }

    @Override
    List<DomainEvent> published() { Collections.unmodifiableList(new ArrayList<>(events)) }

    /** 测试辅助：清空已记录事件。 */
    void reset() { events.clear() }
}
