package com.acme.shop.service

import com.acme.shop.domain.StockReservation
import com.acme.shop.repo.StockReservationRepository
import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * 预留记录的批量终结操作（v3.2 从 OrderService 抽出）。
 *
 * <p>抽出原因：PaymentService 支付成功时也要「把该订单的 RESERVED 全部转 COMMITTED」，
 * 而它不能反向依赖 OrderService（OrderService 已依赖支付域，反向依赖成环）。
 *
 * <p>返回值是<b>实际成功条数</b>；调用方据 0 判定「已被别人处理」并走告警分支 ——
 * 幂等优先于严格。
 */
@CompileStatic
@Singleton
class StockReservationSupport {

    private static final log = LoggerFactory.getLogger(StockReservationSupport)

    private final StockReservationRepository reservations

    StockReservationSupport(StockReservationRepository reservations) { this.reservations = reservations }

    /** 支付成功：RESERVED → COMMITTED，之后对账不再释放这批库存。 */
    int commitByOrder(String tenantId, Long orderId) {
        int n = 0
        for (def r : reservations.findByTenantIdAndOrderId(tenantId, orderId)) {
            if (r.status == StockReservation.Status.RESERVED) n += reservations.markCommitted(r.id)
        }
        n
    }

    /** 取消/过期：RESERVED → RELEASED 并逐条回补库存。靠 markReleased 条件更新保证只回补一次。 */
    int releaseByOrder(String tenantId, Long orderId, InventoryService inventory, String source) {
        int n = 0
        for (def r : reservations.findReleasableByOrder(orderId)) {
            if (reservations.markReleased(r.id) == 1) {
                inventory.release(tenantId, r.productId, r.bucketIndex, r.qty)
                n++
            }
        }
        if (n > 0) log.warn('released {} reservations orderId={} source={}', n, orderId, source)
        n
    }

    /** 退款成功：COMMITTED → RELEASED 并回补库存，靠 markCommittedReleased 保证只回补一次。 */
    int restockByOrder(String tenantId, Long orderId, InventoryService inventory, String source) {
        int n = 0
        for (def r : reservations.findCommittedByOrder(tenantId, orderId)) {
            if (reservations.markCommittedReleased(r.id) == 1) {
                inventory.release(tenantId, r.productId, r.bucketIndex, r.qty)
                n++
            }
        }
        if (n > 0) log.warn('restocked {} reservations orderId={} source={}', n, orderId, source)
        n
    }
}
