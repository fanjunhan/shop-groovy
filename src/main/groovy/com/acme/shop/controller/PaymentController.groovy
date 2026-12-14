package com.acme.shop.controller

import com.acme.shop.dto.ChargeRequest
import com.acme.shop.dto.ChargeView
import com.acme.shop.dto.CallbackAck
import com.acme.shop.dto.PaymentView
import com.acme.shop.dto.RetryPaymentRequest
import com.acme.shop.error.ApiException
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.payment.channel.ChannelRouter
import com.acme.shop.payment.channel.ChargeResult
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Header
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.validation.Validated
import org.slf4j.LoggerFactory

/**
 * 支付接口。
 *
 * <p><b>回调端点是全系统唯一不接受租户头的匿名接口</b>：渠道不会带 X-Tenant-Id，
 * 租户由 payNo 反查得到。因此这里必须靠验签 + 金额校验自证可信，
 * 绝不能因为「匿名可达」就放松校验。
 */
@CompileStatic
@Validated
@Secured(SecurityRule.IS_ANONYMOUS)
@Controller('/api/payments')
class PaymentController {

    private static final log = LoggerFactory.getLogger(PaymentController)

    private final PaymentService payments
    private final ChannelRouter router
    private final TenantContext tenantContext

    PaymentController(PaymentService payments, ChannelRouter router, TenantContext tenantContext) {
        this.payments = payments
        this.router = router
        this.tenantContext = tenantContext
    }

    /** 查询支付单。 */
    @Get('/{payNo}')
    PaymentView get(@PathVariable String payNo) {
        PaymentView.of(payments.require(tenantContext.require(), payNo))
    }

    /** 发起预下单，返回唤起凭据。幂等：已有 channelTradeNo 直接复用。 */
    @Post('/{payNo}/charge')
    ChargeView charge(@PathVariable String payNo, @Body ChargeRequest req) {
        def tenant = tenantContext.require()
        ChargeResult r = payments.charge(tenant, payNo)
        def p = payments.require(tenant, payNo)
        new ChargeView(payNo: p.payNo, orderNo: p.orderNo, amountCents: p.payAmountCents,
                currency: p.currency, channel: p.channel, credential: r.credential,
                credentialType: r.credentialType, channelTradeNo: r.channelTradeNo)
    }

    /**
     * 渠道异步通知入口。<b>先验签，后业务</b>，顺序不可颠倒。
     * 验签失败返回 400，渠道会按自身策略重试 —— 这是期望行为，不是缺陷。
     */
    @Post('/notify/{channel}')
    HttpResponse<CallbackAck> notify(@PathVariable String channel,
                                      @Header('X-Mock-Sign') String mockSign,
                                      HttpRequest<String> request) {
        String tenant = request.headers.get('X-Tenant-Id')
        String body = request.body.orElse('')
        Map<String, String> headers = ['X-Mock-Sign': mockSign ?: '']

        CallbackResult cb
        try {
            cb = router.route(channel).verifyCallback(body, headers)
        } catch (ApiException e) {
            log.warn('callback verify failed channel={}: {}', channel, e.message)
            return HttpResponse.badRequest(CallbackAck.fail('VERIFY_FAILED'))
        }

        if (!tenant) {
            // 生产渠道不带租户头：按 payNo 反查租户。这里显式拒绝，
            // 是因为示例的渠道报文不含租户信息；接真实渠道时必须实现反查，不能省略。
            log.error('callback missing tenant resolution channel={} payNo={}', channel, cb.outTradeNo)
            return HttpResponse.badRequest(CallbackAck.fail('TENANT_UNRESOLVED'))
        }

        // 闭包内用局部变量别名：动态 Groovy 下闭包解析 private 字段会误调用同名 get() 路由方法
        def service = payments
        def outcome = tenantContext.runAs(tenant) { service.onCallback(tenant, cb) }
        // 渠道通常要求固定报文；这里统一 200 + code，避免渠道无限重投已确认的通知
        HttpResponse.ok(mapAck(outcome))
    }

    /** 主动查单兜底：前端「我已支付」按钮或定时任务调用。 */
    @Post('/{payNo}/backfill')
    PaymentView backfill(@PathVariable String payNo) {
        def tenant = tenantContext.require()
        payments.backfill(tenant, payNo)
        PaymentView.of(payments.require(tenant, payNo))
    }

    /** 关单。 */
    @Post('/{payNo}/close')
    PaymentView close(@PathVariable String payNo) {
        def tenant = tenantContext.require()
        payments.close(tenant, payNo, 'USER_CLOSE')
        PaymentView.of(payments.require(tenant, payNo))
    }

    /** 失败后重试（可换渠道），返回新建的支付单。 */
    @Post('/{payNo}/retry')
    PaymentView retry(@PathVariable String payNo, @Body RetryPaymentRequest req) {
        PaymentView.of(payments.retry(tenantContext.require(), payNo, req?.channel))
    }

    /** 台账：资金流水，排查与举证用。 */
    @Get('/{payNo}/ledger')
    List<Map> ledger(@PathVariable String payNo) {
        def tenant = tenantContext.require()
        def p = payments.require(tenant, payNo)
        payments.ledgerOf(tenant, p.id).collect {
            [id: it.id, action: it.action?.name(), amountCents: it.amountCents,
             channelTradeNo: it.channelTradeNo, source: it.source, occurredAt: it.occurredAt?.toString()]
        }
    }

    /** 领域结论 → 渠道应答。ORDER_DEAD_NEEDS_REFUND 必须告警，不能只当普通失败。 */
    private static CallbackAck mapAck(PaymentService.CallbackOutcome o) {
        switch (o) {
            case PaymentService.CallbackOutcome.PAID: return CallbackAck.ok('paid')
            case PaymentService.CallbackOutcome.DUPLICATED: return CallbackAck.dup('duplicate')
            case PaymentService.CallbackOutcome.FAILED: return CallbackAck.fail('payment_failed')
            case PaymentService.CallbackOutcome.AMOUNT_MISMATCH: return CallbackAck.fail('amount_mismatch')
            case PaymentService.CallbackOutcome.ORDER_DEAD_NEEDS_REFUND:
                log.error('ALERT: 支付成功但订单已终止，需人工退款')
                return CallbackAck.fail('order_dead')
            case PaymentService.CallbackOutcome.NOT_READY: return CallbackAck.dup('not_ready')
            case PaymentService.CallbackOutcome.STILL_PENDING: return CallbackAck.ok('pending')
            default: return CallbackAck.ok('ignored')
        }
    }
}
