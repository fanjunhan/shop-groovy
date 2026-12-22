package com.acme.shop

import com.acme.shop.domain.Order
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.event.DefaultDomainEventBus
import com.acme.shop.event.DomainEventBus
import com.acme.shop.event.OrderCompleted
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.payment.PaymentService
import com.acme.shop.payment.channel.CallbackResult
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.OutboxRepository
import com.acme.shop.service.AuditService
import com.acme.shop.service.CartService
import com.acme.shop.service.CatalogService
import com.acme.shop.service.InventoryService
import com.acme.shop.service.OrderAutoCompleteJob
import com.acme.shop.service.OrderService
import com.acme.shop.service.outbox.LocalOutboxRelay
import com.acme.shop.setting.TenantSettingService
import com.acme.shop.tenancy.TenantContext
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * v4.5 自动确认收货任务验证：
 * 1. 超过自动确认时限的 FULFILLED 订单被推进为 COMPLETED，记录 receivedAt、order.completed 事件与系统审计；
 *    未到期 FULFILLED、PAID 订单不受影响，重复执行幂等；
 * 2. dry-run 只记录不迁移，不写事件和审计；时长解析支持 s/m/h/d 并容错回退。
 */
@MicronautTest(transactional = false)
class OrderAutoCompleteJobSpec extends Specification {

    @Inject TenantContext tenantContext
    @Inject CatalogService catalog
    @Inject InventoryService inventory
    @Inject CartService cart
    @Inject OrderService orders
    @Inject PaymentService payments
    @Inject OrderRepository orderRepo
    @Inject OutboxRepository outbox
    @Inject LocalOutboxRelay relay
    @Inject DomainEventBus eventBus
    @Inject OrderAutoCompleteJob job
    @Inject AuditService audit
    @Inject ObservabilitySupport metrics
    @Inject TenantSettingService settings
    @Inject TenantContext tenantCtx

    final String runId = UUID.randomUUID().toString().take(8)
    final String tenant = "t-auto-${runId}"

    def setup() {
        outbox.deleteAll()
        (eventBus as DefaultDomainEventBus).reset()
    }

    def cleanup() {
        outbox.deleteAll()
    }

    private CreateOrderResponse paidOrder(String customerId, String key, String sku) {
        def p = tenantContext.runAs(tenant) {
            def created = catalog.create(sku, '自动确认商品', 1000L)
            inventory.seed(tenant, created.id, 10)
            created
        }
        def order = tenantContext.runAs(tenant) {
            cart.addItem(tenant, customerId, p.sku, 1)
            orders.create(tenant, customerId, key)
        }
        tenantContext.runAs(tenant) {
            def cr = payments.charge(tenant, order.payNo)
            payments.onCallback(tenant, new CallbackResult(
                    eventId: "EVT-${order.payNo}-SUCCESS", outTradeNo: order.payNo,
                    channelTradeNo: cr.channelTradeNo, status: 'SUCCESS',
                    amountCents: order.totalCents, paidAtEpochMilli: System.currentTimeMillis(),
                    rawBody: '{}', source: 'CALLBACK'))
        }
        order
    }

    private void fulfill(CreateOrderResponse order, String trackingNo) {
        tenantContext.runAs(tenant) { orders.fulfill(tenant, order.orderNo, trackingNo) }
    }

    def '超过发货时限的 FULFILLED 订单自动 COMPLETED，写收货字段、事件与系统审计，重复执行幂等且不误伤其他订单'() {
        given:
        def old = paidOrder('c-old', 'auto-old', "SKU-AUTO-OLD-${runId}")
        def fresh = paidOrder('c-fresh', 'auto-fresh', "SKU-AUTO-NEW-${runId}")
        def paid = paidOrder('c-paid', 'auto-paid', "SKU-AUTO-PAID-${runId}")
        fulfill(old, 'SF-AUTO-1')
        fulfill(fresh, 'SF-AUTO-2')
        Order oldRow = orderRepo.findByTenantIdAndOrderNo(tenant, old.orderNo).get()
        assert orderRepo.backdateFulfilled(oldRow.id, Instant.now().minus(8, ChronoUnit.DAYS)) == 1

        when:
        def first = job.autoComplete()
        def second = job.autoComplete()
        relay.drain(50)
        Order oldAfter = orderRepo.findByTenantIdAndOrderNo(tenant, old.orderNo).get()
        Order freshAfter = orderRepo.findByTenantIdAndOrderNo(tenant, fresh.orderNo).get()
        Order paidAfter = orderRepo.findByTenantIdAndOrderNo(tenant, paid.orderNo).get()
        def auditPage = audit.list(tenant, null, 'ORDER_COMPLETED', 'ORDER', old.orderNo, null, null, 0, 10)
        def completedRows = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('ORDER', String.valueOf(oldAfter.id), tenant)
                .findAll { it.eventType == 'order.completed' }

        then:
        first == 1
        second == 0
        oldAfter.status == Order.Status.COMPLETED
        oldAfter.trackingNo == 'SF-AUTO-1'
        oldAfter.fulfilledAt != null
        oldAfter.receivedAt != null
        freshAfter.status == Order.Status.FULFILLED
        freshAfter.receivedAt == null
        paidAfter.status == Order.Status.PAID
        paidAfter.receivedAt == null
        auditPage.total == 1
        auditPage.items[0].action == 'ORDER_COMPLETED'
        auditPage.items[0].actorRole == 'SYSTEM'
        auditPage.items[0].actorUsername == 'system'
        auditPage.items[0].detail.contains('source=AUTO_CONFIRM')
        completedRows.size() == 1
        eventBus.published().count {
            it instanceof OrderCompleted && it.orderNo == old.orderNo && it.receivedAt != null
        } == 1
        eventBus.published().count { it instanceof OrderCompleted && it.orderNo == fresh.orderNo } == 0
    }

    def 'dry-run 只记录不迁移，不写事件和审计；时长解析支持秒/分/时/天并容错回退'() {
        given:
        def order = paidOrder('c-dry', 'auto-dry', "SKU-AUTO-DRY-${runId}")
        fulfill(order, 'SF-AUTO-DRY')
        Order row = orderRepo.findByTenantIdAndOrderNo(tenant, order.orderNo).get()
        assert orderRepo.backdateFulfilled(row.id, Instant.now().minus(8, ChronoUnit.DAYS)) == 1
        def dryJob = new OrderAutoCompleteJob(orderRepo, orders, audit, metrics, settings, tenantCtx, '7d', 100, 50, true)

        when:
        def done = dryJob.autoComplete()
        Order after = orderRepo.findByTenantIdAndOrderNo(tenant, order.orderNo).get()
        def auditPage = audit.list(tenant, null, 'ORDER_COMPLETED', 'ORDER', order.orderNo, null, null, 0, 10)
        def completedRows = outbox.findByAggregateTypeAndAggregateIdOrderByIdAsc('ORDER', String.valueOf(after.id), tenant)
                .findAll { it.eventType == 'order.completed' }

        then:
        done == 0
        after.status == Order.Status.FULFILLED
        after.receivedAt == null
        auditPage.total == 0
        completedRows.isEmpty()
        OrderAutoCompleteJob.parseSeconds('7d', 0L) == 7L * 24 * 3600
        OrderAutoCompleteJob.parseSeconds('2h', 0L) == 7200L
        OrderAutoCompleteJob.parseSeconds('bad', 123L) == 123L
        OrderAutoCompleteJob.parseSeconds('99999999999999999999s', 123L) == 123L
        OrderAutoCompleteJob.parseSeconds('9223372036854775807d', 123L) == 123L
        OrderAutoCompleteJob.parseSeconds('9223372036854775807s', 123L) == 123L
    }
}
