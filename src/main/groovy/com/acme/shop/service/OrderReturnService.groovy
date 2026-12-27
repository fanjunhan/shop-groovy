package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.domain.OrderReturn
import com.acme.shop.dto.Page
import com.acme.shop.dto.ReturnView
import com.acme.shop.error.ApiException
import com.acme.shop.event.ReturnApproved
import com.acme.shop.event.ReturnRejected
import com.acme.shop.event.ReturnRequested
import com.acme.shop.payment.RefundService
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OrderReturnRepository
import com.acme.shop.service.outbox.OutboxAppender
import com.acme.shop.web.QueryParams
import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory

import java.time.Instant
import java.util.Locale
import java.util.UUID

/**
 * 售后退货退款（v4.7）：FULFILLED/COMPLETED 订单的全额退货申请、审批、收货与退款编排。
 *
 * <p>申请/审批/拒绝通过订单与退货单的条件 UPDATE 保证并发只成功一次；收货与重试退款
 * 交给 {@link RefundService#refundForReturn} 复用现有退款渠道调用、台账、outbox 与补偿任务。
 */
@CompileStatic
@Singleton
class OrderReturnService {

    private static final log = LoggerFactory.getLogger(OrderReturnService)
    private static final int MAX_REASON_LENGTH = 200
    private static final int MAX_TRACKING_NO_LENGTH = 64
    private static final int MAX_PAGE_SIZE = 100
    private static final int MAX_ORDER_NO_QUERY = 64
    private static final List<OrderReturn.Status> ACTIVE_STATUSES = [
            OrderReturn.Status.REQUESTED,
            OrderReturn.Status.APPROVED,
            OrderReturn.Status.RECEIVED,
            OrderReturn.Status.REFUNDING
    ]

    private final OrderReturnRepository returns
    private final OrderRepository orders
    private final RefundService refunds
    private final OutboxAppender outbox

    OrderReturnService(OrderReturnRepository returns, OrderRepository orders,
                       RefundService refunds, OutboxAppender outbox) {
        this.returns = returns
        this.orders = orders
        this.refunds = refunds
        this.outbox = outbox
    }

    /**
     * 订单归属用户或 ADMIN 发起退货申请：FULFILLED/COMPLETED → RETURN_REQUESTED。
     *
     * @param refundAmountCents 可选，申请退款金额（分）。null 或 0 表示全额退货退款；
     *                          > 0 时必须 <= 订单实付金额。部分退款用于退差价/小额补偿场景。
     */
    @Transactional
    ReturnView create(String tenantId, String orderNo, @Nullable String reason,
                      @Nullable Long refundAmountCents = null) {
        String why = reason?.trim() ? reason.trim() : 'USER_RETURN'
        if (why.length() > MAX_REASON_LENGTH) {
            throw new ApiException.BadRequest("退货原因不能超过 ${MAX_REASON_LENGTH} 个字符", 'RETURN_REASON_TOO_LONG')
        }
        Order order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        def latest = returns.findLatestByTenantIdAndOrderId(tenantId, order.id)
        if (latest.present && ACTIVE_STATUSES.contains(latest.get().status)) {
            throw new ApiException.Conflict("订单 $orderNo 已有进行中的退货单 ${latest.get().returnNo}",
                    'RETURN_ALREADY_EXISTS')
        }
        Order.Status previous = order.status
        if (previous != Order.Status.FULFILLED && previous != Order.Status.COMPLETED) {
            throw new ApiException.Conflict("订单 $orderNo 当前状态 $previous 不可申请退货", 'ORDER_NOT_RETURNABLE')
        }
        // 校验部分退款金额
        long orderTotal = order.totalCents
        long refundAmount = refundAmountCents != null ? refundAmountCents : 0L
        if (refundAmount < 0L) {
            throw new ApiException.BadRequest('退款金额不能为负数', 'REFUND_AMOUNT_NEGATIVE')
        }
        if (refundAmount > orderTotal) {
            throw new ApiException.BadRequest("退款金额 ${refundAmount} 超过订单金额 ${orderTotal}",
                    'REFUND_AMOUNT_EXCEEDS_ORDER')
        }
        // 部分退款金额必须大于 0
        if (refundAmountCents != null && refundAmountCents > 0 && refundAmountCents == orderTotal) {
            // 全额，走全额路径
            refundAmount = 0L
        }

        if (orders.transition(tenantId, order.id, previous, Order.Status.RETURN_REQUESTED, null) != 1) {
            throw new ApiException.Conflict("订单 $orderNo 状态已变化，无法申请退货", 'ORDER_NOT_RETURNABLE')
        }
        Instant now = Instant.now()
        String returnNo = generateReturnNo()
        OrderReturn saved = returns.save(new OrderReturn(
                tenantId: tenantId, returnNo: returnNo, orderId: order.id, orderNo: order.orderNo,
                customerId: order.customerId, status: OrderReturn.Status.REQUESTED,
                previousOrderStatus: previous, reason: why, createdAt: now, updatedAt: now,
                refundAmountCents: refundAmount == 0L ? null : refundAmount,
                orderAmountCents: orderTotal))
        outbox.append('RETURN', returnNo, new ReturnRequested(tenantId, returnNo, order.orderNo,
                order.customerId, why))
        log.info('return requested tenant={} returnNo={} orderNo={} previous={} refundAmount={}',
                tenantId, returnNo, orderNo, previous, refundAmount)
        ReturnView.of(saved)
    }

    /** ADMIN 批准退货：REQUESTED → APPROVED，订单 RETURN_REQUESTED → RETURN_APPROVED。 */
    @Transactional
    ReturnView approve(String tenantId, String returnNo) {
        OrderReturn ret = load(tenantId, returnNo)
        if (ret.status != OrderReturn.Status.REQUESTED) {
            throw new ApiException.Conflict("退货单 $returnNo 当前状态 ${ret.status}，仅 REQUESTED 可批准",
                    ret.status == OrderReturn.Status.APPROVED ? 'RETURN_ALREADY_APPROVED' : 'RETURN_STATE_INVALID')
        }
        Instant now = Instant.now()
        if (orders.transition(tenantId, ret.orderId, Order.Status.RETURN_REQUESTED,
                Order.Status.RETURN_APPROVED, null) != 1) {
            throw new ApiException.Conflict("退货单 $returnNo 对应订单状态已变化，无法批准", 'RETURN_STATE_CHANGED')
        }
        if (returns.markApproved(tenantId, ret.id, now) != 1) {
            throw new ApiException.Conflict("退货单 $returnNo 状态已变化，无法批准", 'RETURN_STATE_CHANGED')
        }
        outbox.append('RETURN', returnNo, new ReturnApproved(tenantId, returnNo, ret.orderNo, ret.customerId))
        log.info('return approved tenant={} returnNo={} orderNo={}', tenantId, returnNo, ret.orderNo)
        ReturnView.of(returns.findById(ret.id).orElse(ret))
    }

    /** ADMIN 拒绝退货：REQUESTED → REJECTED，订单恢复发起前状态（FULFILLED/COMPLETED）。 */
    @Transactional
    ReturnView reject(String tenantId, String returnNo, @Nullable String reason) {
        String why = reason?.trim() ? reason.trim() : 'ADMIN_REJECT'
        if (why.length() > MAX_REASON_LENGTH) {
            throw new ApiException.BadRequest("拒绝原因不能超过 ${MAX_REASON_LENGTH} 个字符", 'REJECT_REASON_TOO_LONG')
        }
        OrderReturn ret = load(tenantId, returnNo)
        if (ret.status != OrderReturn.Status.REQUESTED) {
            throw new ApiException.Conflict("退货单 $returnNo 当前状态 ${ret.status}，仅 REQUESTED 可拒绝",
                    'RETURN_STATE_INVALID')
        }
        Instant now = Instant.now()
        if (orders.transition(tenantId, ret.orderId, Order.Status.RETURN_REQUESTED,
                ret.previousOrderStatus, null) != 1) {
            throw new ApiException.Conflict("退货单 $returnNo 对应订单状态已变化，无法拒绝", 'RETURN_STATE_CHANGED')
        }
        if (returns.markRejected(tenantId, ret.id, why, now) != 1) {
            throw new ApiException.Conflict("退货单 $returnNo 状态已变化，无法拒绝", 'RETURN_STATE_CHANGED')
        }
        outbox.append('RETURN', returnNo, new ReturnRejected(tenantId, returnNo, ret.orderNo, ret.customerId, why))
        log.info('return rejected tenant={} returnNo={} orderNo={} reason={}', tenantId, returnNo, ret.orderNo, why)
        ReturnView.of(returns.findById(ret.id).orElse(ret))
    }

    /**
     * ADMIN 确认收到退货并触发退款：仅 APPROVED 可首次收货（重复调用已 REFUNDED 幂等返回）。
     * 渠道调用不放在本方法事务中，由 RefundService 按事务 A/渠道/事务 B 处理。
     */
    ReturnView receive(String tenantId, String returnNo, @Nullable String returnTrackingNo) {
        String tno = returnTrackingNo?.trim() ? returnTrackingNo.trim() : null
        if (tno != null && tno.length() > MAX_TRACKING_NO_LENGTH) {
            throw new ApiException.BadRequest("退货物流单号不能超过 ${MAX_TRACKING_NO_LENGTH} 个字符",
                    'RETURN_TRACKING_NO_TOO_LONG')
        }
        OrderReturn ret = load(tenantId, returnNo)
        if (ret.status == OrderReturn.Status.REFUNDED) {
            return ReturnView.of(ret)
        }
        if (ret.status == OrderReturn.Status.RECEIVED) {
            throw new ApiException.Conflict("退货单 $returnNo 已收货但退款失败，请调用重试退款", 'RETURN_REFUND_RETRY_REQUIRED')
        }
        if (ret.status != OrderReturn.Status.APPROVED) {
            throw new ApiException.Conflict("退货单 $returnNo 当前状态 ${ret.status}，仅 APPROVED 可收货",
                    'RETURN_NOT_RECEIVABLE')
        }
        refunds.refundForReturn(tenantId, returnNo, tno)
        ReturnView.of(load(tenantId, returnNo))
    }

    /** ADMIN 对已收货但退款失败的退货单重试退款（仅 RECEIVED；已 REFUNDED 幂等返回）。 */
    ReturnView retryRefund(String tenantId, String returnNo) {
        OrderReturn ret = load(tenantId, returnNo)
        if (ret.status == OrderReturn.Status.REFUNDED) {
            return ReturnView.of(ret)
        }
        if (ret.status == OrderReturn.Status.REFUNDING) {
            throw new ApiException.Conflict("退货单 $returnNo 正在退款处理中", 'RETURN_REFUND_IN_PROGRESS')
        }
        if (ret.status != OrderReturn.Status.RECEIVED) {
            throw new ApiException.Conflict("退货单 $returnNo 当前状态 ${ret.status}，仅 RECEIVED 可重试退款",
                    'RETURN_NOT_RETRYABLE')
        }
        refunds.refundForReturn(tenantId, returnNo, null)
        ReturnView.of(load(tenantId, returnNo))
    }

    ReturnView get(String tenantId, String returnNo) {
        ReturnView.of(load(tenantId, returnNo))
    }

    List<ReturnView> listByOrder(String tenantId, String orderNo) {
        returns.findByTenantIdAndOrderNoOrderByIdDesc(tenantId, orderNo).collect { ReturnView.of(it) }
    }

    Page<ReturnView> list(String tenantId, @Nullable String customerId, @Nullable OrderReturn.Status status,
                          @Nullable String orderNo, int page, int size) {
        int p = Math.max(0, page)
        int s = Math.min(Math.max(1, size), MAX_PAGE_SIZE)
        int offset = p * s
        String statusName = status?.name()
        String pattern = QueryParams.likeContains(orderNo, MAX_ORDER_NO_QUERY,
                'RETURN_ORDER_NO_QUERY_TOO_LONG', '订单号搜索条件')
        long total = returns.countSearch(tenantId, customerId, statusName, pattern)
        List<OrderReturn> rows = total == 0 ? [] : returns.searchPage(tenantId, customerId, statusName, pattern, s, offset)
        Page.of(rows.collect { ReturnView.of(it) }, p, s, total)
    }

    private OrderReturn load(String tenantId, String returnNo) {
        returns.findByTenantIdAndReturnNo(tenantId, returnNo).orElseThrow {
            new ApiException.NotFound("退货单 $returnNo 不存在", 'RETURN_NOT_FOUND')
        }
    }

    /** 退货单号与订单/支付/退款单号保持一致：全大写 ASCII，便于索引友好的模糊搜索。 */
    private static String generateReturnNo() {
        "RT${Instant.now().getEpochSecond()}${UUID.randomUUID().toString().replace('-', '').substring(0, 16).toUpperCase(Locale.ROOT)}"
    }
}
