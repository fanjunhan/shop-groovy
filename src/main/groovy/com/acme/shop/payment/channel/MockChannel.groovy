package com.acme.shop.payment.channel

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton

import io.micronaut.scheduling.annotation.Scheduled
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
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
    /** refundNo -> 渠道侧退款状态（用于异步退款回调） */
    private final Map<String, String> refundChannelStatus = new ConcurrentHashMap<>()
    /** 已被外部标记为收款成功的 outTradeNo（查单兜底用） */
    private final Set<String> paidExternally = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private final Map<String, Long> paidAmounts = new ConcurrentHashMap<>()
    /** 测试辅助：下一次新的退款请求强制失败一次 */
    private final java.util.concurrent.atomic.AtomicBoolean failNextRefund = new java.util.concurrent.atomic.AtomicBoolean(false)
    /** 最近访问时间（epochSecond）：供定时清理过期内存条目，避免长驻进程内存泄漏 */
    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>()
    private static final long TTL_SECONDS = 24 * 3600L
    private static final log = LoggerFactory.getLogger(MockChannel)

    /**
     * MOCK 回调签名密钥的唯一权威来源：环境变量 MOCK_CALLBACK_SECRET
     * （Micronaut 属性 mock.callback-secret，默认 mock-secret）。
     * Vite 本地代理与端到端联调脚本读取同一个环境变量，三端不再各自硬编码。
     */
    private final String callbackSecret

    MockChannel(@Value('${mock.callback-secret:mock-secret}') String callbackSecret) {
        this.callbackSecret = callbackSecret
    }

    /** 生成合法签名：sha256(body + '|' + callbackSecret)，供测试辅助与联调对齐。 */
    String signCallback(String body) {
        DigestUtils.sha256Hex(body + '|' + callbackSecret)
    }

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
        lastSeen.put('T:' + req.payNo, Instant.now().epochSecond)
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
        String expect = signCallback(body)
        if (!MessageDigest.isEqual(sign.getBytes(StandardCharsets.UTF_8), expect.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException.BadRequest('回调验签失败', 'CALLBACK_VERIFY_FAILED')
        }
        String outTradeNo = (String) m.outTradeNo
        if (!outTradeNo) {
            // 报文缺少关键业务字段：ConcurrentHashMap.get(null) 会直接炸 NPE 漏成 500，
            // 这里显式拒绝，与其它验签失败一样走 400
            throw new ApiException.BadRequest('回调缺少 outTradeNo', 'CALLBACK_VERIFY_FAILED')
        }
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
    RefundCallbackResult verifyRefundCallback(String rawBody, Map<String, String> headers) {
        // 退款回调验签：sign = sha256(body + secret)
        def sign = headers?.get('X-Mock-Sign')
        if (!sign) throw new ApiException.BadRequest('退款回调缺少签名头', 'CALLBACK_VERIFY_FAILED')
        def m = new groovy.json.JsonSlurper().parseText(rawBody) as Map
        String body = (String) m.body ?: rawBody
        String expect = signCallback(body)
        if (!MessageDigest.isEqual(sign.getBytes(StandardCharsets.UTF_8), expect.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException.BadRequest('退款回调验签失败', 'CALLBACK_VERIFY_FAILED')
        }
        String refundNo = (String) m.refundNo
        if (!refundNo) {
            // 同 verifyCallback：refundNo 缺失不能让 ConcurrentHashMap.get(null) 漏成 500
            throw new ApiException.BadRequest('退款回调缺少 refundNo', 'CALLBACK_VERIFY_FAILED')
        }
        String status = (String) m.status ?: 'SUCCEEDED'
        String channelRefundNo = (String) m.channelRefundNo
        String payNo = (String) m.payNo
        // 退款单不存在于渠道侧 → 伪造，拒绝
        def existing = refunds.get(refundNo)
        if (existing == null) {
            throw new ApiException.BadRequest('退款回调单号不存在于渠道侧', 'CALLBACK_VERIFY_FAILED')
        }
        // 渠道侧退款单号一致性校验
        if (channelRefundNo && existing.channelRefundNo && channelRefundNo != existing.channelRefundNo) {
            throw new ApiException.BadRequest('退款回调渠道单号不一致', 'CALLBACK_VERIFY_FAILED')
        }
        boolean dup = Boolean.TRUE.equals(m.dup)
        String eventId = dup ? 'DUP-REFUND-EVENT' : "REVT-${refundNo}-${status}"
        refundChannelStatus.put(refundNo, status)
        new RefundCallbackResult(eventId: eventId, refundNo: refundNo, payNo: payNo,
                channelRefundNo: channelRefundNo ?: existing.channelRefundNo,
                status: status, amountCents: (m.amountCents as Number)?.longValue(),
                message: (String) m.message,
                settledAtEpochMilli: (m.settledAt as Number)?.longValue(), rawBody: body)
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
        boolean forcedFail = failNextRefund.getAndSet(false)
        if (forcedFail || req.reason?.toUpperCase()?.contains('FAIL')) {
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
        lastSeen.put('R:' + req.refundNo, Instant.now().epochSecond)
        r
    }

    /** 定时清理 24 小时未访问的 Mock 渠道内存记录，避免长驻进程无界增长。 */
    @Scheduled(fixedDelay = '1h', initialDelay = '1h')
    void evictExpired() {
        long cutoff = Instant.now().epochSecond - TTL_SECONDS
        int removed = 0
        for (def e : lastSeen.entrySet()) {
            if (e.value >= cutoff) continue
            if (!lastSeen.remove(e.key, e.value)) continue
            String key = e.key
            if (key.startsWith('T:')) {
                String no = key.substring(2)
                trades.remove(no); paidExternally.remove(no); paidAmounts.remove(no)
                removed++
            } else if (key.startsWith('R:')) {
                String no = key.substring(2)
                refunds.remove(no); refundChannelStatus.remove(no)
                removed++
            }
        }
        if (removed > 0) log.info('MockChannel evicted {} expired in-memory records', removed)
    }

    /** 测试辅助：让下一次新的退款请求返回 FAILED（验证失败后重试链路）。 */
    void failNextRefund() {
        failNextRefund.set(true)
    }

    /**
     * 测试辅助：模拟渠道异步退款回调报文。
     * 渠道回调 URL 为 POST /api/refunds/notify/{channel}。
     */
    String simulateRefundCallbackBody(String refundNo, String payNo, String channelRefundNo,
                                      String status = 'SUCCEEDED', boolean dup = false,
                                      Long amountCents = null) {
        def body = [refundNo: refundNo, payNo: payNo, channelRefundNo: channelRefundNo,
                    status: status, settledAt: System.currentTimeMillis(), dup: dup]
        if (amountCents != null) body.amountCents = amountCents
        groovy.json.JsonOutput.toJson(body)
    }

    /**
     * 测试辅助：生成带合法签名头的退款回调。
     * 使用方式：MockChannel.SignatureHeaders(body) 放入 MockHttpHeaders。
     */
    Map<String, String> refundCallbackHeaders(String body) {
        ['X-Mock-Sign': signCallback(body)]
    }

    /**
     * 测试辅助：把渠道侧直接置为「已收款」，但不产生任何通知。
     * 用来演练<b>回调丢失</b>场景 —— 这是支付链路最难测、也最致命的一类故障。
     */
    void markPaidExternally(String outTradeNo, long amountCents) {
        trades.putIfAbsent(outTradeNo, 'MOCK-T' + DigestUtils.sha256Hex("${outTradeNo}|${amountCents}"))
        paidExternally.add(outTradeNo)
        paidAmounts.put(outTradeNo, amountCents)
        lastSeen.put('T:' + outTradeNo, Instant.now().epochSecond)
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
