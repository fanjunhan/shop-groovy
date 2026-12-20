package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.AddCartRequest
import com.acme.shop.dto.CreateOrderRequest
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.LoginResponse
import com.acme.shop.dto.ProductView
import com.acme.shop.dto.RefundView
import com.acme.shop.error.ApiException
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.payment.PaymentLedger
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.Refund
import com.acme.shop.payment.RefundReconciliationJob
import com.acme.shop.payment.RefundService
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.payment.repo.PaymentRepository
import com.acme.shop.payment.repo.RefundRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import com.acme.shop.service.CartService
import com.acme.shop.service.InventoryService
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 售后退款闭环（v3.7）验证：
 * 1. PAID 订单全额退款成功：订单 REFUNDED、退款单 SUCCEEDED、库存回补、台账与事件完整；
 * 2. 重复退款幂等：返回同一退款单，不重复回补库存/写台账/发事件；
 * 3. 归属与状态校验：跨用户 403、未支付 409、原因过长 400、ADMIN 可代退款；
 * 4. 渠道失败回滚：退款单 FAILED、订单回滚 PAID，可重试成功；
 * 5. 并发退款：同一订单只产生一条成功退款与一次库存回补。
 */
@MicronautTest(transactional = false)
class RefundFlowSpec extends Specification {

    private static final String TENANT = 'acme-corp'

    @Inject @Client('/') HttpClient httpClient
    @Inject TenantUserRepository users
    @Inject TenantContext tenantContext
    @Inject InventoryService inventory
    @Inject CartService cartService
    @Inject PaymentService payments
    @Inject PaymentRepository paymentRepo
    @Inject RefundService refunds
    @Inject RefundRepository refundRepo
    @Inject OrderRepository orderRepo
    @Inject RefundReconciliationJob recoveryJob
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
        def resp = httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"), Map)
        resp as Map
    }

    private List<Map> getList(String path, String token) {
        httpClient.toBlocking().retrieve(
                HttpRequest.GET(path).header('Authorization', "Bearer ${token}"),
                Argument.of(List, Map)) as List<Map>
    }

    private Map postMap(String path, String token) {
        def resp = httpClient.toBlocking().retrieve(
                HttpRequest.POST(path.toString(), '').header('Authorization', "Bearer ${token}"), Map)
        resp as Map
    }

    private CreateOrderResponse createOrder(String customerId, String token, String key, int qty = 1) {
        // H2 原生 cart_item 表不随实体 schema 重建，跨 Spec 可能残留同 customerId 的旧购物车行
        tenantContext.runAs(TENANT) { cartService.clear(TENANT, customerId) }
        def add = HttpRequest.POST("/api/cart/${customerId}/items", new AddCartRequest(sku: product.sku, qty: qty))
                .header('Authorization', "Bearer ${token}")
        assert exchange(add).status.code in [200, 201]
        def req = HttpRequest.POST("/api/cart/${customerId}/orders",
                new CreateOrderRequest(customerId: customerId, idempotencyKey: key))
                .header('Authorization', "Bearer ${token}")
        httpClient.toBlocking().retrieve(req, CreateOrderResponse)
    }

    /** 走真实支付入账路径（charge + 回调裁决），把订单推进到 PAID。 */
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

    /** 模拟「事务 A 已提交、事务 B 未执行或进程崩溃」的悬挂状态：订单 REFUNDING + PENDING 退款单。 */
    private Refund createStuckRefund(CreateOrderResponse order, String customerId, String reason, String refundNo) {
        tenantContext.runAs(TENANT) {
            def o = orderRepo.findByTenantIdAndOrderNo(TENANT, order.orderNo).get()
            def p = paymentRepo.findByTenantIdAndPayNo(TENANT, order.payNo).get()
            assert orderRepo.transition(TENANT, o.id, Order.Status.PAID, Order.Status.REFUNDING, null) == 1
            refundRepo.save(new Refund(tenantId: TENANT, refundNo: refundNo, orderId: o.id, orderNo: o.orderNo,
                    paymentId: p.id, payNo: p.payNo, customerId: customerId, amountCents: p.payAmountCents,
                    currency: p.currency, channel: p.channel, status: Refund.Status.PENDING, reason: reason))
        }
    }

    def '全额退款成功：订单 REFUNDED、退款单 SUCCEEDED、库存回补、台账与事件完整'() {
        given:
        def ua = newCustomer('rf-ok')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-ok-${runId}", 2)
        payOrder(order)
        int afterPay = available()

        when:
        def refund = postMap("/api/orders/${order.orderNo}/refund?reason=quality-issue", ua.token)
        def detail = getMap("/api/orders/${order.orderNo}", ua.token)
        def payment = getMap("/api/payments/${order.payNo}", ua.token)
        def list = getList("/api/orders/${order.orderNo}/refunds", ua.token)
        def auditLogs = getMap("/admin/audit-logs?action=refund_created&resourceId=${refund.refundNo}", admin.token)
        def ledger = ledgerOf(order.payNo)
        relay.drain(50)
        int afterRefund = available()

        then:
        afterPay == before - 2
        refund.refundNo != null
        refund.status == 'SUCCEEDED'
        refund.orderNo == order.orderNo
        refund.payNo == order.payNo
        refund.amountCents == order.totalCents
        refund.currency == 'CNY'
        refund.channel == 'MOCK'
        refund.reason == 'quality-issue'
        refund.channelRefundNo != null

        and: '订单已 REFUNDED，支付单保持 PAID（钱曾到账，由退款单记录退还）'
        detail.status == 'REFUNDED'
        payment.status == 'PAID'

        and: '库存按预留精确回补'
        afterRefund == before

        and: '退款记录可查'
        list.size() == 1
        list[0].refundNo == refund.refundNo

        and: '退款发起写入审计日志'
        auditLogs.total == 1
        auditLogs.items[0].action == 'REFUND_CREATED'
        auditLogs.items[0].actorRole == 'CUSTOMER'
        auditLogs.items[0].actorUserId == ua.user.userId
        auditLogs.items[0].detail.contains("status=SUCCEEDED")

        and: '台账含 REFUND_REQUESTED 与 REFUNDED'
        ledger.count { it.action == PaymentLedger.Action.REFUND_REQUESTED } == 1
        ledger.count { it.action == PaymentLedger.Action.REFUNDED } == 1
        ledger.find { it.action == PaymentLedger.Action.REFUNDED }.amountCents == order.totalCents

        and: 'refund.succeeded 事件已发出'
        (eventBus.published() as List).any {
            it.class.simpleName == 'RefundSucceeded' && it.refundNo == refund.refundNo && it.orderNo == order.orderNo
        }
    }

    def '重复退款幂等：返回同一退款单，不重复回补库存、台账与事件'() {
        given:
        def ua = newCustomer('rf-idem')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-idem-${runId}", 1)
        payOrder(order)
        def first = postMap("/api/orders/${order.orderNo}/refund", ua.token)
        int afterFirst = available()

        when:
        def second = postMap("/api/orders/${order.orderNo}/refund", ua.token)
        int afterSecond = available()
        def list = getList("/api/orders/${order.orderNo}/refunds", ua.token)
        def ledger = ledgerOf(order.payNo)
        relay.drain(50)

        then:
        first.status == 'SUCCEEDED'
        second.status == 'SUCCEEDED'
        second.refundNo == first.refundNo
        afterFirst == before
        afterSecond == before
        list.size() == 1
        ledger.count { it.action == PaymentLedger.Action.REFUNDED } == 1
        (eventBus.published() as List).count { it.class.simpleName == 'RefundSucceeded' } == 1
    }

    def '跨用户退款 403，未支付 409，原因过长 400，ADMIN 可代退款'() {
        given:
        def ua = newCustomer('rf-gu')
        def ub = newCustomer('rf-gv')
        def order = createOrder(ua.user.userId, ua.token, "rf-guard-${runId}", 1)

        when: '未支付订单不可退款；他人无权退款；超长原因被拒'
        def unpaid = status(HttpRequest.POST("/api/orders/${order.orderNo}/refund".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))
        def other = status(HttpRequest.POST("/api/orders/${order.orderNo}/refund".toString(), '')
                .header('Authorization', "Bearer ${ub.token}"))
        def otherList = status(HttpRequest.GET("/api/orders/${order.orderNo}/refunds")
                .header('Authorization', "Bearer ${ub.token}"))
        def longReason = status(HttpRequest.POST("/api/orders/${order.orderNo}/refund?reason=${'x' * 201}".toString(), '')
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        unpaid == 409
        other == 403
        otherList == 403
        longReason == 400

        when: '支付后由 ADMIN 代退款'
        payOrder(order)
        def refunded = postMap("/api/orders/${order.orderNo}/refund?reason=OPS_REFUND", admin.token)
        def adminList = getList("/api/orders/${order.orderNo}/refunds", admin.token)

        then:
        refunded.status == 'SUCCEEDED'
        refunded.reason == 'OPS_REFUND'
        adminList*.refundNo == [refunded.refundNo]
    }

    def '渠道退款失败：订单回滚 PAID、退款单 FAILED，可重试成功'() {
        given:
        def ua = newCustomer('rf-fail')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-fail-${runId}", 1)
        payOrder(order)

        when: '渠道拒绝退款'
        def failed = postMap("/api/orders/${order.orderNo}/refund?reason=channel-FAIL", ua.token)
        def afterFail = getMap("/api/orders/${order.orderNo}", ua.token)
        def listAfterFail = getList("/api/orders/${order.orderNo}/refunds", ua.token)
        def ledgerAfterFail = ledgerOf(order.payNo)

        then:
        failed.status == 'FAILED'
        failed.failureMessage.contains('mock refund rejected')
        failed.channelRefundNo == null
        afterFail.status == 'PAID'
        available() == before - 1
        listAfterFail.size() == 1
        ledgerAfterFail.count { it.action == PaymentLedger.Action.REFUND_FAILED } == 1
        ledgerAfterFail.count { it.action == PaymentLedger.Action.REFUNDED } == 0

        when: '换原因重试'
        def retried = postMap("/api/orders/${order.orderNo}/refund?reason=retry-ok", ua.token)
        relay.drain(50)

        then:
        retried.status == 'SUCCEEDED'
        retried.refundNo != failed.refundNo
        getMap("/api/orders/${order.orderNo}", ua.token).status == 'REFUNDED'
        available() == before
        getList("/api/orders/${order.orderNo}/refunds", ua.token).size() == 2
        ledgerOf(order.payNo).count { it.action == PaymentLedger.Action.REFUNDED } == 1
        (eventBus.published() as List).count { it.class.simpleName == 'RefundFailed' } == 1
        (eventBus.published() as List).count { it.class.simpleName == 'RefundSucceeded' } == 1
    }

    def '超时 PENDING 退款由补偿任务收敛为成功并完成库存/台账/事件'() {
        given:
        def ua = newCustomer('rf-rec')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-rec-${runId}", 1)
        payOrder(order)
        String refundNo = "RF-STUCK-OK-${runId}"
        createStuckRefund(order, ua.user.userId, 'stuck-ok', refundNo)

        when: '宽限期内的 PENDING 不会被提前处理'
        int early = recoveryJob.recover()

        then:
        early == 0
        getMap("/api/orders/${order.orderNo}", ua.token).status == 'REFUNDING'
        getList("/api/orders/${order.orderNo}/refunds", ua.token)[0].status == 'PENDING'

        when: '超过宽限期后补偿任务按同一 refundNo 幂等重试并收敛'
        int settled = recoveryJob.recoverBefore(Instant.now().plusSeconds(5))
        def detail = getMap("/api/orders/${order.orderNo}", ua.token)
        def refundsList = getList("/api/orders/${order.orderNo}/refunds", ua.token)
        def repeated = postMap("/api/orders/${order.orderNo}/refund", ua.token)
        def ledger = ledgerOf(order.payNo)
        relay.drain(50)

        then:
        settled == 1
        detail.status == 'REFUNDED'
        refundsList.size() == 1
        refundsList[0].refundNo == refundNo
        refundsList[0].status == 'SUCCEEDED'
        refundsList[0].channelRefundNo != null
        repeated.refundNo == refundNo
        available() == before
        ledger.count { it.action == PaymentLedger.Action.REFUNDED } == 1
        (eventBus.published() as List).count {
            it.class.simpleName == 'RefundSucceeded' && it.refundNo == refundNo
        } == 1
    }

    def '超时 PENDING 退款渠道失败时补偿任务回滚订单为 PAID 且可重试成功'() {
        given:
        def ua = newCustomer('rf-recf')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-recf-${runId}", 1)
        payOrder(order)
        createStuckRefund(order, ua.user.userId, 'channel-FAIL', "RF-STUCK-FAIL-${runId}")

        when:
        int settled = recoveryJob.recoverBefore(Instant.now().plusSeconds(5))
        def refundsList = getList("/api/orders/${order.orderNo}/refunds", ua.token)
        def afterFail = getMap("/api/orders/${order.orderNo}", ua.token)
        def ledgerAfterFail = ledgerOf(order.payNo)
        relay.drain(50)

        then:
        settled == 1
        refundsList.size() == 1
        refundsList[0].status == 'FAILED'
        refundsList[0].failureMessage.contains('mock refund rejected')
        afterFail.status == 'PAID'
        available() == before - 1
        ledgerAfterFail.count { it.action == PaymentLedger.Action.REFUND_FAILED } == 1
        ledgerAfterFail.count { it.action == PaymentLedger.Action.REFUNDED } == 0
        (eventBus.published() as List).count { it.class.simpleName == 'RefundFailed' } == 1

        when: '回滚后重新发起退款'
        def retried = postMap("/api/orders/${order.orderNo}/refund?reason=retry-ok", ua.token)

        then:
        retried.status == 'SUCCEEDED'
        getMap("/api/orders/${order.orderNo}", ua.token).status == 'REFUNDED'
        available() == before
    }

    def '超长渠道退款报文被截断到列宽内且退款成功'() {
        given:
        def ua = newCustomer('rf-long')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-long-${runId}", 1)
        payOrder(order)

        expect: '截断函数保证总长不超过上限，重复截断幂等'
        PaymentLedger.truncate('x' * 5000, 2000).length() == 2000
        PaymentLedger.truncate('x' * 5000, 2000).endsWith('...[truncated]')
        PaymentLedger.truncate(PaymentLedger.truncate('x' * 5000, 2000), 2000).length() == 2000
        PaymentLedger.truncate('short', 2000) == 'short'
        PaymentLedger.truncate(null, 2000) == null

        when: '渠道返回超过 2000 字符的原始报文'
        def refund = postMap("/api/orders/${order.orderNo}/refund?reason=LONG-payload", ua.token)
        def ledger = ledgerOf(order.payNo)
        def detail = getMap("/api/orders/${order.orderNo}", ua.token)

        then:
        refund.status == 'SUCCEEDED'
        detail.status == 'REFUNDED'
        available() == before
        def refundedLedger = ledger.find { it.action == PaymentLedger.Action.REFUNDED }
        refundedLedger != null
        refundedLedger.rawPayload.length() == 2000
        refundedLedger.rawPayload.endsWith('...[truncated]')
    }

    def '支付单列表支持状态、渠道、单号与时间筛选，普通用户仅看自己'() {
        given:
        def ua = newCustomer('pq-a')
        def ub = newCustomer('pq-b')
        def aPaid = createOrder(ua.user.userId, ua.token, "pq-${runId}-a1", 1)
        payOrder(aPaid)
        def aPending = createOrder(ua.user.userId, ua.token, "pq-${runId}-a2", 1)
        def bPaid = createOrder(ub.user.userId, ub.token, "pq-${runId}-b1", 1)
        payOrder(bPaid)
        long future = Instant.now().plusSeconds(3600).toEpochMilli()

        when:
        def paid = getMap('/api/payments?status=paid', ua.token)
        def pending = getMap('/api/payments?status=PENDING', ua.token)
        def byChannel = getMap('/api/payments?channel=mock&size=50', ua.token)
        def byPayNo = getMap("/api/payments?payNo=${aPaid.payNo.toLowerCase()}", ua.token)
        def byOrderNo = getMap("/api/payments?orderNo=${aPaid.orderNo}", ua.token)
        def inWindow = getMap("/api/payments?from=0&to=${future}&size=50", ua.token)
        def afterWindow = getMap("/api/payments?from=${future}", ua.token)
        def wildcard = getMap('/api/payments?payNo=%25', ua.token)
        def adminFiltered = getMap("/api/payments?customerId=${ub.user.userId}", admin.token)
        int cross = status(HttpRequest.GET("/api/payments?customerId=${ub.user.userId}")
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        paid.total == 1
        paid.items[0].payNo == aPaid.payNo
        paid.items[0].status == 'PAID'
        pending.total == 1
        pending.items[0].payNo == aPending.payNo
        byChannel.total == 2
        byPayNo.total == 1
        byPayNo.items[0].payNo == aPaid.payNo
        byOrderNo.total == 1
        byOrderNo.items[0].orderNo == aPaid.orderNo
        inWindow.total == 2
        afterWindow.total == 0
        wildcard.total == 0
        adminFiltered.total == 1
        adminFiltered.items[0].payNo == bPaid.payNo
        cross == 403

        when: '非法筛选参数返回 400'
        int badStatus = status(HttpRequest.GET('/api/payments?status=NOPE')
                .header('Authorization', "Bearer ${ua.token}"))
        int badTime = status(HttpRequest.GET('/api/payments?from=not-a-time')
                .header('Authorization', "Bearer ${ua.token}"))
        int badRange = status(HttpRequest.GET("/api/payments?from=${future}&to=0")
                .header('Authorization', "Bearer ${ua.token}"))
        int longPayNo = status(HttpRequest.GET("/api/payments?payNo=${'x' * 65}")
                .header('Authorization', "Bearer ${ua.token}"))
        int longChannel = status(HttpRequest.GET("/api/payments?channel=${'c' * 25}")
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        badStatus == 400
        badTime == 400
        badRange == 400
        longPayNo == 400
        longChannel == 400
    }

    def '退款单列表与详情支持筛选、归属校验与参数校验'() {
        given:
        def ua = newCustomer('rq-a')
        def ub = newCustomer('rq-b')
        def aOk = createOrder(ua.user.userId, ua.token, "rq-${runId}-a1", 1)
        payOrder(aOk)
        def aRefund = postMap("/api/orders/${aOk.orderNo}/refund?reason=ok-a", ua.token)
        def aFailOrder = createOrder(ua.user.userId, ua.token, "rq-${runId}-a2", 1)
        payOrder(aFailOrder)
        def aFailed = postMap("/api/orders/${aFailOrder.orderNo}/refund?reason=channel-FAIL", ua.token)
        def bOk = createOrder(ub.user.userId, ub.token, "rq-${runId}-b1", 1)
        payOrder(bOk)
        def bRefund = postMap("/api/orders/${bOk.orderNo}/refund?reason=ok-b", ub.token)
        long future = Instant.now().plusSeconds(3600).toEpochMilli()

        when:
        def mine = getMap('/api/refunds?size=50', ua.token)
        def succeeded = getMap('/api/refunds?status=succeeded&size=50', ua.token)
        def failed = getMap('/api/refunds?status=FAILED&size=50', ua.token)
        def byOrder = getMap("/api/refunds?orderNo=${aOk.orderNo}", ua.token)
        def byPay = getMap("/api/refunds?payNo=${aOk.payNo.toLowerCase()}", ua.token)
        def inWindow = getMap("/api/refunds?from=0&to=${future}&size=50", ua.token)
        def afterWindow = getMap("/api/refunds?from=${future}", ua.token)
        def wildcard = getMap('/api/refunds?orderNo=%25', ua.token)
        def adminFiltered = getMap("/api/refunds?customerId=${ub.user.userId}&status=SUCCEEDED", admin.token)
        int cross = status(HttpRequest.GET("/api/refunds?customerId=${ub.user.userId}")
                .header('Authorization', "Bearer ${ua.token}"))
        def detail = getMap("/api/refunds/${aRefund.refundNo}", ua.token)
        def adminDetail = getMap("/api/refunds/${bRefund.refundNo}", admin.token)
        int otherDetail = status(HttpRequest.GET("/api/refunds/${bRefund.refundNo}")
                .header('Authorization', "Bearer ${ua.token}"))
        int missingDetail = status(HttpRequest.GET('/api/refunds/RF-NOPE')
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        aRefund.status == 'SUCCEEDED'
        aFailed.status == 'FAILED'
        bRefund.status == 'SUCCEEDED'
        mine.total == 2
        (mine.items*.refundNo as List).containsAll([aRefund.refundNo, aFailed.refundNo])
        succeeded.total == 1
        succeeded.items[0].refundNo == aRefund.refundNo
        failed.total == 1
        failed.items[0].refundNo == aFailed.refundNo
        byOrder.total == 1
        byOrder.items[0].refundNo == aRefund.refundNo
        byPay.total == 1
        byPay.items[0].refundNo == aRefund.refundNo
        inWindow.total == 2
        afterWindow.total == 0
        wildcard.total == 0
        adminFiltered.total == 1
        adminFiltered.items[0].refundNo == bRefund.refundNo
        cross == 403
        detail.refundNo == aRefund.refundNo
        detail.status == 'SUCCEEDED'
        adminDetail.refundNo == bRefund.refundNo
        otherDetail == 403
        missingDetail == 404

        when: '非法筛选参数返回 400'
        int badStatus = status(HttpRequest.GET('/api/refunds?status=NOPE')
                .header('Authorization', "Bearer ${ua.token}"))
        int badTime = status(HttpRequest.GET('/api/refunds?from=not-a-time')
                .header('Authorization', "Bearer ${ua.token}"))
        int badRange = status(HttpRequest.GET("/api/refunds?from=${future}&to=0")
                .header('Authorization', "Bearer ${ua.token}"))
        int longOrderNo = status(HttpRequest.GET("/api/refunds?orderNo=${'x' * 65}")
                .header('Authorization', "Bearer ${ua.token}"))
        int longPayNo = status(HttpRequest.GET("/api/refunds?payNo=${'x' * 65}")
                .header('Authorization', "Bearer ${ua.token}"))

        then:
        badStatus == 400
        badTime == 400
        badRange == 400
        longOrderNo == 400
        longPayNo == 400
    }

    def '并发退款：同一订单只产生一条成功退款与一次库存回补'() {
        given:
        def ua = newCustomer('rf-conc')
        int before = available()
        def order = createOrder(ua.user.userId, ua.token, "rf-conc-${runId}", 2)
        payOrder(order)

        when:
        def pool = Executors.newFixedThreadPool(4)
        def gate = new CountDownLatch(1)
        def futures = (1..4).collect { i ->
            pool.submit({
                gate.await()
                try {
                    tenantContext.runAs(TENANT) { refunds.refund(TENANT, order.orderNo, "conc-$i") }
                } catch (ApiException e) {
                    e.code
                }
            } as java.util.concurrent.Callable<Object>)
        }
        gate.countDown()
        def results = futures.collect { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        relay.drain(50)

        then:
        def views = results.findAll { it instanceof RefundView }
        def conflicts = results.findAll { it instanceof String }
        views.size() >= 1
        views.every { it.refundNo == views[0].refundNo }
        views.every { it.status == 'SUCCEEDED' }
        conflicts.every { it == 'REFUND_IN_PROGRESS' }
        available() == before
        ledgerOf(order.payNo).count { it.action == PaymentLedger.Action.REFUNDED } == 1
        (eventBus.published() as List).count { it.class.simpleName == 'RefundSucceeded' } == 1
    }
}
