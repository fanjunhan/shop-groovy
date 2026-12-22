package com.acme.shop.carrier

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

/**
 * 承运商物流轨迹条目（Carrier SPI 返回的原始结构）。
 *
 * <p>id 是承运商侧事件唯一标识，用于与本地 order_tracking_event.carrier_event_id 去重。
 * 同一个 id 的轨迹事件无论被承运商推送多少次，本地只会存一条。
 */
@CompileStatic
@Serdeable
class CarrierTracking {
    /** 承运商侧事件唯一ID（用于去重）。必填。 */
    String id
    /** 事件描述，如「到达上海转运中心」。必填。 */
    String description
    /** 位置，如「上海市浦东新区」。可选。 */
    @Nullable
    String location
    /** 发生时间（毫秒时间戳）。必填。 */
    Long occurredAtEpochMilli
}
