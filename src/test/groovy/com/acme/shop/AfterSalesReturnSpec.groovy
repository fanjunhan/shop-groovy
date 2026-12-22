package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.domain.OrderReturn
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.ProductView
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.ReturnApproved
import com.acme.shop.event.ReturnReceived
import com.acme.shop.event.ReturnRefunded
import com.acme.shop.event.ReturnRejected
import com.acme.shop.event.ReturnRequested
import com.acme.shop.payment.PaymentLedger
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.Refund
import com.acme.shop.payment.RefundReconciliationJob
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.payment.channel.MockChannel
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OrderReturnRepository
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import com.acme.shop.service.CartService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderReturnService
import com.acme.shop.service.outbox.LocalOutboxRelay
import com.acme.shop.tenancy.TenantContext
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 售后退货退款（v4.7）验证：
 * 1. FULFILLED/COMPLETED 订单可申请退货，ADMIN 审批后收货触发渠道退款成功，订单/退货单 REFUNDED、库存回补、台账/事件/审计完整；
 * 2. 拒绝退货恢复订单原状态并可重新申请，校验权限、状态、原因/物流单号长度；
 * 3. 渠道退款失败时退货单回到 RECEIVED、订单 RETURN_RECEIVED，可重试退款成功且只回补一次库存；
 * 4. 悬挂 PENDING 的退货退款由补偿任务收敛并同步更新退货单状态。
 */
@MicronautTest(transactional = false)
class AfterSalesReturnSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject TenantContext tenantContext
    @Inject CartService cartService
    @Inject InventoryService inventory
    @Inject PaymentService payments
    @Inject PaymentRepository paymentRepo
    @Inject RefundRepository refundRepo
    @Inject OrderRepository orderRepo
    @Inject OrderReturnRepository returnRepo
    @Inject OrderReturnService returnService
    @Inject RefundReconciliationJob recoveryJob
    @Inject MockChannel mockChannel
    @Inject LocalOutboxRelay relay
    @Inject OutboxRepository outbox
    @Inject DomainEventBus eventBus

    LoginResponse admin
    ProductView product
    final String runId = UUID.randomUUID().toString().take(8)

    def setup() {
        outbox.deleteAll()
        (eventBus as DefaultDomainEventBus).reset()
        admin = login('admin', 'admin123')
        product = listCatalog(admin.token).first()
        def seeded = exchange(HttpRequest.POST("/api/inventory/${product.id}/seed", [total: 1000])
                .contentType(MediaType.APPLICATION_JSON_TYPE)
                .header('Authorization', "Bearer ${admin.token}"))
        assert seeded.status.code == 200
    }

    private LoginResponse newCustomer(String prefix) {
        String username = "${prefix}-${runId}-${UUID.randomUUID().toString().take(4)}"
        users.save(new TenantUser(TENANT, username, AuthService.hashPassword('pass123'), 'CUSTOMER'))
        login(username, 'pass123')
    }

    private LoginResponse login(String username, String password) {
        def req = new LoginRequest(tenantId: TENANT, username: username, password: password)
        httpClient.toBlocking().retrieve(HttpRequest.POST('/api/auth/login', req), LoginResponse)
    }

    private List<ProductView> listCatalog(String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET('/api/catalog').header('Authorization', "Bearer ${token}"),
                Argument.of(List, ProductView))
    }

    private HttpResponse<?> exchange(HttpRequest<?> req) {
        try {
            httpClient.toBlocking().exchange(req)
        } catch (HttpClientResponseException e) {
            e.response
        }
    }

    private int status(HttpRequest<?> req) {
        exchange(req).status.code
    }

    private Map getMap(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"), Map) as Map
    }

    private List<Map> getList(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"),
                Argument.of(List, Map)) as List<Map>
    }

    private Map postMap(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.POST(path.toString(), '').header('Authorization', "Bearer ${token}"), Map) as Map
    }

    private CreateOrderResponse createOrder(String customerId, String token, String key, int qty = 1) {
        tenantContext.runAs(TENANT) { cartService.clear(TENANT, customerId) }
        def add = HttpRequest.POST("/api/cart/${customerId}/items", new AddCartRequest(sku: product.sku, qty: qty))
                .header('Authorization', "Bearer ${token}")
        assert exchange(add).status.code in [200, 201]
        def req = HttpRequest.POST("/api/cart/${customerId}/orders",
                new CreateOrderRequest(customerId: customerId, idempotencyKey: key))
                .header('Authorization', "Bearer ${token}")
        httpClient.toBlocking().retrieve(req, CreateOrderResponse)
    }

    private void payOrder(CreateOrderResponse order) {
        tenantContext.runAs(TENANT) {
            def cr = payments.charge(TENANT, order.payNo)
            payments.onCallback(TENANT, new CallbackResult(
                    eventId: "EVT-${order.payNo}-SUCCESS", outTradeNo: order.payNo,
                    channelTradeNo: cr.channelTradeNo, status: 'SUCCESS',
                    amountCents: order.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: '{}', source: 'CALLBACK'))
        }
    }

    private List<PaymentLedger> ledgerOf(String payNo) {
        tenantContext.runAs(TENANT) {
            def p = paymentRepo.findByTenantIdAndPayNo(TENANT, payNo).get()
            payments.ledgerOf(TENANT, p.id)
        }
    }

    private int available() {
        tenantContext.runAs(TENANT) { inventory.available(TENANT, product.id) }
    }

    private CreateOrderResponse paidFulfilledOrder(LoginResponse user, String key, int qty = 1) {
        def order = createOrder(user.user.userId, user.token, key, qty)
        payOrder(order)
        def fulfilled = postMap("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-${runId}".toString(), admin.token)
        assert fulfilled.status == 'FULFILLED'
        order
    }

    def '用户申请退货 -> ADMIN 审批 -> 收货退款成功：状态/库存/台账/事件/审计完整且重复收货幂等'() {
        given:
        def ua = newCustomer('rt-ok')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rt-ok-${runId}".toString(), 2)
        payOrder(order)
        postMap("/admin/orders/${order.orderNo}/fulfill?trackingNo=SF-OK".toString(), admin.token)
        def completed = postMap("/api/orders/${order.orderNo}/confirm-receipt".toString(), ua.token)
        assert completed.status == 'COMPLETED'
        assert available() == before - 2

        when: '用户对 COMPLETED 订单申请退货'
        def created = postMap("/api/orders/${order.orderNo}/returns?reason=damaged".toString(), ua.token)
        def orderAfterRequest = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def returnsOfOrder = getList("/api/orders/${order.orderNo}/returns".toString(), ua.token)
        def secondRequest = status(HttpRequest.POST("/api/orders/${order.orderNo}/returns?reason=again".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        def confirmWhileReturn = status(HttpRequest.POST("/api/orders/${order.orderNo}/confirm-receipt".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        def refundWhileReturn = status(HttpRequest.POST("/api/orders/${order.orderNo}/refund?reason=x".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        def auditRequest = getMap("/admin/audit-logs?action=RETURN_REQUESTED&resourceId=${created.returnNo}".toString(), admin.token)

        then:
        created.status == 'REQUESTED'
        created.orderNo == order.orderNo
        created.customerId == ua.user.userId
        created.previousOrderStatus == 'COMPLETED'
        created.reason == 'damaged'
        orderAfterRequest.status == 'RETURN_REQUESTED'
        returnsOfOrder.size() == 1
        returnsOfOrder[0].returnNo == created.returnNo
        secondRequest == 409
        confirmWhileReturn == 409
        refundWhileReturn == 409
        auditRequest.total == 1
        auditRequest.items[0].actorRole == 'CUSTOMER'
        auditRequest.items[0].actorUserId == ua.user.userId
        auditRequest.items[0].detail.contains("orderNo=${order.orderNo}")

        when: 'ADMIN 批准退货并收货触发退款'
        def approved = postMap("/admin/returns/${created.returnNo}/approve".toString(), admin.token)
        def orderAfterApprove = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def auditApprove = getMap("/admin/audit-logs?action=RETURN_APPROVED&resourceId=${created.returnNo}".toString(), admin.token)
        def received = postMap("/admin/returns/${created.returnNo}/receive?returnTrackingNo=RTN-1001".toString(), admin.token)
        def orderFinal = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def refunds = getList("/api/orders/${order.orderNo}/refunds".toString(), ua.token)
        def returnDetail = getMap("/api/returns/${created.returnNo}".toString(), ua.token)
        def auditReceived = getMap("/admin/audit-logs?action=RETURN_RECEIVED&resourceId=${created.returnNo}".toString(), admin.token)
        def ledger = ledgerOf(order.payNo)
        relay.drain(50)
        int afterRefund = available()

        then: '审批后状态正确'
        approved.status == 'APPROVED'
        approved.approvedAtEpochMilli > 0
        orderAfterApprove.status == 'RETURN_APPROVED'
        auditApprove.total == 1
        auditApprove.items[0].actorRole == 'ADMIN'

        and: '收货退款成功，订单/退货单 REFUNDED，退款单关联退货单号'
        received.status == 'REFUNDED'
        received.refundNo != null
        received.returnTrackingNo == 'RTN-1001'
        received.receivedAtEpochMilli > 0
        received.refundedAtEpochMilli > 0
        orderFinal.status == 'REFUNDED'
        refunds.size() == 1
        refunds[0].refundNo == received.refundNo
        refunds[0].returnNo == created.returnNo
        refunds[0].status == 'SUCCEEDED'
        refunds[0].amountCents == order.totalCents
        returnDetail.status == 'REFUNDED'
        returnDetail.reason == 'damaged'
        auditReceived.total == 1
        auditReceived.items[0].detail.contains("status=REFUNDED")
        auditReceived.items[0].detail.contains("refundNo=${received.refundNo}")

        and: '库存回补到下单前，台账与事件完整'
        afterRefund == before
        ledger.count { it.action == PaymentLedger.Action.REFUND_REQUESTED } == 1
        ledger.count { it.action == PaymentLedger.Action.REFUNDED } == 1
        ledger.find { it.action == PaymentLedger.Action.REFUNDED }.source == 'RETURN'
        (eventBus.published() as List).count { it instanceof ReturnRequested && it.returnNo == created.returnNo } == 1
        (eventBus.published() as List).count { it instanceof ReturnApproved && it.returnNo == created.returnNo } == 1
        (eventBus.published() as List).count { it instanceof ReturnReceived && it.returnNo == created.returnNo } == 1
        (eventBus.published() as List).count {
            it instanceof ReturnRefunded && it.returnNo == created.returnNo && it.refundNo == received.refundNo
        } == 1

        when: '重复收货幂等：不产生新退款、不重复回补库存'
        def repeat = postMap("/admin/returns/${created.returnNo}/receive".toString(), admin.token)
        def refundsAfterRepeat = getList("/api/orders/${order.orderNo}/refunds".toString(), ua.token)
        int afterRepeat = available()

        then:
        repeat.status == 'REFUNDED'
        repeat.refundNo == received.refundNo
        refundsAfterRepeat.size() == 1
        afterRepeat == before
        (eventBus.published() as List).count { it instanceof ReturnRefunded } == 1
    }

    def '拒绝退货恢复原订单状态并可重新申请；权限/状态/原因与物流单号校验'() {
        given:
        def ua = newCustomer('rt-rej')
        def ub = newCustomer('rt-oth')
        def operator = login('operator', 'operator123')
        def order = paidFulfilledOrder(ua, "rt-rej-${runId}".toString())
        def paidOnly = createOrder(ua.user.userId, ua.token, "rt-paid-${runId}".toString())
        payOrder(paidOnly)

        when: '非发货订单、非归属用户和超长原因被拒绝'
        int notReturnable = status(HttpRequest.POST("/api/orders/${paidOnly.orderNo}/returns?reason=x".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int otherRequest = status(HttpRequest.POST("/api/orders/${order.orderNo}/returns?reason=x".toString(), '')
                .header('Authorization', "Bearer ${ub.token}"))
        int longReason = status(HttpRequest.POST("/api/orders/${order.orderNo}/returns?reason=${'x' * 201}".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        notReturnable == 409
        otherRequest == 403
        longReason == 400

        when: '发起退货后 ADMIN 拒绝，订单恢复 FULFILLED'
        def created = postMap("/api/orders/${order.orderNo}/returns?reason=size-not-fit".toString(), ua.token)
        int otherDetail = status(HttpRequest.GET("/api/returns/${created.returnNo}".toString())
                .header('Authorization', "Bearer ${ub.token}"))
        int customerApprove = status(HttpRequest.POST("/admin/returns/${created.returnNo}/approve".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        int operatorApprove = status(HttpRequest.POST("/admin/returns/${created.returnNo}/approve".toString(), '')
                .header('Authorization', "Bearer ${operator.token}"))
        int longReject = status(HttpRequest.POST("/admin/returns/${created.returnNo}/reject?reason=${'r' * 201}".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        def rejected = postMap("/admin/returns/${created.returnNo}/reject?reason=no-receipt".toString(), admin.token)
        def orderRestored = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        int approveRejected = status(HttpRequest.POST("/admin/returns/${created.returnNo}/approve".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        int receiveRejected = status(HttpRequest.POST("/admin/returns/${created.returnNo}/receive".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        def auditReject = getMap("/admin/audit-logs?action=RETURN_REJECTED&resourceId=${created.returnNo}".toString(), admin.token)

        then:
        created.status == 'REQUESTED'
        otherDetail == 403
        customerApprove == 403
        operatorApprove == 403
        longReject == 400
        rejected.status == 'REJECTED'
        rejected.rejectReason == 'no-receipt'
        rejected.rejectedAtEpochMilli > 0
        orderRestored.status == 'FULFILLED'
        approveRejected == 409
        receiveRejected == 409
        auditReject.total == 1

        when: '拒绝后可重新申请 -> 批准 -> 收货；校验物流单号长度与列表筛选'
        def second = postMap("/api/orders/${order.orderNo}/returns?reason=second-try".toString(), ua.token)
        def approved = postMap("/admin/returns/${second.returnNo}/approve".toString(), admin.token)
        int longTracking = status(HttpRequest.POST("/admin/returns/${second.returnNo}/receive?returnTrackingNo=${'T' * 65}".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        def approvedList = getMap("/api/returns?status=APPROVED&orderNo=${order.orderNo}".toString(), ua.token)
        def otherList = getMap("/api/returns".toString(), ub.token)
        def adminList = getMap("/api/returns?orderNo=${order.orderNo}&customerId=${ua.user.userId}".toString(), admin.token)
        relay.drain(50)

        then:
        second.returnNo != created.returnNo
        second.status == 'REQUESTED'
        approved.status == 'APPROVED'
        longTracking == 400
        approvedList.total == 1
        approvedList.items[0].returnNo == second.returnNo
        otherList.total == 0
        adminList.total == 2
        adminList.items*.returnNo.containsAll([created.returnNo, second.returnNo])
        adminList.items*.status.containsAll(['REJECTED', 'APPROVED'])
        adminList.items*.customerId.every { it == ua.user.userId }
        (eventBus.published() as List).count { it instanceof ReturnRejected && it.returnNo == created.returnNo } == 1
        (eventBus.published() as List).count { it instanceof ReturnApproved && it.returnNo == second.returnNo } == 1
    }

    def '渠道退款失败：退货单回到 RECEIVED、订单 RETURN_RECEIVED，可重试成功且库存只回补一次'() {
        given:
        def ua = newCustomer('rt-fail')
        int before = available()
        def order = paidFulfilledOrder(ua, "rt-fail-${runId}".toString(), 2)
        def created = postMap("/api/orders/${order.orderNo}/returns?reason=defective".toString(), ua.token)
        postMap("/admin/returns/${created.returnNo}/approve".toString(), admin.token)
        mockChannel.failNextRefund()

        when: '首次收货渠道拒绝退款'
        def failed = postMap("/admin/returns/${created.returnNo}/receive?returnTrackingNo=RT-FAIL".toString(), admin.token)
        def orderFailed = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def refundsFailed = getList("/api/orders/${order.orderNo}/refunds".toString(), ua.token)
        def ledgerFailed = ledgerOf(order.payNo)
        int afterFail = available()
        def retryReceive = status(HttpRequest.POST("/admin/returns/${created.returnNo}/receive".toString(), '')
                .header('Authorization', "Bearer ${admin.token}"))
        relay.drain(50)

        then:
        failed.status == 'RECEIVED'
        failed.refundNo != null
        failed.failureMessage.contains('mock refund rejected')
        failed.receivedAtEpochMilli > 0
        failed.refundedAtEpochMilli == null
        orderFailed.status == 'RETURN_RECEIVED'
        refundsFailed.size() == 1
        refundsFailed[0].status == 'FAILED'
        refundsFailed[0].returnNo == created.returnNo
        afterFail == before - 2
        retryReceive == 409
        ledgerFailed.count { it.action == PaymentLedger.Action.REFUND_FAILED } == 1
        ledgerFailed.count { it.action == PaymentLedger.Action.REFUNDED } == 0
        (eventBus.published() as List).count { it instanceof ReturnReceived && it.returnNo == created.returnNo } == 1
        (eventBus.published() as List).count { it instanceof ReturnRefunded } == 0

        when: '重试退款成功'
        def retried = postMap("/admin/returns/${created.returnNo}/retry-refund".toString(), admin.token)
        def orderFinal = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def refundsFinal = getList("/api/orders/${order.orderNo}/refunds".toString(), ua.token)
        def ledgerFinal = ledgerOf(order.payNo)
        relay.drain(50)
        int afterRetry = available()
        def repeatRetry = postMap("/admin/returns/${created.returnNo}/retry-refund".toString(), admin.token)

        then:
        retried.status == 'REFUNDED'
        retried.refundNo != null
        retried.refundNo != failed.refundNo
        retried.failureMessage == null
        retried.refundedAtEpochMilli > 0
        orderFinal.status == 'REFUNDED'
        refundsFinal.size() == 2
        refundsFinal.count { it.status == 'FAILED' } == 1
        refundsFinal.count { it.status == 'SUCCEEDED' } == 1
        ledgerFinal.count { it.action == PaymentLedger.Action.REFUND_REQUESTED } == 2
        ledgerFinal.count { it.action == PaymentLedger.Action.REFUND_FAILED } == 1
        ledgerFinal.count { it.action == PaymentLedger.Action.REFUNDED } == 1
        afterRetry == before
        (eventBus.published() as List).count {
            it instanceof ReturnRefunded && it.returnNo == created.returnNo && it.refundNo == retried.refundNo
        } == 1
        (eventBus.published() as List).count { it instanceof ReturnReceived && it.returnNo == created.returnNo } == 1
        repeatRetry.status == 'REFUNDED'
        repeatRetry.refundNo == retried.refundNo
        available() == before
    }

    def '并发收货只有一个成功且只产生一条成功退款与一次库存回补'() {
        given:
        def ua = newCustomer('rt-conc')
        int before = available()
        def order = paidFulfilledOrder(ua, "rt-conc-${runId}".toString(), 2)
        def created = postMap("/api/orders/${order.orderNo}/returns?reason=concurrent".toString(), ua.token)
        postMap("/admin/returns/${created.returnNo}/approve".toString(), admin.token)

        when: '4 个线程同时确认收货'
        def pool = Executors.newFixedThreadPool(4)
        def start = new CountDownLatch(1)
        def futures = (1..4).collect {
            pool.submit({
                start.await()
                try {
                    return returnService.receive(TENANT, created.returnNo, 'RT-CONC')
                } catch (Throwable t) {
                    return t
                }
            } as Callable)
        }
        start.countDown()
        def results = futures.collect { it.get(30, TimeUnit.SECONDS) }
        pool.shutdownNow()
        def returnAfter = getMap("/api/returns/${created.returnNo}".toString(), ua.token)
        def orderAfter = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def refunds = getList("/api/orders/${order.orderNo}/refunds".toString(), ua.token)
        relay.drain(50)
        int afterConcurrent = available()

        then:
        results.count { it instanceof com.acme.shop.dto.ReturnView && it.status == 'REFUNDED' } >= 1
        results.findAll { it instanceof Throwable }.every { it instanceof com.acme.shop.error.ApiException.Conflict }
        returnAfter.status == 'REFUNDED'
        orderAfter.status == 'REFUNDED'
        refunds.size() == 1
        refunds[0].status == 'SUCCEEDED'
        refunds[0].returnNo == created.returnNo
        afterConcurrent == before
        (eventBus.published() as List).count { it instanceof ReturnReceived && it.returnNo == created.returnNo } == 1
        (eventBus.published() as List).count {
            it instanceof ReturnRefunded && it.returnNo == created.returnNo && it.refundNo == refunds[0].refundNo
        } == 1
    }

    def '超时 PENDING 售后退款由补偿任务收敛并同步更新退货单与订单'() {
        given:
        def ua = newCustomer('rt-rec')
        int before = available()
        def order = paidFulfilledOrder(ua, "rt-rec-${runId}".toString(), 1)
        def created = postMap("/api/orders/${order.orderNo}/returns?reason=stuck".toString(), ua.token)
        postMap("/admin/returns/${created.returnNo}/approve".toString(), admin.token)
        String stuckRefundNo = "RF-RET-STUCK-${runId}"
        tenantContext.runAs(TENANT) {
            def o = orderRepo.findByTenantIdAndOrderNo(TENANT, order.orderNo).get()
            def r = returnRepo.findByTenantIdAndReturnNo(TENANT, created.returnNo).get()
            def p = paymentRepo.findByTenantIdAndPayNo(TENANT, order.payNo).get()
            assert orderRepo.transition(TENANT, o.id, Order.Status.RETURN_APPROVED, Order.Status.REFUNDING, null) == 1
            assert returnRepo.markRefunding(TENANT, r.id, OrderReturn.Status.APPROVED, stuckRefundNo,
                    'RT-STUCK', Instant.now()) == 1
            refundRepo.save(new Refund(tenantId: TENANT, refundNo: stuckRefundNo, orderId: o.id, orderNo: o.orderNo,
                    paymentId: p.id, payNo: p.payNo, customerId: ua.user.userId,
                    amountCents: p.payAmountCents, currency: p.currency, channel: p.channel,
                    status: Refund.Status.PENDING, reason: 'stuck-return', returnNo: created.returnNo))
        }

        when: '补偿任务扫描超过宽限期的 PENDING 退款单'
        int settled = recoveryJob.recoverBefore(Instant.now().plusSeconds(5))
        def returnAfter = getMap("/api/returns/${created.returnNo}".toString(), ua.token)
        def orderAfter = getMap("/api/orders/${order.orderNo}".toString(), ua.token)
        def refunds = getList("/api/orders/${order.orderNo}/refunds".toString(), ua.token)
        def ledger = ledgerOf(order.payNo)
        relay.drain(50)
        int afterRecover = available()

        then:
        settled == 1
        returnAfter.status == 'REFUNDED'
        returnAfter.refundNo == stuckRefundNo
        returnAfter.refundedAtEpochMilli > 0
        orderAfter.status == 'REFUNDED'
        refunds.size() == 1
        refunds[0].status == 'SUCCEEDED'
        refunds[0].returnNo == created.returnNo
        ledger.count { it.action == PaymentLedger.Action.REFUNDED } == 1
        afterRecover == before
        (eventBus.published() as List).count {
            it instanceof ReturnRefunded && it.returnNo == created.returnNo && it.refundNo == stuckRefundNo
        } == 1
    }
}
