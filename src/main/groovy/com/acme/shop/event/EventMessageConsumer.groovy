package com.acme.shop.event

import io.micronaut.core.annotation.Nullable

/**
 * 事件消息消费契约：SQS 适配层只依赖本接口，解析/分发由 EventMessageProcessor 实现，
 * 便于测试时替换为 mock。
 */
interface EventMessageConsumer {

    /**
     * 消费一条原始消息体。
     *
     * @param body               原始消息体
     * @param eventTypeAttribute 可选的事件类型消息属性
     * @return 解析出的事件
     */
    DomainEvent process(String body, @Nullable String eventTypeAttribute)
}
