package com.acme.shop.payment.repo

import com.acme.shop.payment.Payment
import groovy.transform.CompileStatic
import jakarta.inject.Singleton

import java.time.Instant

/**
 * PaymentRepository 的过程式补充。
 *
 * <p>存在理由：Micronaut Data 的 @Query 方法不支持默认参数，而 bindChannelTradeNo
 * 需要 updated_at 值；与其让调用方各自传 Instant.now()，不如在此收口。
 */
@CompileStatic
@Singleton
class PaymentRepositoryExt {

    private final PaymentRepository repo

    PaymentRepositoryExt(PaymentRepository repo) { this.repo = repo }

    int bindChannelTradeNo(String tenantId, Long id, String channelTradeNo) {
        if (!channelTradeNo) return 0
        repo.bindChannelTradeNo(tenantId, id, channelTradeNo, Instant.now())
    }

    Payment require(String tenantId, String payNo) {
        repo.findByTenantIdAndPayNo(tenantId, payNo).orElseThrow {
            new com.acme.shop.error.ApiException.NotFound("支付单 $payNo 不存在", 'PAYMENT_NOT_FOUND')
        }
    }
}
