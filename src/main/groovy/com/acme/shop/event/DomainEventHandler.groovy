package com.acme.shop.event

/**
 * 事件消费者处理器。一个处理器只声明自己消费的事件类型。
 * 由 EventDispatcher 按 event.type() 路由，SQS 消费入口和本地测试共用同一套分发逻辑。
 */
interface DomainEventHandler {

    /** 声明消费的事件类型，例如 order.placed */
    String eventType()

    /**
     * 处理一条事件。重复事件应返回 false 表示跳过；业务异常向上抛出，由消费端决定重试/DLQ。
     *
     * @return true 表示本次实际处理；false 表示重复/跳过
     */
    boolean handle(DomainEvent event)
}
