package com.acme.shop.controller

import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CartView
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.service.CartService
import com.acme.shop.service.OrderService
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.*
import io.micronaut.security.annotation.Secured
import io.micronaut.security.rules.SecurityRule
import io.micronaut.validation.Validated

/** 购物车与下单。customerId 生产应从 JWT 主体解析，这里允许请求参数便于联调。 */
@CompileStatic
@Validated
@Controller('/api/cart')
@Secured(SecurityRule.IS_ANONYMOUS)
class CheckoutController {

    private final CartService cartService
    private final OrderService orderService
    private final TenantContext tenantContext

    CheckoutController(CartService cartService, OrderService orderService, TenantContext tenantContext) {
        this.cartService = cartService
        this.orderService = orderService
        this.tenantContext = tenantContext
    }

    @Get('/{customerId}')
    CartView view(String customerId) {
        cartService.view(tenantContext.require(), customerId)
    }

    @Post('/{customerId}/items')
    CartView add(String customerId, @Body AddCartRequest req) {
        cartService.addItem(tenantContext.require(), customerId, req.sku, req.qty)
    }

    @Put('/{customerId}/items/{productId}')
    CartView update(String customerId, long productId, @QueryValue int qty) {
        cartService.updateQty(tenantContext.require(), customerId, productId, qty)
    }

    @Post('/{customerId}/orders')
    HttpResponse<CreateOrderResponse> createOrder(String customerId, @Body CreateOrderRequest req) {
        def resp = orderService.create(tenantContext.require(), customerId, req.idempotencyKey)
        // 202 Accepted：支付/履约继续异步推进
        HttpResponse.accepted().body(resp)
    }
}
