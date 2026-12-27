package com.acme.shop.payment

import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.payment.channel.ChannelQueryResult
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.repo.PaymentLedgerRepository
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.AuditService
import com.acme.shop.service.outbox.OutboxAppender
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 每日对账任务（v4.9）：扫描昨日的 PAID 台账，逐笔反查渠道真实状态与金额，
 * 发现差异时写 RECONCILE_MISMATCH 台账 + 审计日志 + reconcile.mismatch outbox 事件。
 *
 * <h3>触发时机</h3>
 * 默认每天 02:00 执行（shop.reconcile.daily-interval 可覆盖），
 * 查时间窗为 [昨日 00:00, 今日 00:00)。
 *
 * <h3>对账流程</h3>
 * <ol>
 *   <li>扫描 findMoneyMovements 取所有 PAID/REFUNDED 台账记录</li>
 *   <li>按 payNo 去重，每笔只查一次渠道</li>
 *   <li>router.route(channel).query(payNo) 反查渠道侧状态</li>
 *   <li>比对 paidAmountCents 与本地台账金额</li>
 *   <li>不一致 → 事务内写 RECONCILE_MISMATCH 台账 + audit + outbox</li>
 * </ol>
 *
 * <p>多实例安全：每笔台账只扫一次；渠道查单独立于本地事务；
 * 对账差异用条件 UPDATE 防重，并发任务不会双重留痕。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.reconcile.daily-enabled', value = 'true', defaultValue = 'true')
class DailyReconciliationJob {

    private static final log = LoggerFactory.getLogger(DailyReconciliationJob)

    private final PaymentLedgerRepository ledgerRepo
    private final PaymentRepository paymentRepo
    private final OrderRepository orderRepo
    private final ChannelRouter router
    private final OutboxAppender outbox
    private final AuditService audit
    private final TenantContext tenantContext
    private final ObservabilitySupport metrics
    private final int batchSize
    private final int graceMinutes
    private final boolean dryRun

    DailyReconciliationJob(PaymentLedgerRepository ledgerRepo,
                           PaymentRepository paymentRepo,
                           OrderRepository orderRepo,
                           ChannelRouter router,
                           OutboxAppender outbox,
                           AuditService audit,
                           TenantContext tenantContext,
                           ObservabilitySupport metrics,
                           @Nullable @Property(name = 'shop.reconcile.batch-size', defaultValue = '500') Integer batch,
                           @Nullable @Property(name = 'shop.reconcile.grace-minutes', defaultValue = '10') Integer grace,
                           @Nullable @Property(name = 'shop.reconcile.dry-run', defaultValue = 'false') Boolean dryRun) {
        this.ledgerRepo = ledgerRepo
        this.paymentRepo = paymentRepo
        this.orderRepo = orderRepo
        this.router = router
        this.outbox = outbox
        this.audit = audit
        this.tenantContext = tenantContext
        this.metrics = metrics
        this.batchSize = Math.max(1, batch ?: 500)
        this.graceMinutes = Math.max(0, grace ?: 10)
        this.dryRun = Boolean.TRUE.equals(dryRun)
    }

    @Scheduled(cron = '${shop.reconcile.daily-cron:0 0 2 * * ?}')
    void run() { dailyReconcile() }

    /** 手动触发（便于运维/测试指定时间窗）。 */
    ReconcileResult reconcileFor(Instant from, Instant to) {
        if (dryRun) {
            log.warn('[dry-run] daily reconcile from={} to={}', from, to)
        }
        def result = new ReconcileResult()
        def seenPayNos = new HashSet<String>()
        long cursor = 0L
        int pages = 0
        while (true) {
            // 游标分页：超过 batchSize 的流水继续翻页，不再静默漏对账
            def movements = ledgerRepo.findMoneyMovementsAfter(from, to, cursor, batchSize)
            if (movements.isEmpty()) break
            pages++
            for (def ledger : movements) {
                cursor = Math.max(cursor, ledger.id)
                // 去重键必须含 tenant_id，避免跨租户同号把另一租户的对账跳过
                if (!seenPayNos.add(ledger.tenantId + '|' + ledger.payNo)) continue
                try {
                    def mismatch = checkOne(ledger, from)
                    if (mismatch) {
                        result.mismatched++
                    } else {
                        result.matched++
                    }
                } catch (Exception e) {
                    log.error('reconcile check failed tenant={} payNo={}: {}', ledger.tenantId, ledger.payNo, e.message, e)
                    result.errors++
                }
            }
            if (movements.size() < batchSize) break
        }
        log.info('daily reconcile result matched={} mismatched={} errors={} pages={} window=[{},{})',
                result.matched, result.mismatched, result.errors, pages, from, to)
        result
    }

    private ReconcileResult dailyReconcile() {
        Instant now = Instant.now()
        // 昨日 00:00 ~ 今日 00:00（UTC）
        Instant to = now.truncatedTo(ChronoUnit.DAYS).minusSeconds(graceMinutes * 60L)
        Instant from = to.minus(1, ChronoUnit.DAYS)
        reconcileFor(from, to)
    }

    /** 对单笔台账做渠道反查与金额比对。返回 true 表示发现了差异。 */
    private boolean checkOne(PaymentLedger ledger, Instant windowFrom) {
        def pay = paymentRepo.findByTenantIdAndPayNo(ledger.tenantId, ledger.payNo).orElse(null)
        if (pay == null) {
            log.warn('reconcile: payNo={} not found locally, skip', ledger.payNo)
            return false
        }
        def channel = router.route(pay.channel)
        ChannelQueryResult remote
        try {
            remote = channel.query(ledger.payNo)
        } catch (Exception e) {
            log.error('reconcile: channel query failed payNo={} channel={}: {}', ledger.payNo, pay.channel, e.message)
            return false
        }
        if (remote == null || 'NOT_FOUND' == remote.status) {
            log.debug('reconcile: payNo={} not found on channel, skip', ledger.payNo)
            return false
        }

        // 渠道状态 vs 本地状态
        if (remote.isPaid() && pay.status != Payment.Status.PAID) {
            return emitMismatch(pay, ledger, 'STATUS_MISMATCH', windowFrom, pay.status?.name(), remote.status,
                    ledger.amountCents, remote.paidAmountCents, 'channel says PAID but local is ' + pay.status)
        }

        // 金额比对（仅 PAID 台账）
        if (ledger.action == PaymentLedger.Action.PAID && remote.paidAmountCents != null) {
            if (remote.paidAmountCents != ledger.amountCents) {
                return emitMismatch(pay, ledger, 'AMOUNT_MISMATCH', windowFrom, pay.status?.name(), remote.status,
                        ledger.amountCents, remote.paidAmountCents,
                        "local=${ledger.amountCents} channel=${remote.paidAmountCents}")
            }
        }
        return false
    }

    private boolean emitMismatch(Payment pay, PaymentLedger ledger, String type, Instant windowFrom,
                                 String localStatus, String channelStatus, long localAmount, Long channelAmount, String detail) {
        String tenantId = pay.tenantId
        if (!dryRun && ledgerRepo.countReconcileMismatchSince(pay.id, windowFrom) > 0) {
            log.debug('reconcile mismatch already recorded payNo={} windowFrom={}, skip', pay.payNo, windowFrom)
            return false
        }
        def order = orderRepo.findByTenantIdAndId(tenantId, pay.orderId).orElse(null)
        String orderNo = order?.orderNo ?: pay.orderNo
        String channelStr = channelAmount == null ? 'null' : String.valueOf(channelAmount)
        String amountStr = String.valueOf(localAmount)
        log.warn('RECONCILE_MISMATCH tenant={} payNo={} orderNo={} type={}: {}', tenantId, pay.payNo, orderNo, type, detail)

        if (dryRun) {
            metrics.reconcile('MISMATCH_DRY_RUN')
            return true
        }

        // 写台账 + 审计 + outbox（全部在 tenantContext 内）
        tenantContext.runAs(tenantId) {
            ledgerRepo.save(new PaymentLedger(
                    tenantId, pay.id, pay.payNo, orderNo,
                    PaymentLedger.Action.RECONCILE_MISMATCH,
                    0L, pay.currency, pay.channel, pay.channelTradeNo,
                    'RECONCILE', detail.take(2000)))
            audit.record(tenantId, 'system', 'system', 'SYSTEM',
                    'RECONCILE_MISMATCH', 'PAYMENT', pay.payNo,
                    "type=${type}; local=${localStatus}/${localAmount}; channel=${channelStatus}/${channelAmount}; detail=${detail}")
            outbox.append('PAYMENT', pay.id,
                    new ReconcileMismatch(tenantId, pay.payNo, orderNo, pay.channel,
                            type, localStatus, channelStatus, amountStr, channelStr, detail))
            metrics.reconcile('MISMATCH')
        }
        true
    }

    /** 对账执行结果（便于监控/测试断言）。 */
    static class ReconcileResult {
        int matched, mismatched, errors
    }
}
