package com.acme.shop.payment

import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Requires
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 支付侧两个兜底任务。
 *
 * <p>没有它们，一次回调丢失就意味着「用户付了钱、系统显示未支付」，只能人工处理。
 *
 * <h3>为什么必须分两个任务</h3>
 * <ul>
 *   <li>{@link #backfillStale} 处理<b>渠道侧已成功但通知没到</b>：主动查单把钱认领回来；</li>
 *   <li>{@link #closeExpired} 处理<b>渠道侧也没成功</b>：关单释放库存，让订单可被重新购买。</li>
 * </ul>
 * 顺序上先查单后关单，且查单窗口要比关单窗口更靠前 —— 否则会出现
 * 「刚关单，渠道才到账」的 PAID-BUT-ORDER-DEAD。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.payment.jobs.enabled', value = 'true', defaultValue = 'true')
class PaymentJobs {

    private static final log = LoggerFactory.getLogger(PaymentJobs)
    private static final int BATCH = 100

    private final PaymentRepository payments
    private final PaymentService paymentService
    private final ChannelRouter router
    private final TenantContext tenantContext
    private final int backfillDelaySeconds
    private final int backfillLookbackSeconds
    private final boolean closeEnabled
    private final boolean dryRun

    PaymentJobs(PaymentRepository payments,
                PaymentService paymentService,
                ChannelRouter router,
                TenantContext tenantContext,
                @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.payment.backfill.delay', defaultValue = '30s') String delay,
                @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.payment.backfill.lookback', defaultValue = '10m') String lookback,
                @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.payment.close-expired.enabled', defaultValue = 'true') boolean closeEnabled,
                @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.payment.close-expired.dry-run', defaultValue = 'false') boolean dryRun) {
        this.payments = payments
        this.paymentService = paymentService
        this.router = router
        this.tenantContext = tenantContext
        this.backfillDelaySeconds = (int) com.acme.shop.service.OrderService.parseSeconds(delay, 30L)
        this.backfillLookbackSeconds = (int) com.acme.shop.service.OrderService.parseSeconds(lookback, 600L)
        this.closeEnabled = closeEnabled
        this.dryRun = dryRun
    }

    /** 查单兜底：只查「创建后超过 delay、但还没到过期时间」的单，避免与关单任务打架。 */
    @Scheduled(fixedDelay = '${shop.payment.backfill.interval:30s}', initialDelay = '20s')
    void backfillStale() {
        def now = Instant.now()
        def staleBefore = now.minusSeconds(backfillDelaySeconds)
        def notBefore = now.minusSeconds(backfillLookbackSeconds)
        def rows = payments.findStalePending(staleBefore, BATCH)
                .findAll { it.channelTradeNo && !Payment.isChargeClaim(it.channelTradeNo) &&
                        it.expiresAt && it.expiresAt.isAfter(now) && it.createdAt?.isAfter(notBefore) }
        if (rows.isEmpty()) return

        log.info('backfill scanning {} stale payments', rows.size())
        int paid = 0, failed = 0, pending = 0
        rows.each { p ->
            try {
                def outcome = tenantContext.runAs(p.tenantId) { paymentService.backfill(p.tenantId, p.payNo) }
                switch (outcome) {
                    case PaymentService.CallbackOutcome.PAID: paid++; break
                    case PaymentService.CallbackOutcome.FAILED: failed++; break
                    case PaymentService.CallbackOutcome.ORDER_DEAD_NEEDS_REFUND:
                        log.error('BACKFILL FOUND DEAD-ORDER PAYMENT payNo={} orderNo={} → 立即退款', p.payNo, p.orderNo)
                        break
                    default: pending++
                }
            } catch (Exception e) {
                // 单条失败不能中断整批，留给下一轮
                log.warn('backfill failed payNo={}: {}', p.payNo, e.message)
            }
        }
        if (paid + failed > 0) {
            log.warn('backfill result: recoveredPaid={} failed={} stillPending={}', paid, failed, pending)
        }
    }

    /** 关单：过期的 PENDING 支付单。先关渠道预占，再由订单对账释放库存。 */
    @Scheduled(fixedDelay = '${shop.payment.close-expired.interval:60s}', initialDelay = '45s')
    void closeExpired() {
        if (!closeEnabled) return
        def rows = payments.findExpiredPending(Instant.now(), BATCH)
        if (rows.isEmpty()) return

        log.warn('found {} expired pending payments (dryRun={})', rows.size(), dryRun)
        if (dryRun) return          // 上线前先观察命中量，确认不会误杀在途支付

        rows.each { p ->
            try {
                tenantContext.runAs(p.tenantId) {
                    paymentService.close(p.tenantId, p.payNo, 'EXPIRED')
                }
            } catch (Exception e) {
                log.warn('close expired failed payNo={}: {}', p.payNo, e.message)
            }
        }
    }
}
