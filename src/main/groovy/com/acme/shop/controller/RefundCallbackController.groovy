package com.acme.shop.controller

import com.acme.shop.error.ApiException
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
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * 退款回调端点（v4.8）。
 *
 * <p>与 PaymentController.notify 对称，是退款异步收敛的 Webhook。
 * <b>是全系统唯一不接受租户头的匿名接口</b>：渠道不会带 X-Tenant-Id，
 * 租户由 refundNo 反查得到，靠唯一索引 uk_refund_callback_event 幂等屏障保证安全。
 *
 * <p>流程：验签 → 反查租户 → 插收据（先 exists 检查挡重放）→ 推进退款单/订单/库存/台账/事件。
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

    RefundCallbackController(RefundService refundService,
                             RefundRepository refunds,
                             RefundCallbackReceiptRepository receipts,
                             ChannelRouter router,
                             TenantContext tenantContext) {
        this.refundService = refundService
        this.refunds = refunds
        this.receipts = receipts
        this.router = router
        this.tenantContext = tenantContext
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

        // 3. 幂等屏障：先检查、后插入
        boolean settled = false
        try {
            settled = tenantContext.runAs(tenant) {
                if (receipts.existsByTenantIdAndChannelAndEventId(tenant, channel, cb.eventId)) {
                    // 重放回调，直接 ack，不重复处理
                    log.info('refund callback duplicate eventId={} refundNo={}', cb.eventId, cb.refundNo)
                    return false
                }
                try {
                    receipts.save(new RefundCallbackReceipt(tenant, cb.refundNo, channel, cb.eventId, cb.status))
                } catch (Exception dup) {
                    // 唯一索引冲突：并发重放，当作重复处理
                    log.info('refund callback receipt conflict (duplicate) eventId={} refundNo={}', cb.eventId, cb.refundNo)
                    return false
                }
                refundService.settleByCallback(tenant, cb)
            }
        } catch (Exception e) {
            log.error('refund callback processing failed refundNo={} channel={}: {}',
                    cb.refundNo, channel, e.message, e)
            return HttpResponse.ok([code: 'RETRY', msg: 'processing, please retry'])
        }

        // 4. 回 ACK
        if (settled) {
            HttpResponse.ok([code: 'OK', refundNo: cb.refundNo, status: cb.status])
        } else {
            HttpResponse.ok([code: 'IDEMPOTENT', refundNo: cb.refundNo, note: 'duplicate or already settled'])
        }
    }
}
