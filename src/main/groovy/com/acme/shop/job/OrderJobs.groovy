package com.acme.shop.job

import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/** 超时未支付订单清理。生产多租户量大时改为 EventBridge Scheduler 按租户分片触发。 */
@CompileStatic
@Singleton
class OrderJobs {

    private static final log = LoggerFactory.getLogger(OrderJobs)

    private final TenantContext tenantContext

    OrderJobs(TenantContext tenantContext) {
        this.tenantContext = tenantContext
    }

    /**
     * v3.1 起本类<b>不再</b>做库存释放 —— 那是 OrderService.cancelExpiredOrders 的老职责，
     * 它在 v3 里只打了一行 warn 日志就跳过（因为 order_item 没记 bucket，无从释放）。
     * 现在收敛逻辑统一由 {@link com.acme.shop.service.OrderReconciliationJob} 承担：
     * 它读 stock_reservation 拿到精确桶号，并用条件更新保证幂等。
     * 这里只保留一个轻量的租户上下文巡检占位，避免定时任务整体消失导致运维误判。
     */
    @Scheduled(fixedDelay = '5m')
    void heartbeat() {
        log.debug('order jobs alive (inventory reconciliation delegated to OrderReconciliationJob)')
    }
}
