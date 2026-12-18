package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.dto.OrderDetail
import com.acme.shop.dto.OrderSummary
import com.acme.shop.dto.Page
import com.acme.shop.error.ApiException
import com.acme.shop.repo.OrderItemRepository
import com.acme.shop.repo.OrderRepository
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton

/**
 * 订单只读查询。所有查询强制带 tenantId；customerId 为空表示 ADMIN 查看本租户全部订单。
 * 归属校验由 Controller 通过 AccessControl 完成。
 */
@CompileStatic
@Singleton
class OrderQueryService {

    private static final int MAX_PAGE_SIZE = 100

    private final OrderRepository orders
    private final OrderItemRepository items

    OrderQueryService(OrderRepository orders, OrderItemRepository items) {
        this.orders = orders
        this.items = items
    }

    Page<OrderSummary> list(String tenantId, @Nullable String customerId, int page, int size) {
        int p = Math.max(0, page)
        int s = Math.min(Math.max(1, size), MAX_PAGE_SIZE)
        int offset = p * s
        long total = customerId
                ? orders.countByTenantIdAndCustomerId(tenantId, customerId)
                : orders.countByTenantId(tenantId)
        List<Order> rows = total == 0 ? [] : (customerId
                ? orders.findPageByCustomer(tenantId, customerId, s, offset)
                : orders.findPageByTenant(tenantId, s, offset))
        Page.of(rows.collect { OrderSummary.of(it) }, p, s, total)
    }

    OrderDetail detail(String tenantId, String orderNo) {
        Order o = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        OrderDetail.of(o, items.findByTenantIdAndOrderId(tenantId, o.id))
    }
}
