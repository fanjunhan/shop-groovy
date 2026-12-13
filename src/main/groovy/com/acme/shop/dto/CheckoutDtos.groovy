package com.acme.shop.dto

import com.acme.shop.domain.CartItem
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.serde.annotation.Serdeable

import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank

@CompileStatic
@Serdeable
class AddCartRequest {
    @NotBlank String sku
    @Min(1L) int qty = 1
}

@CompileStatic
@Serdeable
class CartView {
    String tenantId
    String customerId
    List<CartItem> items = []
    long totalCents
    String currency = 'CNY'
}

/** 下单请求。idempotencyKey 必填，重复提交返回同一 orderId。 */
@CompileStatic
@Serdeable
class CreateOrderRequest {
    @NotBlank String customerId
    @NotBlank String idempotencyKey
}

@CompileStatic
@Serdeable
class CreateOrderResponse {
    /** 空购物车等特殊结果的固定回放体（不对应真实订单） */
    static final CreateOrderResponse EMPTY_CART =
            new CreateOrderResponse(orderNo: null, status: 'CART_EMPTY', payNo: null, channel: null,
                    totalCents: 0L, currency: 'CNY', idempotentReplay: false)

    String orderNo
    String status
    /** v3.2 新增：下单后订单停在 PENDING_STOCK，凭 payNo 去支付 */
    @Nullable String payNo
    /** v3.2 新增：支付渠道，前端据此选择唤起方式 */
    @Nullable String channel
    long totalCents
    String currency
    boolean idempotentReplay
}

@CompileStatic
@Serdeable
class ProductView {
    Long id
    String sku
    String name
    long priceCents
    String currency
    long available
}

@CompileStatic
@Serdeable
class Page<T> {
    List<T> items = []
    int page
    int size
    long total

    static <T> Page<T> of(List<T> items, int page, int size, long total) {
        new Page<T>(items: items, page: page, size: size, total: total)
    }
}

@CompileStatic
@Serdeable
class OkResponse {
    boolean ok = true
    @Nullable String message

    static OkResponse of(String msg = null) { new OkResponse(message: msg) }
}
