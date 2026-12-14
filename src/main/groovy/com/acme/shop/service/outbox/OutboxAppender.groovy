package com.acme.shop.service.outbox

import com.acme.shop.domain.OutboxEvent
import com.acme.shop.event.DomainEvent
import com.acme.shop.event.EventTypeRegistry
import com.acme.shop.repo.OutboxRepository
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton

/**
 * 业务侧唯一的「发事件」入口（修复项 2 的一半）。
 *
 * <p>必须在调用方的<b>数据库事务内</b>调用 —— 订单状态 UPDATE 与 outbox INSERT 同生共死：
 * 事务回滚则事件一起消失，事务提交则事件一定在表里，relay 迟早会投出去。
 * 这就把「跨库/跨服务的一致性」降级成了「本地事务一致性」。
 *
 * <p>注意：这里<b>不做任何网络调用</b>，正常情况耗时是微秒级，不会拖长事务。
 */
@CompileStatic
@Singleton
class OutboxAppender {

    private final OutboxRepository outbox
    private final EventTypeRegistry registry

    OutboxAppender(OutboxRepository outbox, EventTypeRegistry registry) {
        this.outbox = outbox
        this.registry = registry
    }

    /**
     * @param aggregateType 聚合根类型，如 ORDER
     * @param aggregateId   聚合根 ID（订单主键，便于按 ID 排查）
     * @param event         已构造好的域事件，tenantId 必须已填充
     * @return 落库的 outbox 主键
     */
    @Timed('outbox.append')
    Long append(String aggregateType, String aggregateId, DomainEvent event) {
        def payload = registry.toJson(event)
        def row = outbox.save(new OutboxEvent(
                event.tenantId(), aggregateType, String.valueOf(aggregateId), event.type(), payload))
        row.id
    }

    /** 聚合根主键是 Long 时的便捷重载（订单/支付单主键均为 Long）。 */
    Long append(String aggregateType, Long aggregateId, DomainEvent event) {
        append(aggregateType, String.valueOf(aggregateId), event)
    }

    /** 批量追加：一次下单最多产生 1~2 条事件，批量省往返。 */
    List<Long> appendAll(String aggregateType, String aggregateId, List<DomainEvent> events) {
        events.collect { append(aggregateType, aggregateId, it) }
    }

    /** 测试/运维辅助：读取某聚合的全部事件，断言事件顺序与类型。
     *  走 Repository 索引查询，不再全表 findAll + 闭包过滤。
     *
     *  @param tenantId      租户隔离（null 则不按租户过滤）
     *  @param aggregateType 聚合根类型，如 ORDER / PAYMENT
     *  @param aggregateId   聚合根 ID（字符串）
     */
    List<OutboxEvent> listByAggregate(@Nullable String tenantId, String aggregateType, String aggregateId) {
        outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc(aggregateType, aggregateId, tenantId)
    }
}
