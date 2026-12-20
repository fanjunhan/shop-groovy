package com.acme.shop.payment

import com.acme.shop.dto.Page
import com.acme.shop.dto.RefundView
import com.acme.shop.error.ApiException
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.web.QueryParams
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton

import java.time.Instant

/**
 * 退款单只读查询（v3.9）。所有查询强制带 tenantId；customerId 为空表示 ADMIN 查看本租户全部退款单。
 * 归属校验由 Controller 通过 AccessControl 完成。
 */
@CompileStatic
@Singleton
class RefundQueryService {

    private static final int MAX_PAGE_SIZE = 100
    private static final int MAX_NO_QUERY = 64
    private static final Instant MIN_TIME = Instant.EPOCH
    private static final Instant MAX_TIME = Instant.parse('9999-12-31T23:59:59Z')

    private final RefundRepository refunds

    RefundQueryService(RefundRepository refunds) {
        this.refunds = refunds
    }

    /**
     * 退款单分页查询，支持按状态、创建时间窗 [from, to)、订单号/支付单号模糊搜索组合过滤。
     */
    Page<RefundView> list(String tenantId, @Nullable String customerId, @Nullable Refund.Status status,
                          @Nullable Instant from, @Nullable Instant to,
                          @Nullable String orderNo, @Nullable String payNo,
                          int page, int size) {
        int p = Math.max(0, page)
        int s = Math.min(Math.max(1, size), MAX_PAGE_SIZE)
        int offset = p * s
        String statusName = status?.name()
        String orderNoPattern = QueryParams.likeContains(orderNo, MAX_NO_QUERY, 'ORDER_NO_QUERY_TOO_LONG', '订单号搜索条件')
        String payNoPattern = QueryParams.likeContains(payNo, MAX_NO_QUERY, 'PAY_NO_QUERY_TOO_LONG', '支付单号搜索条件')
        Instant fromTime = from != null ? from : MIN_TIME
        Instant toTime = to != null ? to : MAX_TIME
        long total = refunds.countSearch(tenantId, customerId, statusName, fromTime, toTime, orderNoPattern, payNoPattern)
        List<Refund> rows = total == 0 ? [] : refunds.searchPage(tenantId, customerId, statusName,
                fromTime, toTime, orderNoPattern, payNoPattern, s, offset)
        Page.of(rows.collect { RefundView.of(it) }, p, s, total)
    }

    RefundView detail(String tenantId, String refundNo) {
        Refund r = refunds.findByTenantIdAndRefundNo(tenantId, refundNo).orElseThrow {
            new ApiException.NotFound("退款单 $refundNo 不存在", 'REFUND_NOT_FOUND')
        }
        RefundView.of(r)
    }
}
