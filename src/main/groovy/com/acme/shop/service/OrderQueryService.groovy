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

import java.time.Instant
import java.util.Locale

/**
 * 订单只读查询。所有查询强制带 tenantId；customerId 为空表示 ADMIN 查看本租户全部订单。
 * 归属校验由 Controller 通过 AccessControl 完成。
 */
@CompileStatic
@Singleton
class OrderQueryService {

    private static final int MAX_PAGE_SIZE = 100
    private static final int MAX_ORDER_NO_QUERY = 64
    private static final Instant MIN_TIME = Instant.EPOCH
    private static final Instant MAX_TIME = Instant.parse('9999-12-31T23:59:59Z')

    private final OrderRepository orders
    private final OrderItemRepository items

    OrderQueryService(OrderRepository orders, OrderItemRepository items) {
        this.orders = orders
        this.items = items
    }

    Page<OrderSummary> list(String tenantId, @Nullable String customerId, int page, int size) {
        list(tenantId, customerId, null, null, null, null, page, size)
    }

    /**
     * 订单分页查询，支持按状态、创建时间窗 [from, to)、订单号模糊搜索组合过滤。
     * status/from/to/orderNo 均为空时等价于全量分页。
     */
    Page<OrderSummary> list(String tenantId, @Nullable String customerId, @Nullable Order.Status status,
                            @Nullable Instant from, @Nullable Instant to, @Nullable String orderNo,
                            int page, int size) {
        int p = Math.max(0, page)
        int s = Math.min(Math.max(1, size), MAX_PAGE_SIZE)
        int offset = p * s
        String statusName = status?.name()
        String pattern = orderNoPattern(orderNo)
        Instant fromTime = from != null ? from : MIN_TIME
        Instant toTime = to != null ? to : MAX_TIME
        long total = orders.countSearch(tenantId, customerId, statusName, fromTime, toTime, pattern)
        List<Order> rows = total == 0 ? [] : orders.searchPage(tenantId, customerId, statusName,
                fromTime, toTime, pattern, s, offset)
        Page.of(rows.collect { OrderSummary.of(it) }, p, s, total)
    }

    /** 订单号包含匹配：小写 + 转义 LIKE 通配符，空串返回 null 表示不过滤。 */
    private static String orderNoPattern(@Nullable String raw) {
        String trimmed = raw?.trim()
        if (!trimmed) return null
        if (trimmed.length() > MAX_ORDER_NO_QUERY) {
            throw new ApiException.BadRequest("订单号搜索条件不能超过 ${MAX_ORDER_NO_QUERY} 个字符", 'ORDER_NO_QUERY_TOO_LONG')
        }
        String escaped = trimmed.toLowerCase(Locale.ROOT)
                .replace('\\', '\\\\')
                .replace('%', '\\%')
                .replace('_', '\\_')
        "%${escaped}%"
    }

    OrderDetail detail(String tenantId, String orderNo) {
        Order o = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        OrderDetail.of(o, items.findByTenantIdAndOrderId(tenantId, o.id))
    }
}
