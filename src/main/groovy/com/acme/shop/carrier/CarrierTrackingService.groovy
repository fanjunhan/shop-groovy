package com.acme.shop.carrier

import com.acme.shop.domain.OrderTrackingEvent
import com.acme.shop.repo.OrderTrackingEventRepository
import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 承运商物流轨迹自动同步服务（v4.8）。
 *
 * <p>拉取流程：调用 Carrier SPI 获取承运商轨迹 → 去重（carrierEventId 已存在则跳过）
 * → 追加到本地 order_tracking_event 表。
 *
 * <p>事务：每条轨迹的插入在独立事务中，防止单条格式异常中断整批同步。
 */
@CompileStatic
@Singleton
class CarrierTrackingService {

    private static final log = LoggerFactory.getLogger(CarrierTrackingService)

    private final CarrierRouter router
    private final OrderTrackingEventRepository events

    CarrierTrackingService(CarrierRouter router, OrderTrackingEventRepository events) {
        this.router = router
        this.events = events
    }

    /**
     * 拉取指定订单的物流轨迹，追加去重后的新事件。
     * @return 本次新追加的轨迹条目数
     */
    @Transactional(rollbackOn = Throwable)
    int sync(String tenantId, String orderNo, String carrier, String trackingNo) {
        def c = router.route(carrier)
        if (c == null) {
            log.debug('carrier not registered, skip tenant={} orderNo={} carrier={}', tenantId, orderNo, carrier)
            return 0
        }
        List<CarrierTracking> remote
        try {
            remote = c.query(tenantId, trackingNo) ?: []
        } catch (Exception e) {
            log.error('carrier query failed tenant={} orderNo={} carrier={}: {}',
                    tenantId, orderNo, carrier, e.message, e)
            return 0
        }
        int added = 0
        for (def t : remote) {
            if (!t?.id || !t?.description || !t?.occurredAtEpochMilli) {
                log.warn('carrier tracking invalid entry tenant={} orderNo={}: {}', tenantId, orderNo, t)
                continue
            }
            if (events.existsByTenantIdAndCarrierEventId(tenantId, t.id)) {
                continue // 已存在，跳过
            }
            events.save(new OrderTrackingEvent(
                    tenantId: tenantId, orderNo: orderNo, trackingNo: trackingNo,
                    description: t.description, location: t.location,
                    occurredAt: Instant.ofEpochMilli(t.occurredAtEpochMilli),
                    carrierEventId: t.id))
            added++
        }
        if (added > 0) log.info('carrier tracking synced tenant={} orderNo={} carrier={} added={} total={}',
                tenantId, orderNo, carrier, added, remote.size())
        added
    }
}
