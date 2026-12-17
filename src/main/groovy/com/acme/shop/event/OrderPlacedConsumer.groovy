package com.acme.shop.event

import com.acme.shop.observability.ObservabilitySupport
import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * order.placed 消费者（示例：履约/邮件 fanout 之一）。
 *
 * <p>通过 {@link EventIdempotencyStore} 按事件 ID 去重，保证 at-least-once 投递下的精确一次处理：
 * 首次消费执行并返回 true；重复消息跳过并返回 false，由消费端直接 ack，不进入 DLQ。
 */
@CompileStatic
@Singleton
class OrderPlacedConsumer implements DomainEventHandler {

    private static final Logger LOG = LoggerFactory.getLogger(OrderPlacedConsumer)

    private final EventIdempotencyStore dedup
    private final ObservabilitySupport metrics

    OrderPlacedConsumer(EventIdempotencyStore dedup, ObservabilitySupport metrics) {
        this.dedup = dedup
        this.metrics = metrics
    }

    @Override
    String eventType() { 'order.placed' }

    @Override
    boolean handle(DomainEvent event) {
        if (!(event instanceof OrderPlaced)) {
            throw new IllegalArgumentException("OrderPlacedConsumer 不支持事件类型: ${event?.type()}")
        }
        OrderPlaced e = (OrderPlaced) event
        if (!dedup.claim(e.tenantId, e.eventId)) {
            LOG.info('duplicate order.placed skipped eventId={} order={} tenant={}', e.eventId, e.orderNo, e.tenantId)
            metrics.eventConsumed('DUPLICATE')
            return false
        }
        LOG.info('consumed order.placed eventId={} order={} tenant={} customer={} totalCents={}',
                e.eventId, e.orderNo, e.tenantId, e.customerId, e.totalCents)
        metrics.eventConsumed('HANDLED')
        true
    }
}
