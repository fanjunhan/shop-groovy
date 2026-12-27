package com.acme.shop.carrier

import com.acme.shop.domain.Order
import com.acme.shop.repo.OrderRepository
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * 承运商物流轨迹自动同步任务（v4.8）：
 * 遍历所有有活跃物流订单的租户，取 FULFILLED/COMPLETED 且配置了承运商的订单，
 * 按 carrier + trackingNo 拉取轨迹追加到本地。
 *
 * <p>多实例并发安全：订单查询用 LIMIT 扫描，每条轨迹按 carrierEventId 去重，
 * 同一事件只会被存一次；网络调用独立于数据库事务，单承运商失败不影响其他。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.carrier.tracking.sync.enabled', value = 'true', defaultValue = 'true')
class CarrierTrackingSyncJob {

    private static final log = LoggerFactory.getLogger(CarrierTrackingSyncJob)

    private final OrderRepository orders
    private final CarrierTrackingService trackingService
    private final TenantContext tenantContext
    private final int orderBatchSize
    private final int tenantBatchSize
    private final int maxPages
    private final boolean dryRun

    CarrierTrackingSyncJob(OrderRepository orders,
                           CarrierTrackingService trackingService,
                           TenantContext tenantContext,
                           @Nullable @Property(name = 'shop.carrier.tracking.sync.batch-size', defaultValue = '50') Integer batch,
                           @Nullable @Property(name = 'shop.carrier.tracking.sync.tenant-batch', defaultValue = '20') Integer tenantBatch,
                           @Nullable @Property(name = 'shop.carrier.tracking.sync.max-pages', defaultValue = '20') Integer maxPages,
                           @Nullable @Property(name = 'shop.carrier.tracking.sync.dry-run', defaultValue = 'false') Boolean dryRun) {
        this.orders = orders
        this.trackingService = trackingService
        this.tenantContext = tenantContext
        this.orderBatchSize = Math.max(1, batch ?: 50)
        this.tenantBatchSize = Math.max(1, tenantBatch ?: 20)
        this.maxPages = Math.max(1, maxPages ?: 20)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    @Scheduled(fixedDelay = '${shop.carrier.tracking.sync.interval:10m}', initialDelay = '2m')
    void run() { syncAll() }

    /** 遍历所有活跃租户，批量同步各自的物流轨迹。 */
    int syncAll() {
        List<String> tenants = orders.findTenantsWithActiveTracking(tenantBatchSize)
        if (tenants.isEmpty()) {
            log.debug('carrier tracking sync: no active tenants')
            return 0
        }
        int totalAdded = 0
        for (def tenantId : tenants) {
            totalAdded += syncTenant(tenantId)
        }
        totalAdded
    }

    /** 指定租户执行一次同步（游标翻页，避免固定取前 N 条导致后续订单长期饥饿）。 */
    int syncTenant(String tenantId) {
        int added = 0
        int scanned = 0
        long cursor = 0L
        for (int page = 0; page < maxPages; page++) {
            List<Order> orders = tenantContext.runAs(tenantId) {
                orders.findActiveForCarrierSyncAfter(tenantId, cursor, orderBatchSize)
            }
            if (orders.isEmpty()) break
            for (def o : orders) {
                cursor = Math.max(cursor, o.id)
                scanned++
                try {
                    if (dryRun) {
                        log.warn('[dry-run] would sync carrier tracking tenant={} orderNo={} carrier={} trackingNo={}',
                                tenantId, o.orderNo, o.carrier, o.trackingNo)
                        continue
                    }
                    tenantContext.runAs(tenantId) {
                        added += trackingService.sync(tenantId, o.orderNo, o.carrier, o.trackingNo)
                    }
                } catch (Exception e) {
                    log.error('carrier sync failed tenant={} orderNo={} carrier={}: {}',
                            tenantId, o.orderNo, o.carrier, e.message, e)
                }
            }
            if (orders.size() < orderBatchSize) break
        }
        if (added > 0) log.info('carrier tracking synced tenant={} orders={} added={}', tenantId, scanned, added)
        added
    }
}
