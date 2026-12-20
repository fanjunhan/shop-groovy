package com.acme.shop.payment

import com.acme.shop.service.OrderService
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 退款补偿任务：收敛卡在 PENDING 的退款单。
 *
 * <p>退款主流程在事务 A 已提交订单 REFUNDING 与 PENDING 退款单，随后事务外调用渠道；
 * 若渠道已成功但事务 B 失败或进程在两步之间崩溃，退款单会永久停在 PENDING、
 * 订单停在 REFUNDING。本任务扫描创建时间早于宽限期的 PENDING 退款单，
 * 用同一 refundNo 幂等重试渠道退款（渠道契约要求按 refundNo 幂等），复用
 * {@link RefundService} 的事务 B 逻辑完成退款单/订单/库存/台账/事件收尾。
 *
 * <p>多实例并发执行安全：退款单状态推进与库存回补均使用条件 UPDATE，
 * 同一退款单只会被真正收尾一次。
 */
@CompileStatic
@Singleton
@Requires(property = 'shop.refund.recovery.enabled', value = 'true', defaultValue = 'true')
class RefundReconciliationJob {

    private static final log = LoggerFactory.getLogger(RefundReconciliationJob)

    private final RefundService refundService
    private final int graceSeconds
    private final int batchSize

    RefundReconciliationJob(RefundService refundService,
                           @Nullable @Property(name = 'shop.refund.recovery.grace-seconds', defaultValue = '120') Integer graceSeconds,
                           @Nullable @Property(name = 'shop.refund.recovery.batch-size', defaultValue = '100') Integer batchSize) {
        this.refundService = refundService
        this.graceSeconds = Math.max(0, graceSeconds ?: 120)
        this.batchSize = Math.max(1, batchSize ?: 100)
    }

    /** 定时器入口：单独包装，避免 @Scheduled 代理吞掉 recover() 的返回值。 */
    @Scheduled(fixedDelay = '${shop.refund.recovery.interval:60s}', initialDelay = '40s')
    void run() { recover() }

    /** 按配置的宽限期扫描并收敛 PENDING 退款单，返回本次离开 PENDING 的条数。 */
    int recover() {
        recoverBefore(Instant.now().minusSeconds(graceSeconds))
    }

    /** 指定截止时间做一次收敛（便于运维手动触发与测试）。 */
    int recoverBefore(Instant cutoff) {
        int n = refundService.recoverPending(cutoff, batchSize)
        if (n > 0) log.warn('refund recovery settled {} refund(s), cutoff={}', n, cutoff)
        n
    }
}
