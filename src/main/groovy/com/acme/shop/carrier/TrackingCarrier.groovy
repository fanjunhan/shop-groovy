package com.acme.shop.carrier

import groovy.transform.CompileStatic

/**
 * 承运商 SPI（v4.8）。新增承运商只需实现本接口并注册为 Bean（@Named('SF') / @Named('YTO')）。
 *
 * <p>实现要求：
 * <ol>
 *   <li>{@link #name} 返回大写标识，与 shop_order.carrier 列一致；</li>
 *   <li>{@link #query} 必须可重入：同一 trackingNo 多次调用返回相同结果，不产生副作用；</li>
 *   <li>网络调用必须在查询方法内独立执行，不得占用数据库事务。</li>
 * </ol>
 */
@CompileStatic
interface TrackingCarrier {

    /** 承运商标识，大写，与 shop_order.carrier 列一致 */
    String name()

    /**
     * 查询指定物流单号的轨迹列表。
     *
     * @param tenantId 租户标识（用于链路追踪）
     * @param trackingNo 物流单号
     * @return 承运商返回的轨迹条目列表，按 occurredAtEpochMilli 升序
     */
    List<CarrierTracking> query(String tenantId, String trackingNo)
}
