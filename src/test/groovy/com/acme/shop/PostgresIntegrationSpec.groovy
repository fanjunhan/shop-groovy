package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.domain.OutboxEvent
import com.acme.shop.domain.TenantUser
import com.acme.shop.dto.LoginRequest
import com.acme.shop.dto.RefreshRequest
import com.acme.shop.error.ApiException
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.EventTypeRegistry
import com.acme.shop.event.OrderCompleted
import com.acme.shop.event.OrderFulfilled
import com.acme.shop.event.OrderPlaced
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.repo.TenantUserRepository
import com.acme.shop.service.AuthService
import com.acme.shop.service.CartService
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderService
import com.acme.shop.service.outbox.LocalOutboxRelay
import com.acme.shop.tenancy.TenantContext
import io.micronaut.context.ApplicationContext
import io.micronaut.data.connection.ConnectionOperations
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import spock.lang.Requires
import spock.lang.Specification

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 真实 PostgreSQL 集成验证：
 * - Flyway V1 在 PostgreSQL 上建表成功（schema-generate=none）
 * - 部分唯一索引等 PostgreSQL 专属语义
 * - 订单幂等与库存条件扣减在并发下不超卖
 * - outbox SKIP LOCKED / 认领投递在并发下不重复
 *
 * 优先使用 Docker + Testcontainers(postgres:16-alpine)；
 * 如果 Docker 不可用，可通过环境变量 TEST_PG_JDBC_URL / TEST_PG_USER / TEST_PG_PASSWORD
 * 连接已有 PostgreSQL（本地验证/CI 特殊环境）；两者都不可用时自动跳过。
 */
@Requires({ PostgresIntegrationSpec.postgresTestAvailable() })
class PostgresIntegrationSpec extends Specification {

    static final String EXTERNAL_URL = System.getenv('TEST_PG_JDBC_URL')
    /** 同一外部库重复运行时隔离测试数据，避免租户/SKU/幂等键冲突。 */
    static final String RUN_ID = UUID.randomUUID().toString().take(8)

    static PostgreSQLContainer<?> container
    static ApplicationContext ctx

    static boolean postgresTestAvailable() {
        if (EXTERNAL_URL) return true
        try {
            return DockerClientFactory.instance().isDockerAvailable()
        } catch (Throwable ignored) {
            return false
        }
    }

    def setupSpec() {
        String url
        String user
        String password
        if (EXTERNAL_URL) {
            url = EXTERNAL_URL
            user = System.getenv('TEST_PG_USER') ?: 'postgres'
            password = System.getenv('TEST_PG_PASSWORD') ?: ''
        } else {
            container = new PostgreSQLContainer<>('postgres:16-alpine')
                    .withDatabaseName('shop_test')
                    .withUsername('shop')
                    .withPassword('shop')
            container.start()
            url = container.jdbcUrl
            user = container.username
            password = container.password
        }

        ctx = ApplicationContext.run([
                'micronaut.server.port'                     : -1,
                'datasources.default.url'                   : url,
                'datasources.default.username'              : user,
                'datasources.default.password'              : password,
                'datasources.default.driver-class-name'     : 'org.postgresql.Driver',
                'datasources.default.dialect'               : 'POSTGRES',
                'datasources.default.schema-generate'       : 'none',
                'flyway.enabled'                            : 'true',
                'flyway.datasources.default.enabled'        : 'true',
                'flyway.datasources.default.locations'      : 'classpath:db/migration',
                'flyway.datasources.default.baseline-on-migrate': 'true',
                'flyway.datasources.default.baseline-version': '0',
                'shop.cart.backend'                         : 'jdbc',
                'shop.idempotency.backend'                  : 'jdbc',
                'shop.idempotency.sweep-enabled'            : 'false',
                'shop.events.backend'                       : 'memory',
                'shop.events.sqs.enabled'                   : 'false',
                'shop.outbox.relay.enabled'                 : 'false',
                'shop.payment.jobs.enabled'                 : 'false',
                'shop.reconciliation.enabled'               : 'false'
        ] as Map<String, Object>, 'test')
    }

    def cleanupSpec() {
        ctx?.close()
        container?.stop()
    }

    private TenantContext tenantContext() { ctx.getBean(TenantContext) }

    private static String errorCode(Closure<?> call) {
        try {
            call.call()
            return null
        } catch (ApiException e) {
            return e.code
        }
    }

    private Map setupTenant(String tenant, int stock) {
        CatalogService catalog = ctx.getBean(CatalogService)
        InventoryService inventory = ctx.getBean(InventoryService)
        tenantContext().runAs(tenant) {
            def p = catalog.create("SKU-${tenant}", "PG Item ${tenant}", 9900L)
            inventory.seed(tenant, p.id, stock)
            [product: p]
        }
    }

    def 'Flyway V1 在 PostgreSQL 上创建全部业务表并记录成功'() {
        given:
        ConnectionOperations connOps = ctx.getBean(ConnectionOperations)
        List<String> tables = []
        List<String> orderCols = []
        List<String> refundCols = []
        List<Map> history = []
        connOps.executeRead { status ->
            def c = status.connection
            c.createStatement().withCloseable { st ->
                st.executeQuery("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'shop_order'")
                        .withCloseable { rs -> while (rs.next()) orderCols << rs.getString(1) }
                st.executeQuery("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'shop_refund'")
                        .withCloseable { rs -> while (rs.next()) refundCols << rs.getString(1) }
                st.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
                        .withCloseable { rs -> while (rs.next()) tables << rs.getString(1) }
                st.executeQuery('SELECT version, success FROM flyway_schema_history ORDER BY installed_rank')
                        .withCloseable { rs ->
                            while (rs.next()) history << [version: rs.getString(1), success: rs.getBoolean(2)]
                        }
            }
        }

        expect:
        history.any { it.version == '1' && it.success == true }
        history.any { it.version == '2' && it.success == true }
        history.any { it.version == '3' && it.success == true }
        history.any { it.version == '4' && it.success == true }
        history.any { it.version == '5' && it.success == true }
        history.any { it.version == '6' && it.success == true }
        history.any { it.version == '7' && it.success == true }
        history.any { it.version == '8' && it.success == true }
        history.any { it.version == '9' && it.success == true }
        history.any { it.version == '10' && it.success == true }
        orderCols.containsAll(['tracking_no', 'fulfilled_at', 'received_at'])
        refundCols.contains('return_no')
        tables.containsAll([
                'product', 'inventory_item', 'shop_order', 'order_item', 'cart_item',
                'stock_reservation', 'idempotency_record', 'outbox_event',
                'shop_payment', 'payment_callback_receipt', 'payment_ledger', 'shop_refund',
                'tenant_user', 'refresh_token', 'event_consume_record', 'audit_log',
                'order_tracking_event', 'order_return'
        ])
    }

    def 'PostgreSQL 部分唯一索引 uk_payment_order_active 生效'() {
        given:
        ConnectionOperations connOps = ctx.getBean(ConnectionOperations)
        String indexDef = null
        connOps.executeRead { status ->
            def c = status.connection
            c.prepareStatement("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = 'uk_payment_order_active'")
                    .withCloseable { ps ->
                        ps.executeQuery().withCloseable { rs ->
                            if (rs.next()) indexDef = rs.getString(1)
                        }
                    }
        }

        expect:
        indexDef != null
        indexDef.contains('UNIQUE')
        indexDef.contains('WHERE')
        indexDef.contains('PENDING')
    }

    def 'PostgreSQL 上订单幂等回放且库存只扣一次'() {
        given:
        String tenant = "pg-order-${RUN_ID}"
        def p = setupTenant(tenant, 100).product
        CartService cart = ctx.getBean(CartService)
        OrderService orders = ctx.getBean(OrderService)
        OrderRepository orderRepo = ctx.getBean(OrderRepository)
        InventoryService inventory = ctx.getBean(InventoryService)

        when:
        def r1 = tenantContext().runAs(tenant) {
            cart.addItem(tenant, 'c1', p.sku, 2)
            orders.create(tenant, 'c1', 'pg-idem-1')
        }
        def r2 = tenantContext().runAs(tenant) { orders.create(tenant, 'c1', 'pg-idem-1') }

        then:
        r1.orderNo != null
        r1.payNo != null
        r2.idempotentReplay
        r2.orderNo == r1.orderNo
        tenantContext().runAs(tenant) { inventory.available(p.id) } == 98
        orderRepo.findByTenantIdAndOrderNo(tenant, r1.orderNo).get().status.name() == 'PENDING_STOCK'
    }

    def 'PostgreSQL 并发下单不超卖：30 库存、20 个并发各买 3 件只成功 10 单'() {
        given:
        String tenant = "pg-stock-${RUN_ID}"
        def p = setupTenant(tenant, 30).product
        CartService cart = ctx.getBean(CartService)
        OrderService orders = ctx.getBean(OrderService)
        InventoryService inventory = ctx.getBean(InventoryService)

        int threads = 20
        CountDownLatch gate = new CountDownLatch(1)
        def pool = Executors.newFixedThreadPool(threads)
        List<Callable<String>> tasks = (1..threads).collect { int i ->
            {
                gate.await()
                try {
                    tenantContext().runAs(tenant) {
                        cart.addItem(tenant, "c${i}", p.sku, 3)
                        orders.create(tenant, "c${i}", "pg-conc-${i}")
                    }
                    return 'OK'
                } catch (ApiException.Conflict e) {
                    return e.code
                }
            } as Callable<String>
        }

        when:
        def futures = tasks.collect { pool.submit(it) }
        gate.countDown()
        def results = futures.collect { it.get(90, TimeUnit.SECONDS) }
        pool.shutdown()
        int ok = results.count { it == 'OK' }
        int conflict = results.count { it == 'INSUFFICIENT_STOCK' }

        then:
        ok == 10
        conflict == 10
        tenantContext().runAs(tenant) { inventory.available(p.id) } == 0
    }

    def 'PostgreSQL 上多线程 outbox 认领投递不重复不丢失'() {
        given:
        String tenant = "pg-outbox-${RUN_ID}"
        EventTypeRegistry registry = ctx.getBean(EventTypeRegistry)
        OutboxRepository outbox = ctx.getBean(OutboxRepository)
        LocalOutboxRelay relay = ctx.getBean(LocalOutboxRelay)
        DomainEventBus bus = ctx.getBean(DomainEventBus)
        (bus as DefaultDomainEventBus).reset()
        // 外部 PostgreSQL 会跨 JVM 持久化，先清理历史遗留的待投递事件，避免干扰本次计数
        outbox.deleteAll()

        20.times { int i ->
            def evt = new OrderPlaced(tenant, "PG-ORD-${i}", "c${i}", 1000L + i)
            outbox.save(new OutboxEvent(tenant, 'ORDER', evt.orderNo, evt.type(), registry.toJson(evt)))
        }

        CountDownLatch gate = new CountDownLatch(1)
        def pool = Executors.newFixedThreadPool(2)
        def f1 = pool.submit({ gate.await(); relay.drain(100) } as Callable<Integer>)
        def f2 = pool.submit({ gate.await(); relay.drain(100) } as Callable<Integer>)

        when:
        gate.countDown()
        def counts = [f1.get(90, TimeUnit.SECONDS), f2.get(90, TimeUnit.SECONDS)]
        pool.shutdown()
        def published = bus.published().findAll { it.type() == 'order.placed' && it.tenantId() == tenant }
        def rows = outbox.findAll().findAll { it.tenantId == tenant }

        then:
        counts.sum() == 20
        published.size() == 20
        published.collect { it.eventId() }.toSet().size() == 20
        rows.size() == 20
        rows.every { it.status == OutboxEvent.Status.SENT }
    }

    def 'PostgreSQL 上订单/支付单分页查询与取消正常'() {
        given:
        String tenant = "pg-query-${RUN_ID}"
        def p = setupTenant(tenant, 100).product
        CartService cart = ctx.getBean(CartService)
        OrderService orders = ctx.getBean(OrderService)
        com.acme.shop.service.OrderQueryService orderQuery = ctx.getBean(com.acme.shop.service.OrderQueryService)
        com.acme.shop.payment.PaymentService payments = ctx.getBean(com.acme.shop.payment.PaymentService)

        def o1 = tenantContext().runAs(tenant) {
            cart.addItem(tenant, 'c1', p.sku, 1)
            orders.create(tenant, 'c1', 'pg-q-1')
        }
        def o2 = tenantContext().runAs(tenant) {
            cart.addItem(tenant, 'c1', p.sku, 2)
            orders.create(tenant, 'c1', 'pg-q-2')
        }

        when:
        def page0 = tenantContext().runAs(tenant) { orderQuery.list(tenant, 'c1', 0, 1) }
        def page1 = tenantContext().runAs(tenant) { orderQuery.list(tenant, 'c1', 1, 1) }
        def all = tenantContext().runAs(tenant) { orderQuery.list(tenant, null, 0, 20) }
        def detail = tenantContext().runAs(tenant) { orderQuery.detail(tenant, o1.orderNo) }
        def payPage = tenantContext().runAs(tenant) { payments.list(tenant, 'c1', 0, 10) }
        def pendingPay = tenantContext().runAs(tenant) {
            payments.list(tenant, 'c1', com.acme.shop.payment.Payment.Status.PENDING, 'mock',
                    null, null, null, null, 0, 10)
        }
        def byPayNo = tenantContext().runAs(tenant) {
            payments.list(tenant, 'c1', null, null, null, null, o2.payNo.toLowerCase(), o2.orderNo, 0, 10)
        }
        def cancelled = tenantContext().runAs(tenant) { orders.cancel(tenant, o1.orderNo, 'USER_CANCEL') }
        def cancelledOnly = tenantContext().runAs(tenant) {
            orderQuery.list(tenant, 'c1', Order.Status.CANCELLED, null, null, null, 0, 10)
        }
        def byOrderNo = tenantContext().runAs(tenant) {
            orderQuery.list(tenant, null, null, null, null, o2.orderNo, 0, 10)
        }

        then:
        page0.total == 2
        page0.items.size() == 1
        page0.items[0].orderNo == o2.orderNo
        page1.total == 2
        page1.items.size() == 1
        page1.items[0].orderNo == o1.orderNo
        all.total == 2
        detail.items.size() == 1
        detail.items[0].qty == 1
        payPage.total == 2
        (payPage.items*.orderNo as List).containsAll([o1.orderNo, o2.orderNo])
        pendingPay.total == 2
        byPayNo.total == 1
        byPayNo.items[0].payNo == o2.payNo
        cancelled.status == 'CANCELLED'
        tenantContext().runAs(tenant) { orderQuery.detail(tenant, o1.orderNo).status == 'CANCELLED' }
        cancelledOnly.total == 1
        cancelledOnly.items[0].orderNo == o1.orderNo
        byOrderNo.total == 1
        byOrderNo.items[0].orderNo == o2.orderNo

        cleanup: '取消订单会写 outbox 事件，清掉避免污染外部持久化 PostgreSQL 的后续运行'
        ctx.getBean(OutboxRepository).deleteAll()
    }

    def 'PostgreSQL 上订单发货与确认收货：状态、物流/收货字段与 outbox 事件持久化'() {
        given:
        String tenant = "pg-fulfill-${RUN_ID}"
        def p = setupTenant(tenant, 100).product
        CartService cart = ctx.getBean(CartService)
        OrderService orders = ctx.getBean(OrderService)
        OrderRepository orderRepo = ctx.getBean(OrderRepository)
        OutboxRepository outbox = ctx.getBean(OutboxRepository)
        EventTypeRegistry registry = ctx.getBean(EventTypeRegistry)
        com.acme.shop.payment.PaymentService payments = ctx.getBean(com.acme.shop.payment.PaymentService)

        def createPaidOrder = { String customerId, String key ->
            def created = tenantContext().runAs(tenant) {
                cart.addItem(tenant, customerId, p.sku, 1)
                orders.create(tenant, customerId, key)
            }
            tenantContext().runAs(tenant) {
                def cr = payments.charge(tenant, created.payNo)
                payments.onCallback(tenant, new com.acme.shop.payment.channel.CallbackResult(
                        eventId: "EVT-${created.payNo}-SUCCESS", outTradeNo: created.payNo,
                        channelTradeNo: cr.channelTradeNo, status: 'SUCCESS',
                        amountCents: created.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                        rawBody: '{}', source: 'CALLBACK'))
            }
            created
        }

        def o1 = createPaidOrder('c1', 'pg-fulfill-1')
        def o2 = createPaidOrder('c2', 'pg-fulfill-2')

        when:
        def f1 = tenantContext().runAs(tenant) { orders.fulfill(tenant, o1.orderNo, 'SF-PG-001') }
        def f2 = tenantContext().runAs(tenant) { orders.fulfill(tenant, o2.orderNo, null) }
        Order fulfilled1 = orderRepo.findByTenantIdAndOrderNo(tenant, o1.orderNo).get()
        Order fulfilled2 = orderRepo.findByTenantIdAndOrderNo(tenant, o2.orderNo).get()
        def fulfillEvents1 = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('ORDER', String.valueOf(fulfilled1.id), tenant)
                .findAll { it.eventType == 'order.fulfilled' }
        def fulfillEvents2 = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('ORDER', String.valueOf(fulfilled2.id), tenant)
                .findAll { it.eventType == 'order.fulfilled' }
        def ev1 = fulfillEvents1.size() == 1 ? registry.fromJson('order.fulfilled', fulfillEvents1[0].payload) : null
        def ev2 = fulfillEvents2.size() == 1 ? registry.fromJson('order.fulfilled', fulfillEvents2[0].payload) : null
        def c1 = tenantContext().runAs(tenant) { orders.confirmReceipt(tenant, o1.orderNo) }
        assert orderRepo.backdateFulfilled(fulfilled2.id, Instant.now().minusMillis(8L * 24 * 3600 * 1000)) == 1
        com.acme.shop.service.OrderAutoCompleteJob autoJob = ctx.getBean(com.acme.shop.service.OrderAutoCompleteJob)
        def autoCompleted = autoJob.autoComplete()
        Order row1 = orderRepo.findByTenantIdAndOrderNo(tenant, o1.orderNo).get()
        Order row2 = orderRepo.findByTenantIdAndOrderNo(tenant, o2.orderNo).get()
        def completedEvents1 = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('ORDER', String.valueOf(row1.id), tenant)
                .findAll { it.eventType == 'order.completed' }
        def completedEvents2 = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('ORDER', String.valueOf(row2.id), tenant)
                .findAll { it.eventType == 'order.completed' }
        def cev1 = completedEvents1.size() == 1 ? registry.fromJson('order.completed', completedEvents1[0].payload) : null
        def cev2 = completedEvents2.size() == 1 ? registry.fromJson('order.completed', completedEvents2[0].payload) : null
        com.acme.shop.service.AuditService audit = ctx.getBean(com.acme.shop.service.AuditService)
        def autoAudit = audit.list(tenant, null, 'ORDER_COMPLETED', 'ORDER', o2.orderNo, null, null, 0, 10)
        com.acme.shop.service.OrderTrackingService trackingSvc = ctx.getBean(com.acme.shop.service.OrderTrackingService)
        trackingSvc.addEvent(tenant, o1.orderNo, 'PG 已签收', '上海', System.currentTimeMillis())
        def trackingView = trackingSvc.list(tenant, o1.orderNo)

        then:
        f1.status == 'FULFILLED'
        f2.status == 'FULFILLED'
        fulfilled1.status == Order.Status.FULFILLED
        fulfilled1.trackingNo == 'SF-PG-001'
        fulfilled1.fulfilledAt != null
        fulfilled2.status == Order.Status.FULFILLED
        fulfilled2.trackingNo == null
        fulfilled2.fulfilledAt != null
        fulfillEvents1.size() == 1
        fulfillEvents1[0].aggregateType == 'ORDER'
        fulfillEvents1[0].aggregateId == String.valueOf(fulfilled1.id)
        fulfillEvents1[0].status == OutboxEvent.Status.PENDING
        fulfillEvents2.size() == 1
        fulfillEvents2[0].aggregateId == String.valueOf(fulfilled2.id)
        ev1 instanceof OrderFulfilled
        ev1.tenantId() == tenant
        ev1.orderNo == o1.orderNo
        ev1.customerId == 'c1'
        ev1.trackingNo == 'SF-PG-001'
        ev2 instanceof OrderFulfilled
        ev2.tenantId() == tenant
        ev2.orderNo == o2.orderNo
        ev2.customerId == 'c2'
        ev2.trackingNo == null
        c1.status == 'COMPLETED'
        autoCompleted == 1
        row1.status == Order.Status.COMPLETED
        row1.trackingNo == 'SF-PG-001'
        row1.fulfilledAt != null
        row1.receivedAt != null
        row2.status == Order.Status.COMPLETED
        row2.trackingNo == null
        row2.fulfilledAt != null
        row2.receivedAt != null
        completedEvents1.size() == 1
        completedEvents1[0].aggregateType == 'ORDER'
        completedEvents1[0].aggregateId == String.valueOf(row1.id)
        completedEvents1[0].status == OutboxEvent.Status.PENDING
        completedEvents2.size() == 1
        completedEvents2[0].aggregateId == String.valueOf(row2.id)
        cev1 instanceof OrderCompleted
        cev1.tenantId() == tenant
        cev1.orderNo == o1.orderNo
        cev1.customerId == 'c1'
        cev1.receivedAt != null
        cev2 instanceof OrderCompleted
        cev2.tenantId() == tenant
        cev2.orderNo == o2.orderNo
        cev2.customerId == 'c2'
        cev2.receivedAt != null
        autoAudit.total == 1
        autoAudit.items[0].actorRole == 'SYSTEM'
        autoAudit.items[0].detail.contains('source=AUTO_CONFIRM')
        trackingView.orderNo == o1.orderNo
        trackingView.trackingNo == 'SF-PG-001'
        trackingView.status == 'COMPLETED'
        trackingView.events.size() == 1
        trackingView.events[0].description == 'PG 已签收'
        trackingView.events[0].location == '上海'
        trackingView.events[0].occurredAtEpochMilli > 0

        cleanup: '发货与确认收货会写 order.fulfilled/order.completed 等 outbox 事件，清掉避免污染外部持久化 PostgreSQL 的后续运行'
        ctx.getBean(OutboxRepository).deleteAll()
    }

    def 'PostgreSQL 上售后退货退款：申请-审批-收货-渠道退款并回补库存'() {
        given:
        String tenant = "pg-return-${RUN_ID}"
        def p = setupTenant(tenant, 100).product
        CartService cart = ctx.getBean(CartService)
        OrderService orders = ctx.getBean(OrderService)
        InventoryService inventory = ctx.getBean(InventoryService)
        com.acme.shop.payment.PaymentService payments = ctx.getBean(com.acme.shop.payment.PaymentService)
        com.acme.shop.service.OrderReturnService returnService = ctx.getBean(com.acme.shop.service.OrderReturnService)
        OrderRepository orderRepo = ctx.getBean(OrderRepository)
        com.acme.shop.repo.OrderReturnRepository returnRepo = ctx.getBean(com.acme.shop.repo.OrderReturnRepository)
        com.acme.shop.payment.repo.RefundRepository refundRepo = ctx.getBean(com.acme.shop.payment.repo.RefundRepository)
        OutboxRepository outbox = ctx.getBean(OutboxRepository)
        EventTypeRegistry registry = ctx.getBean(EventTypeRegistry)
        def order = tenantContext().runAs(tenant) {
            cart.addItem(tenant, 'c1', p.sku, 2)
            orders.create(tenant, 'c1', "pg-return-${RUN_ID}")
        }
        tenantContext().runAs(tenant) {
            def cr = payments.charge(tenant, order.payNo)
            payments.onCallback(tenant, new com.acme.shop.payment.channel.CallbackResult(
                    eventId: "EVT-${order.payNo}-SUCCESS", outTradeNo: order.payNo,
                    channelTradeNo: cr.channelTradeNo, status: 'SUCCESS',
                    amountCents: order.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: '{}', source: 'CALLBACK'))
            orders.fulfill(tenant, order.orderNo, 'SF-PG-RET')
        }

        when:
        def created = tenantContext().runAs(tenant) { returnService.create(tenant, order.orderNo, 'pg-return-reason') }
        def approved = tenantContext().runAs(tenant) { returnService.approve(tenant, created.returnNo) }
        def received = tenantContext().runAs(tenant) { returnService.receive(tenant, created.returnNo, 'RETURN-PG-001') }
        Order orderRow = orderRepo.findByTenantIdAndOrderNo(tenant, order.orderNo).get()
        com.acme.shop.domain.OrderReturn returnRow = returnRepo.findByTenantIdAndReturnNo(tenant, created.returnNo).get()
        com.acme.shop.payment.Refund refundRow = refundRepo.findByTenantIdAndRefundNo(tenant, received.refundNo).get()
        def returnEvents = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('RETURN', created.returnNo, tenant)
        def eventTypes = returnEvents.collect { it.eventType }
        def refundedEvent = returnEvents.find { it.eventType == 'return.refunded' }
        def refunded = refundedEvent != null ? registry.fromJson('return.refunded', refundedEvent.payload) : null
        int afterCancel = tenantContext().runAs(tenant) { inventory.available(tenant, p.id) }

        then:
        created.status == 'REQUESTED'
        approved.status == 'APPROVED'
        approved.approvedAtEpochMilli > 0
        received.status == 'REFUNDED'
        received.refundNo != null
        received.returnTrackingNo == 'RETURN-PG-001'
        orderRow.status == Order.Status.REFUNDED
        returnRow.status == com.acme.shop.domain.OrderReturn.Status.REFUNDED
        returnRow.refundNo == received.refundNo
        returnRow.receivedAt != null
        returnRow.refundedAt != null
        refundRow.status == com.acme.shop.payment.Refund.Status.SUCCEEDED
        refundRow.returnNo == created.returnNo
        refundRow.amountCents == order.totalCents
        afterCancel == 100
        eventTypes.containsAll(['return.requested', 'return.approved', 'return.received', 'return.refunded'])
        refunded instanceof com.acme.shop.event.ReturnRefunded
        refunded.returnNo == created.returnNo
        refunded.refundNo == received.refundNo
        refunded.amountCents == order.totalCents

        cleanup: '退货链路会写 outbox 事件，清掉避免污染外部持久化 PostgreSQL 的后续运行'
        ctx.getBean(OutboxRepository).deleteAll()
    }

    def 'PostgreSQL 上全额退款成功并回补库存'() {
        given:
        String tenant = "pg-refund-${RUN_ID}"
        def p = setupTenant(tenant, 100).product
        CartService cart = ctx.getBean(CartService)
        OrderService orders = ctx.getBean(OrderService)
        InventoryService inventory = ctx.getBean(InventoryService)
        com.acme.shop.payment.PaymentService payments = ctx.getBean(com.acme.shop.payment.PaymentService)
        com.acme.shop.payment.RefundService refundService = ctx.getBean(com.acme.shop.payment.RefundService)
        com.acme.shop.payment.RefundReconciliationJob recovery = ctx.getBean(com.acme.shop.payment.RefundReconciliationJob)
        com.acme.shop.payment.repo.RefundRepository refundRepo = ctx.getBean(com.acme.shop.payment.repo.RefundRepository)
        com.acme.shop.payment.repo.PaymentRepository paymentRepo = ctx.getBean(com.acme.shop.payment.repo.PaymentRepository)
        OrderRepository orderRepo = ctx.getBean(OrderRepository)
        def order = tenantContext().runAs(tenant) {
            cart.addItem(tenant, 'c1', p.sku, 2)
            orders.create(tenant, 'c1', 'pg-refund-1')
        }
        tenantContext().runAs(tenant) {
            def cr = payments.charge(tenant, order.payNo)
            payments.onCallback(tenant, new com.acme.shop.payment.channel.CallbackResult(
                    eventId: "EVT-${order.payNo}-SUCCESS", outTradeNo: order.payNo,
                    channelTradeNo: cr.channelTradeNo, status: 'SUCCESS',
                    amountCents: order.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: '{}', source: 'CALLBACK'))
        }

        when:
        def refund = tenantContext().runAs(tenant) {
            refundService.refund(tenant, order.orderNo, 'pg-refund-test')
        }
        int afterRefund = tenantContext().runAs(tenant) { inventory.available(tenant, p.id) }

        then:
        refund.status == 'SUCCEEDED'
        refund.orderNo == order.orderNo
        refund.payNo == order.payNo
        refund.amountCents == order.totalCents
        refund.channelRefundNo != null
        tenantContext().runAs(tenant) {
            orderRepo.findByTenantIdAndOrderNo(tenant, order.orderNo).get().status == Order.Status.REFUNDED
        }
        afterRefund == 100

        when: '退款单列表按状态/单号/时间筛选在 PostgreSQL 上正常'
        com.acme.shop.payment.RefundQueryService refundQuery = ctx.getBean(com.acme.shop.payment.RefundQueryService)
        def refundPage = tenantContext().runAs(tenant) {
            refundQuery.list(tenant, 'c1', com.acme.shop.payment.Refund.Status.SUCCEEDED,
                    null, null, order.orderNo, order.payNo.toLowerCase(), 0, 10)
        }

        then:
        refundPage.total == 1
        refundPage.items[0].refundNo == refund.refundNo

        when: '模拟事务 A 后崩溃留下的悬挂退款（REFUNDING + PENDING），由补偿任务在 PG 上收敛'
        def stuckOrder = tenantContext().runAs(tenant) {
            cart.addItem(tenant, 'c2', p.sku, 1)
            orders.create(tenant, 'c2', 'pg-refund-2')
        }
        tenantContext().runAs(tenant) {
            def cr2 = payments.charge(tenant, stuckOrder.payNo)
            payments.onCallback(tenant, new com.acme.shop.payment.channel.CallbackResult(
                    eventId: "EVT-${stuckOrder.payNo}-SUCCESS", outTradeNo: stuckOrder.payNo,
                    channelTradeNo: cr2.channelTradeNo, status: 'SUCCESS',
                    amountCents: stuckOrder.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: '{}', source: 'CALLBACK'))
            def o2 = orderRepo.findByTenantIdAndOrderNo(tenant, stuckOrder.orderNo).get()
            def pay2 = paymentRepo.findByTenantIdAndPayNo(tenant, stuckOrder.payNo).get()
            assert orderRepo.transition(tenant, o2.id, Order.Status.PAID, Order.Status.REFUNDING, null) == 1
            refundRepo.save(new com.acme.shop.payment.Refund(
                    tenantId: tenant, refundNo: "RF-STUCK-${RUN_ID}", orderId: o2.id, orderNo: o2.orderNo,
                    paymentId: pay2.id, payNo: pay2.payNo, customerId: 'c2',
                    amountCents: pay2.payAmountCents, currency: pay2.currency, channel: pay2.channel,
                    status: com.acme.shop.payment.Refund.Status.PENDING, reason: 'pg-stuck'))
        }
        int settled = recovery.recoverBefore(Instant.now().plusSeconds(5))
        int afterRecovery = tenantContext().runAs(tenant) { inventory.available(tenant, p.id) }

        then:
        settled == 1
        afterRecovery == 100
        tenantContext().runAs(tenant) {
            orderRepo.findByTenantIdAndOrderNo(tenant, stuckOrder.orderNo).get().status == Order.Status.REFUNDED
        }
        refundRepo.findByTenantIdAndOrderNoOrderByIdDesc(tenant, stuckOrder.orderNo)[0].status == com.acme.shop.payment.Refund.Status.SUCCEEDED

        cleanup:
        ctx.getBean(OutboxRepository).deleteAll()
    }

    def 'PostgreSQL 上 refresh token 轮换、复用吊销与登出版本号递增正常'() {
        given:
        String tenant = "pg-auth-${RUN_ID}"
        String username = "u-${RUN_ID}"
        AuthService auth = ctx.getBean(AuthService)
        TenantUserRepository userRepo = ctx.getBean(TenantUserRepository)
        userRepo.save(new TenantUser(tenant, username, AuthService.hashPassword('pass123'), 'CUSTOMER'))

        when:
        def login = auth.login(new LoginRequest(tenantId: tenant, username: username, password: 'pass123'))
        def refreshed = auth.refresh(new RefreshRequest(refreshToken: login.refreshToken))
        def reuse = errorCode { auth.refresh(new RefreshRequest(refreshToken: login.refreshToken)) }

        then:
        login.refreshToken
        refreshed.refreshToken != login.refreshToken
        refreshed.token != login.token
        reuse == 'REFRESH_TOKEN_REUSED'

        when: '重新登录后登出'
        def session = auth.login(new LoginRequest(tenantId: tenant, username: username, password: 'pass123'))
        auth.logout(tenant, session.user.userId)
        def afterLogout = errorCode { auth.refresh(new RefreshRequest(refreshToken: session.refreshToken)) }

        then:
        afterLogout == 'REFRESH_TOKEN_REUSED'
        userRepo.findByTenantIdAndUsername(tenant, username).get().tokenVersion == 1
    }

    def 'PostgreSQL 上审计日志写入与筛选查询正常'() {
        given:
        String tenant = "pg-audit-${RUN_ID}"
        com.acme.shop.service.AuditService audit = ctx.getBean(com.acme.shop.service.AuditService)

        when:
        audit.record(tenant, '7', 'auditor', 'ADMIN', 'ORDER_CANCELLED', 'ORDER', "SO-${RUN_ID}", 'reason=test')
        audit.record(tenant, '8', 'customer', 'CUSTOMER', 'AUTH_LOGIN_SUCCESS', 'SESSION', '8', 'access+refresh issued')
        def filtered = audit.list(tenant, null, 'order_cancelled', 'order', "SO-${RUN_ID}",
                null, null, 0, 10)
        def all = audit.list(tenant, null, null, null, null, null, null, 0, 10)
        def detail = audit.detail(tenant, filtered.items[0].id)

        then:
        filtered.total == 1
        filtered.items[0].action == 'ORDER_CANCELLED'
        filtered.items[0].actorUsername == 'auditor'
        filtered.items[0].detail == 'reason=test'
        all.total == 2
        detail.action == 'ORDER_CANCELLED'
    }
}
