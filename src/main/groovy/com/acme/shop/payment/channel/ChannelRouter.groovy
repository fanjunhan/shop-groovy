package com.acme.shop.payment.channel

import com.acme.shop.error.ApiException
import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap

/**
 * 渠道路由。按渠道名取 Bean，未注册的渠道直接 400，不静默降级到默认渠道
 * —— 静默降级会让「用户选了 A 渠道、钱走 B 渠道」这类事故无法追溯。
 *
 * <p>可用渠道白名单来自配置 shop.payment.channels，支持按租户关闭某渠道
 * （如某租户未开通微信支付），配置热更新由 AppConfig 推送。
 */
@CompileStatic
@Singleton
class ChannelRouter {

    private static final log = LoggerFactory.getLogger(ChannelRouter)

    private final Map<String, PaymentChannel> channels = new ConcurrentHashMap<>()
    private final Set<String> enabled

    ChannelRouter(List<PaymentChannel> beans,
                  @io.micronaut.context.annotation.Property(name = 'shop.payment.channels', defaultValue = 'MOCK') List<String> enabled) {
        beans.each { channels.put(it.name().toUpperCase(Locale.ROOT), it) }
        this.enabled = (enabled ?: []).collect { it.toUpperCase(Locale.ROOT) }.toSet()
        log.info('payment channels registered={} enabled={}', channels.keySet(), this.enabled)
    }

    PaymentChannel route(String channel) {
        def name = (channel ?: '').toUpperCase(Locale.ROOT)
        if (!name) throw new ApiException.BadRequest('未指定支付渠道', 'CHANNEL_MISSING')
        if (!enabled.contains(name)) {
            throw new ApiException.BadRequest("支付渠道 ${name} 未开通", 'CHANNEL_DISABLED')
        }
        def c = channels.get(name)
        if (c == null) throw new ApiException.BadRequest("支付渠道 ${name} 未实现", 'CHANNEL_NOT_FOUND')
        c
    }

    List<String> available() { enabled.toList() }
}
