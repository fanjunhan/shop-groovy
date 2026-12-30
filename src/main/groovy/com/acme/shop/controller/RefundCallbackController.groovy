package com.acme.shop.controller

import com.acme.shop.error.ApiException
import com.acme.shop.error.JdbcErrorClassifier
import com.acme.shop.payment.Refund
import com.acme.shop.payment.RefundCallbackReceipt
import com.acme.shop.payment.RefundService
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.RefundCallbackResult
import com.acme.shop.payment.repo.RefundCallbackReceiptRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Header
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.transaction.TransactionOperations
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * 退款回调端点（v4.8）。
 *
 * <p>与 PaymentController.notify 对称，是退款异步收敛的 Webhook。
 * <b>是全系统唯一不接受租户头的匿名接口</b>：渠道不会带 X-Tenant-Id，
 * 租户由 refundNo 反查得到，靠唯一索引 uk_refund_callback_event 幂等屏障保证安全。
 *
 * <p>流程：验签 → 反查租户 → 同事务插收据并推进退款单/订单/库存/台账/事件；
 * 任一步骤抛异常则收据一并回滚，返回 RETRY 让渠道重投，避免「先落收据后失败」被永久吞掉。
 */
@CompileStatic
@Controller('/api/refunds')
@Singleton
class RefundCallbackController {

    private static final log = LoggerFactory.getLogger(RefundCallbackController)

    private final RefundService refundService
    private final RefundRepository refunds
    private final RefundCallbackReceiptRepository receipts
    private final ChannelRouter router
    private final TenantContext tenantContext
    private final TransactionOperations transactionOperations

    RefundCallbackController(RefundService refundService,
                             RefundRepository refunds,
                             RefundCallbackReceiptRepository receipts,
                             ChannelRouter router,
                             TenantContext tenantContext,
                             TransactionOperations transactionOperations) {
        this.refundService = refundService
        this.refunds = refunds
        this.receipts = receipts
        this.router = router
        this.tenantContext = tenantContext
        this.transactionOperations = transactionOperations
    }

    /**
     * 渠道异步退款通知入口。先验签后反查租户，顺序不可颠倒。
     */
    @Post('/notify/{channel}')
    HttpResponse<Map> notify(@PathVariable String channel,
                              @Header('X-Mock-Sign') String mockSign,
                              HttpRequest<String> request) {
        String body = request.body.orElse('')
        Map<String, String> headers = ['X-Mock-Sign': mockSign ?: '']

        // 1. 验签
        RefundCallbackResult cb
        try {
            def verified = router.route(channel).verifyRefundCallback(body, headers)
            if (verified == null) {
                return HttpResponse.badRequest([code: 'CHANNEL_NOT_SUPPORTED', msg: '渠道不支持异步退款回调'])
            }
            cb = verified
        } catch (ApiException e) {
            log.warn('refund callback verify failed channel={}: {}', channel, e.message)
            return HttpResponse.badRequest([code: e.code ?: 'VERIFY_FAILED', msg: e.message])
        }

        // 2. 反查租户（渠道回调不带可信租户头）
        Refund refund
        try {
            refund = refunds.findByRefundNo(cb.refundNo).orElse(null)
            if (refund == null) {
                log.warn('refund callback refund not found refundNo={} channel={}', cb.refundNo, channel)
                return HttpResponse.badRequest([code: 'REFUND_NOT_FOUND', msg: '退款单不存在'])
            }
        } catch (Exception e) {
            log.warn('refund callback tenant resolve failed refundNo={}: {}', cb.refundNo, e.message)
            return HttpResponse.badRequest([code: 'TENANT_UNRESOLVED', msg: '无法确定租户'])
        }
        String tenant = refund.tenantId

        // 3. 幂等屏障与入账同事务：settleByCallback 抛异常时收据一起回滚，
        //    下次重投不会命中「已处理」而把失败永久吞掉。
        //    PG 唯一键冲突后事务进入 25P02 aborted 状态：必须抛信号异常让事务回滚，
        //    而不是在事务内直接 return false（那会把 aborted 事务 COMMIT 退化为 ROLLBACK，
        //    却向渠道返回 IDEMPOTENT 从而永久吞掉通知）。非唯一键/aborted 异常一律重抛返回 RETRY。
        boolean settled = false
        try {
            settled = tenantContext.runAs(tenant) {
                boolean result = false
                try {
                    Boolean written = transactionOperations.executeWrite { status ->
                        if (receipts.existsByTenantIdAndChannelAndEventId(tenant, channel, cb.eventId)) {
                            // 重放回调，直接 ack，不重复处理
                            log.info('refund callback duplicate eventId={} refundNo={}', cb.eventId, cb.refundNo)
                            return false
                        }
                        try {
                            receipts.save(new RefundCallbackReceipt(tenant, cb.refundNo, channel, cb.eventId, cb.status))
                        } catch (Exception dup) {
                            JdbcErrorClassifier.rethrowUnlessDuplicateKey(dup,
                                    'refund callback receipt insert failed eventId={} refundNo={}', cb.eventId, cb.refundNo)
                        }
                        refundService.settleByCallback(tenant, cb)
                    }
                    result = Boolean.TRUE.equals(written)
                } catch (JdbcErrorClassifier.DuplicateKeySignal ignored) {
                    // 唯一索引冲突：并发重放，回滚本事务后当作重复处理
                    log.info('refund callback receipt conflict (duplicate) eventId={} refundNo={}', cb.eventId, cb.refundNo)
                    result = false
                }
                result
            }
        } catch (Exception e) {
            log.error('refund callback processing failed refundNo={} channel={}: {}',
                    cb.refundNo, channel, e.message, e)
            return HttpResponse.ok([code: 'RETRY', msg: 'processing, please retry'])
        }

        // 4. 回 ACK：金额不符要显式区分于「重复/已收敛」，便于渠道与运维识别错账
        if (settled) {
            HttpResponse.ok([code: 'OK', refundNo: cb.refundNo, status: cb.status])
        } else if (refund.status == Refund.Status.PENDING &&
                (cb.amountCents == null || cb.amountCents.longValue() != refund.amountCents)) {
            HttpResponse.ok([code: 'AMOUNT_MISMATCH', refundNo: cb.refundNo,
                             localAmountCents: refund.amountCents, channelAmountCents: cb.amountCents])
        } else {
            HttpResponse.ok([code: 'IDEMPOTENT', refundNo: cb.refundNo, note: 'duplicate or already settled'])
        }
    }
}
