package com.acme.shop.event

/**
 * 事件消费去重存储。
 *
 * <p>事件链路至少一次投递（EventBridge + SQS），下游必须按 eventId 去重。
 * 约定：同一租户下同一 eventId 只能抢占成功一次，先到者执行，后来者跳过并直接 ack。
 */
interface EventIdempotencyStore {

    /**
     * 抢占一个事件消费名额。
     *
     * @return true 表示首次消费，允许执行处理器；false 表示重复消息，应跳过并 ack
     */
    boolean claim(String tenantId, String eventId)
}
