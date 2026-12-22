package com.acme.shop.carrier

import groovy.transform.CompileStatic
import jakarta.inject.Singleton

import java.time.Instant

/**
 * Mock 承运商：本地/测试用，不联网。
 *
 * <p>固定返回 3-4 条轨迹，覆盖从「已揽收」到「派送中」的典型链路，
 * 用于验证 CarrierTrackingSyncJob 的去重与自动追加逻辑。
 */
@CompileStatic
@Singleton
class MockCarrier implements TrackingCarrier {

    @Override String name() { 'MOCK' }

    @Override
    List<CarrierTracking> query(String tenantId, String trackingNo) {
        long now = System.currentTimeMillis()
        [
                new CarrierTracking(id: 'MOCK-EVT-1', description: '已揽收', location: '上海市浦东新区',
                        occurredAtEpochMilli: now - 86_400_000L * 2),
                new CarrierTracking(id: 'MOCK-EVT-2', description: '已到达上海转运中心',
                        occurredAtEpochMilli: now - 86_400_000L),
                new CarrierTracking(id: 'MOCK-EVT-3', description: '已发出', location: '上海转运中心',
                        occurredAtEpochMilli: now - 3600_000L * 12),
                new CarrierTracking(id: 'MOCK-EVT-4', description: '派送中', location: '北京市朝阳区',
                        occurredAtEpochMilli: now - 3600_000L * 2)
        ]
    }
}
