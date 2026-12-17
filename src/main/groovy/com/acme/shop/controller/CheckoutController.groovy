package com.acme.shop.controller

import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CartView
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.service.CartService
import com.acme.shop.service.OrderService
import com.acme.shop.tenancy.AccessControl
import com.acme.shop.tenancy.TenantContext
import groovy.transform.CompileStatic
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.*
import io.micronaut.validation.Validated

/** 购物车与下单。customerId 必须与 JWT user_id 一致；ADMIN 可代操作任意客户。 */
@CompileStatic
@Validated
@Controller('/api/cart')
class CheckoutController {

    private final CartService cartService
    private final OrderService orderService
    private final TenantContext tenantContext
    private final AccessControl access

    CheckoutController(CartService cartService, OrderService orderService,
                       TenantContext tenantContext, AccessControl access) {
        this.cartService = cartService
        this.orderService = orderService
        this.tenantContext = tenantContext
        this.access = access
    }

    @Get('/{customerId}')
    CartView view(String customerId) {
        cartService.view(tenantContext.require(), access.resolveCustomerId(customerId))
    }

    @Post('/{customerId}/items')
    CartView add(String customerId, @Body AddCartRequest req) {
        cartService.addItem(tenantContext.require(), access.resolveCustomerId(customerId), req.sku, req.qty)
    }

    @Put('/{customerId}/items/{productId}')
    CartView update(String customerId, long productId, @QueryValue int qty) {
        cartService.updateQty(tenantContext.require(), access.resolveCustomerId(customerId), productId, qty)
    }

    @Post('/{customerId}/orders')
    HttpResponse<CreateOrderResponse> createOrder(String customerId, @Body CreateOrderRequest req) {
        def effectiveCustomer = access.resolveCustomerId(customerId)
        if (req?.customerId && req.customerId != effectiveCustomer && !access.isAdmin()) {
            // 普通用户请求体里夹带他人 customerId 也拒绝，避免“路径合法但主体不一致”
            access.assertOwner(req.customerId)
        }
        def resp = orderService.create(tenantContext.require(), effectiveCustomer, req.idempotencyKey)
        // 202 Accepted：支付/履约继续异步推进
        HttpResponse.accepted().body(resp)
    }
}
