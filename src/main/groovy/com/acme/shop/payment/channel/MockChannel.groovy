package com.acme.shop.payment.channel

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import jakarta.inject.Singleton

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Mock 渠道：本地/测试用，不联网。
 *
 * <p><b>刻意做成「可编排的不可靠渠道」</b>，用来验证支付链路的容错：
 * <ul>
 *   <li>subject 含 <code>FAIL</code> → 回调失败；含 <code>CLOSE</code> → 渠道关单；</li>
 *   <li>subject 含 <code>SLOW</code> → 预下单不落交易号，模拟回调先于本地记录到达；</li>
 *   <li>subject 含 <code>DUP</code> → 回调永远返回同一 eventId，验证重放幂等。</li>
 * </ul>
 * 生产环境由 shop.payment.channels 白名单排除 MOCK，且 @Requires 不允许在 AWS 环境加载。
 */
@CompileStatic
@Singleton
class MockChannel implements PaymentChannel {

    /** outTradeNo -> 渠道交易号 */
    private final Map<String, String> trades = new ConcurrentHashMap<>()
    /** refundNo -> 退款结果（幂等：重复请求返回同一结果） */
    private final Map<String, RefundResult> refunds = new ConcurrentHashMap<>()
    /** 已被外部标记为收款成功的 outTradeNo（查单兜底用） */
    private final Set<String> paidExternally = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private final Map<String, Long> paidAmounts = new ConcurrentHashMap<>()

    @Override String name() { 'MOCK' }

    @Override boolean supports(CreateChargeRequest req) { true }

    @Override
    ChargeResult create(CreateChargeRequest req) {
        String tradeNo = 'MOCK-T' + DigestUtils.sha256Hex("${req.payNo}|${req.amountCents}")
        if (req.subject?.contains('SLOW')) {
            // 不登记交易号：查单返回 NOT_FOUND，用来演练查单兜底与回调竞态
            return new ChargeResult(channelTradeNo: null, credential: 'mock://slow/' + req.payNo,
                    credentialType: 'APP_TOKEN', rawResponse: '{"mock":"slow"}')
        }
        trades.putIfAbsent(req.payNo, tradeNo)
        new ChargeResult(channelTradeNo: tradeNo, credential: 'mock://pay/' + tradeNo,
                credentialType: 'URL', rawResponse: '{"mock":"ok"}')
    }

    @Override
    ChannelQueryResult query(String outTradeNo) {
        def t = trades.get(outTradeNo)
        if (t == null) return new ChannelQueryResult(outTradeNo: outTradeNo, status: 'NOT_FOUND')
        new ChannelQueryResult(outTradeNo: outTradeNo, channelTradeNo: t,
                status: paidExternally.contains(outTradeNo) ? 'PAID' : 'PENDING',
                paidAmountCents: paidAmounts.get(outTradeNo))
    }

    @Override
    CallbackResult verifyCallback(String rawBody, Map<String, String> headers) {
        // 验签：sign = sha256(body + secret)，secret 缺失即拒绝，绝不放行未验签报文
        def sign = headers?.get('X-Mock-Sign')
        if (!sign) throw new ApiException.BadRequest('回调缺少签名头', 'CALLBACK_VERIFY_FAILED')
        def m = new groovy.json.JsonSlurper().parseText(rawBody) as Map
        String body = (String) m.body ?: rawBody
        String expect = DigestUtils.sha256Hex(body + '|mock-secret')
        if (!MessageDigest.isEqual(sign.getBytes(StandardCharsets.UTF_8), expect.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException.BadRequest('回调验签失败', 'CALLBACK_VERIFY_FAILED')
        }
        String outTradeNo = (String) m.outTradeNo
        String status = (String) m.status ?: 'SUCCESS'
        String trade = trades.get(outTradeNo)
        // 交易号不属于本次预下单 → 判定伪造，拒绝
        if (trade && m.channelTradeNo && m.channelTradeNo != trade) {
            throw new ApiException.BadRequest('回调交易号与预下单不一致', 'CALLBACK_VERIFY_FAILED')
        }
        boolean dup = Boolean.TRUE.equals(m.dup)
        String eventId = dup ? 'DUP-EVENT' : "EVT-${outTradeNo}-${status}"
        new CallbackResult(eventId: eventId, outTradeNo: outTradeNo,
                channelTradeNo: (String) m.channelTradeNo ?: trade,
                status: status, amountCents: (m.amountCents as Number)?.longValue(),
                paidAtEpochMilli: (m.paidAt as Number)?.longValue(), rawBody: body)
    }

    @Override
    boolean close(String outTradeNo) {
        trades.remove(outTradeNo) != null
    }

    /**
     * Mock 退款：按 refundNo 幂等；reason 含 FAIL 时模拟渠道拒绝（用于验证失败回滚与重试）。
     */
    @Override
    RefundResult refund(RefundRequest req) {
        def existing = refunds.get(req.refundNo)
        if (existing != null) return existing
        RefundResult r
        if (req.reason?.toUpperCase()?.contains('FAIL')) {
            r = new RefundResult(refundNo: req.refundNo, status: 'FAILED',
                    message: 'mock refund rejected', rawResponse: '{"mock":"refund_failed"}')
        } else {
            String rno = 'MOCK-R-' + DigestUtils.sha256Hex("${req.refundNo}|${req.payNo}").take(24)
            // reason 含 LONG 时返回超长原始报文，用于验证台账截断不会超出列宽
            String raw = req.reason?.toUpperCase()?.contains('LONG')
                    ? '{"mock":"refund_ok","padding":"' + ('x' * 3000) + '"}'
                    : '{"mock":"refund_ok"}'
            r = new RefundResult(refundNo: req.refundNo, channelRefundNo: rno, status: 'SUCCEEDED',
                    rawResponse: raw)
        }
        refunds.put(req.refundNo, r)
        r
    }

    /**
     * 测试辅助：把渠道侧直接置为「已收款」，但不产生任何通知。
     * 用来演练<b>回调丢失</b>场景 —— 这是支付链路最难测、也最致命的一类故障。
     */
    void markPaidExternally(String outTradeNo, long amountCents) {
        trades.putIfAbsent(outTradeNo, 'MOCK-T' + DigestUtils.sha256Hex("${outTradeNo}|${amountCents}"))
        paidExternally.add(outTradeNo)
        paidAmounts.put(outTradeNo, amountCents)
    }

    /** 测试辅助：生成「渠道明确失败」的回调报文。 */
    String simulateFailedBody(String outTradeNo) {
        groovy.json.JsonOutput.toJson([outTradeNo: outTradeNo, channelTradeNo: trades.get(outTradeNo),
                                       status: 'FAILED', amountCents: 0L,
                                       paidAt: null, dup: false])
    }

    /** 测试辅助：模拟渠道侧已收款，返回可直接 POST 给回调端点的报文。 */
    String simulatePaidBody(String outTradeNo, long amountCents, boolean dup = false, String status = 'SUCCESS') {
        groovy.json.JsonOutput.toJson([outTradeNo: outTradeNo, channelTradeNo: trades.get(outTradeNo),
                                       status: status, amountCents: amountCents,
                                       paidAt: System.currentTimeMillis(), dup: dup])
    }
}
