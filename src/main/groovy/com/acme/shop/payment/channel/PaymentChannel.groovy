package com.acme.shop.payment.channel

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable

/**
 * 支付渠道 SPI。新增渠道只需实现本接口并注册为 Bean（@Named('ALIPAY')），
 * PaymentService 通过 ChannelRouter 按渠道名查找，业务代码不感知具体实现。
 *
 * <p>实现方必须遵守三条铁律：
 * <ol>
 *   <li>{@link #create} 必须幂等：同一个 outTradeNo 重复调用要返回同一笔渠道交易，不重复下单；</li>
 *   <li>{@link #verifyCallback} / {@link #verifyRefundCallback} 必须先验签再返回，验签失败抛异常，绝不解析未验签的业务字段；</li>
 *   <li>不做任何本地事务内的网络调用 —— 渠道调用一律在事务外，结果由回调或查单回填。</li>
 * </ol>
 */
@CompileStatic
interface PaymentChannel {

    /** 渠道标识，大写，与 payment.channel 列一致 */
    String name()

    /** 是否在沙盒/联调环境可用 */
    boolean supports(CreateChargeRequest req)

    /**
     * 向渠道发起预下单。
     * @return 渠道返回的预支付凭据（唤起支付的 token / 二维码 / 跳转 URL）
     */
    ChargeResult create(CreateChargeRequest req)

    /**
     * 主动查单。用于「回调丢失」兜底：支付单超时未终态时反查渠道真实结果。
     * @return 渠道侧当前状态；查不到返回 null
     */
    @Nullable
    ChannelQueryResult query(String outTradeNo)

    /**
     * 验签并解析<b>支付</b>回调。验签失败必须抛 ApiException.BadRequest('CALLBACK_VERIFY_FAILED')。
     * @return 解析后的回调；签名重复/重放由调用方按 eventId 幂等表拦截
     */
    CallbackResult verifyCallback(String rawBody, Map<String, String> headers)

    /**
     * 验签并解析<b>退款</b>回调。验签失败必须抛 ApiException.BadRequest('CALLBACK_VERIFY_FAILED')。
     * 默认实现返回 null 表示该渠道不支持异步退款通知。
     * @return 解析后的退款回调；签名重复/重放由调用方按 eventId 幂等表拦截
     */
    @Nullable
    RefundCallbackResult verifyRefundCallback(String rawBody, Map<String, String> headers)

    /** 关单（用户未支付时释放渠道侧预占）。幂等，渠道不支持时返回 false。 */
    boolean close(String outTradeNo)

    /**
     * 原路退款。必须按 refundNo 幂等（同一 refundNo 重复调用返回同一结果），
     * 不允许在本地事务内调用。
     */
    RefundResult refund(RefundRequest req)
}
