package com.acme.shop.service

import com.acme.shop.domain.Order
import com.acme.shop.domain.StockReservation
import com.acme.shop.dto.CreateOrderResponse
import com.acme.shop.error.ApiException
import com.acme.shop.event.OrderCancelled
import com.acme.shop.event.OrderCompleted
import com.acme.shop.event.OrderExpired
import com.acme.shop.event.OrderFulfilled
import com.acme.shop.observability.ObservabilitySupport
import com.acme.shop.repo.CartRepository
import com.acme.shop.repo.OrderItemRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.repo.StockReservationRepository
import com.acme.shop.payment.PaymentChannelResolver
import com.acme.shop.payment.Payment
import com.acme.shop.service.outbox.OutboxAppender
import groovy.transform.CompileStatic
import io.micrometer.core.annotation.Timed
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * 下单链路（v3.2：订单与支付解耦）。
 *
 * <pre>
 *  ① 幂等抢占   IdempotencyService.claim  —— 抢不到直接回放/409，<b>不进入</b>业务
 *  ② 读购物车 + 逐条扣库存（记录桶号）
 *  ③ 同事务：落 PENDING_STOCK 订单 + order_items + stock_reservation(RESERVED)
 *            + 一条 PENDING 支付单 + payment_ledger(CREATED)
 *  ④ 事务外：渠道预下单，成功回填 channelTradeNo（charge 失败则支付单置 FAILED，订单保留待重试）
 *  ⑤ 事务外：清购物车、写幂等 COMPLETED
 *
 *  订单停在 PENDING_STOCK，直到 PaymentService 收到渠道回调/查单确认
 *  才 PENDING_STOCK → PAID 并写 order.placed。库存全程由预留租约保护，
 *  超时未支付由 OrderReconciliationJob 释放。
 * </pre>
 *
 * <p><b>v3.1 的设计错误在此修正</b>：v3.1 在同事务里把订单直接推到 PAID 并发 order.placed，
 * 注释里写着「接真实支付时把 ④ 拆到回调里」——但真实支付一旦接入，下单就<b>不能</b>再发
 * order.placed，否则履约会在用户付款前发货。v3.2 起 order.placed 的唯一产出处是
 * PaymentService.confirmPaid，本类不再触碰该事件。
 *
 * <p>库存扣减与支付单创建同事务，因此「库存已扣但没有支付单」不可能出现；
 * 渠道预下单在事务外，失败留给查单/重试兜底，不会回滚已占用的库存。
 */
@CompileStatic
@Singleton
class OrderService {

    private static final String CURRENCY = 'CNY'
    private static final log = LoggerFactory.getLogger(OrderService)

    private final OrderRepository orders
    private final OrderItemRepository items
    private final CartRepository cart
    private final CatalogService catalog
    private final InventoryService inventory
    private final StockReservationRepository reservations
    private final OutboxAppender outbox
    private final PaymentChannelResolver paymentResolver
    private final IdempotencyService idempotency
    private final ObservabilitySupport metrics
    private final long payTtlSeconds
    private final long reservationTtlSeconds

    OrderService(OrderRepository orders,
                 OrderItemRepository items,
                 CartRepository cart,
                 CatalogService catalog,
                 InventoryService inventory,
                 StockReservationRepository reservations,
                 OutboxAppender outbox,
                 PaymentChannelResolver paymentResolver,
                 IdempotencyService idempotency,
                 ObservabilitySupport metrics,
                 @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.pay-ttl', defaultValue = '15m') String payTtl,
                 @io.micronaut.core.annotation.Nullable @io.micronaut.context.annotation.Property(name = 'shop.order.reservation-ttl', defaultValue = '30m') String reservationTtl) {
        this.orders = orders
        this.items = items
        this.cart = cart
        this.catalog = catalog
        this.inventory = inventory
        this.reservations = reservations
        this.outbox = outbox
        this.paymentResolver = paymentResolver
        this.idempotency = idempotency
        this.metrics = metrics
        this.payTtlSeconds = parseSeconds(payTtl, 900L)
        this.reservationTtlSeconds = parseSeconds(reservationTtl, 1800L)
    }

    // ==================== 下单 ====================

    @Timed('order.create')
    CreateOrderResponse create(String tenantId, String customerId, String idempotencyKey) {
        if (!idempotencyKey) {
            throw new ApiException.BadRequest('缺少 Idempotency-Key', 'IDEMPOTENCY_KEY_MISSING')
        }
        def claim = idempotency.claim(tenantId, idempotencyKey, hashOf(tenantId, customerId))
        if (!claim.acquired) {
            if (claim.errorCode == 'IN_PROGRESS') {
                throw new ApiException.Conflict('上一笔请求仍在处理中，请勿重复提交', 'REQUEST_IN_PROGRESS')
            }
            if (claim.errorCode == 'KEY_REUSED') {
                throw new ApiException.BadRequest('幂等键复用于不同请求内容', 'IDEMPOTENCY_KEY_REUSED')
            }
            // 回放：直接返回首次结果，不再碰库存
            def body = claim.replayBody ? decode(claim.replayBody) : null
            log.info('idempotent replay tenant={} status={}', tenantId, claim.replayStatus)
            if (body) body.idempotentReplay = true
            return body ?: new CreateOrderResponse(orderNo: 'REPLAY', status: 'REPLAY',
                    totalCents: 0L, currency: CURRENCY, idempotentReplay: true)
        }

        def pk = IdempotencyService.pkOf(tenantId, idempotencyKey)
        boolean idempotencySettled = false
        try {
            // 购物车为空也算一次「已处理」：否则用户空车重试会一直 400，
            // 且失败记录停留在 FAILED，无法回放
            if (cart.load(tenantId, customerId).isEmpty()) {
                // 记为已处理：后续同 key 请求回放同一 400，而不是卡在 IN_PROGRESS
                idempotency.complete(pk, claim.owner, 400, encode(CreateOrderResponse.EMPTY_CART))
                idempotencySettled = true
                metrics.orderPlaced('EMPTY_CART')
                throw new ApiException.BadRequest('购物车为空', 'CART_EMPTY')
            }
            def resp = doCreate(tenantId, customerId, idempotencyKey, claim.owner)
            idempotency.complete(pk, claim.owner, 202, encode(resp))
            idempotencySettled = true
            metrics.orderPlaced('SUCCESS')
            return resp
        } catch (ApiException e) {
            // 已 COMPLETED 的幂等状态绝不能被 fail() 覆写回 FAILED：
            // 否则用户加购后用同一 key 重试会真的再下一单
            if (!idempotencySettled) idempotency.fail(pk, claim.owner)
            metrics.orderPlaced(e.code == 'INSUFFICIENT_STOCK' ? 'INSUFFICIENT_STOCK' : 'ERROR')
            throw e
        } catch (RuntimeException e) {
            if (!idempotencySettled) idempotency.fail(pk, claim.owner)
            metrics.orderPlaced('ERROR')
            log.error('create order failed tenant={} customer={}: {}', tenantId, customerId, e.message, e)
            throw e
        }
    }

    /** 真正的业务段。@Transactional 保证订单、预留、支付单、台账同生共死。 */
    @Transactional(rollbackOn = Throwable)
    protected CreateOrderResponse doCreate(String tenantId, String customerId, String key, String owner) {
        def cartItems = cart.load(tenantId, customerId)
        if (cartItems.isEmpty()) {          // 外层已拦截，这里是防御性分支
            throw new ApiException.BadRequest('购物车为空', 'CART_EMPTY')
        }

        def hits = [] as List<Hit>
        def order = new Order(tenantId: tenantId,
                              orderNo: generateOrderNo(),
                              customerId: customerId,
                              idempotencyKey: key,
                              idemOwner: owner,
                              totalCents: 0L,
                              currency: CURRENCY,
                              // PENDING_STOCK 由 OrderRepository 默认值给出：下单不等于支付成功
                              expiresAt: Instant.now().plus(payTtlSeconds, ChronoUnit.SECONDS))
        order = orders.save(order)          // ③-a 先落 PENDING_STOCK，拿到主键

        long total = 0L
        try {
            def orderItems = [] as List<com.acme.shop.domain.OrderItem>
            for (ci in cartItems) {
                def p = catalog.requireActiveProduct(tenantId, ci.productId)
                if (ci.qty <= 0) throw new ApiException.BadRequest('购物车数量非法', 'QTY_INVALID')

                // ② 扣库存：单桶不足但总量足够时自动跨桶拆分；先登记 hits 再写预留，
                //    保证任一后续异常都能按桶完整回补本单已扣的全部切片。
                List<InventoryService.Slice> slices = inventory.reserveBuckets(tenantId, p.id, ci.qty)
                for (def s : slices) {
                    hits << new Hit(p.id, p.sku, s.bucket, s.qty)
                }

                // ③-b 逐桶预留落库（此时已真实占用库存，bucketIndex 有效）
                for (def s : slices) {
                    def r = reservations.save(new StockReservation(
                            tenantId: tenantId, orderId: order.id, productId: p.id, sku: p.sku,
                            qty: s.qty, bucketIndex: s.bucket, status: StockReservation.Status.RESERVED,
                            expiresAt: Instant.now().plus(payTtlSeconds + reservationTtlSeconds, ChronoUnit.SECONDS)))
                    assert r.id != null
                }

                orderItems << new com.acme.shop.domain.OrderItem(tenantId, p.id, p.sku, p.name, ci.qty, p.priceCents)
                total += ci.qty * p.priceCents
            }

            order.totalCents = total
            orders.update(order)   // 金额必须落库：重试支付/对账都从订单快照取金额
            for (oi in orderItems) {
                oi.order = order
                items.save(oi)
            }

            // ③-c 同事务创建 PENDING 支付单 + 台账。金额从订单快照来，创建后不可变。
            //     放在事务内的理由：不允许出现「库存已扣、订单已落，却没有支付单」的窗口，
            //     否则对账无法判断这单该不该收钱。
            def payment = paymentResolver.createPendingPayment(tenantId, order, defaultChannel())

            log.info('order created (awaiting payment) tenant={} orderNo={} payNo={} total={} cents',
                    tenantId, order.orderNo, payment.payNo, total)
            // 注意：此处<b>不</b>发 order.placed。该事件只由支付成功路径产生。
            new CreateOrderResponse(orderNo: order.orderNo,
                    status: Order.Status.PENDING_STOCK.name(),
                    payNo: payment.payNo,
                    channel: payment.channel,
                    totalCents: total, currency: CURRENCY, idempotentReplay: false)
        } catch (RuntimeException e) {
            // 事务会回滚订单、预留、支付单、台账；库存是库外副作用，必须手工按桶释放
            releaseHits(tenantId, hits, 'create-rollback')
            throw e
        }
    }

    /** 带渠道覆盖的下单入口：临时设置默认渠道，结束后恢复原 ThreadLocal 值。 */
    CreateOrderResponse create(String tenantId, String customerId, String idempotencyKey, String channel) {
        String old = CHANNEL.get()
        if (channel) CHANNEL.set(channel)
        try {
            return create(tenantId, customerId, idempotencyKey)
        } finally {
            if (old != null) CHANNEL.set(old) else CHANNEL.remove()
        }
    }

    private static final ThreadLocal<String> CHANNEL = new ThreadLocal<>()

    private String defaultChannel() {
        def c = CHANNEL.get()
        c ? c : paymentResolver.defaultChannel()
    }
    // ==================== 取消 ====================

    /** 用户/运营主动取消（仅未支付的 PENDING_STOCK 订单）：条件迁移 + 释放库存 + 写取消事件（outbox）。 */
    @Transactional(rollbackOn = Throwable)
    CreateOrderResponse cancel(String tenantId, String orderNo, String reason) {
        def order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        String why = reason ?: 'USER_CANCEL'
        // 仅 PENDING_STOCK 可取消；同一条 SQL 里带 from 条件，并发重复取消只有一个能成功。
        // 已支付（PAID）订单不可走取消：取消路径不退款也不释放已 COMMITTED 库存，
        // 已付款订单必须走退款接口（RefundService.refund 要求订单为 PAID）。
        int moved = orders.transitionAny(tenantId, order.id,
                [Order.Status.PENDING_STOCK], Order.Status.CANCELLED, why)
        if (moved != 1) {
            throw new ApiException.Conflict("订单 $orderNo 当前状态不可取消", 'ORDER_STATE_INVALID')
        }
        // v3.2：先关支付单再放库存。顺序不可颠倒 —— 反过来的窗口里用户可能刚好付成功，
        // 而库存已被释放，变成「已付款但库存给了别人」。
        paymentResolver.closeByOrder(tenantId, order.id, why)
        releaseByOrder(tenantId, order.id, 'cancel')
        outbox.append('ORDER', order.id, new OrderCancelled(tenantId, order.orderNo, order.customerId, why))
        log.warn('order cancelled tenant={} orderNo={} reason={}', tenantId, orderNo, reason)
        new CreateOrderResponse(orderNo: order.orderNo, status: Order.Status.CANCELLED.name(),
                totalCents: order.totalCents, currency: order.currency, idempotentReplay: false)
    }

    // ==================== 履约发货 ====================

    /**
     * 发货（v4.3）：仅 PAID → FULFILLED，条件迁移保证并发只成功一次；
     * 同事务写入 order.fulfilled outbox 事件。FULFILLED 可由用户确认收货推进到 COMPLETED，
     * 仍不可取消、暂不支持退款。
     */
    @Transactional(rollbackOn = Throwable)
    CreateOrderResponse fulfill(String tenantId, String orderNo, String trackingNo) {
        def order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        String tno = trackingNo?.trim() ? trackingNo.trim() : null
        if (tno != null && tno.length() > 64) {
            throw new ApiException.BadRequest('trackingNo 不能超过 64 个字符', 'TRACKING_NO_TOO_LONG')
        }
        int moved = orders.transitionFulfilled(tenantId, order.id, Order.Status.PAID,
                Order.Status.FULFILLED, tno, Instant.now())
        if (moved != 1) {
            def current = orders.findByTenantIdAndId(tenantId, order.id).orElse(order)
            if (current.status == Order.Status.FULFILLED) {
                throw new ApiException.Conflict("订单 $orderNo 已发货，不能重复发货", 'ORDER_ALREADY_FULFILLED')
            }
            throw new ApiException.Conflict("订单 $orderNo 当前状态 ${current.status}，仅 PAID 可发货",
                    'ORDER_NOT_FULFILLABLE')
        }
        outbox.append('ORDER', order.id, new OrderFulfilled(tenantId, order.orderNo, order.customerId, tno))
        log.info('order fulfilled tenant={} orderNo={} trackingNo={}', tenantId, orderNo, tno)
        new CreateOrderResponse(orderNo: order.orderNo, status: Order.Status.FULFILLED.name(),
                totalCents: order.totalCents, currency: order.currency, idempotentReplay: false)
    }

    // ==================== 确认收货 ====================

    /**
     * 用户确认收货（v4.4）：仅 FULFILLED → COMPLETED，条件迁移保证并发只成功一次；
     * 同事务写入 order.completed outbox 事件。COMPLETED 为终态：不可取消、不可退款、不可重复确认。
     */
    @Transactional(rollbackOn = Throwable)
    CreateOrderResponse confirmReceipt(String tenantId, String orderNo) {
        def order = orders.findByTenantIdAndOrderNo(tenantId, orderNo).orElseThrow {
            new ApiException.NotFound("订单 $orderNo 不存在", 'ORDER_NOT_FOUND')
        }
        Instant receivedAt = Instant.now()
        int moved = orders.transitionCompleted(tenantId, order.id, Order.Status.FULFILLED,
                Order.Status.COMPLETED, receivedAt)
        if (moved != 1) {
            def current = orders.findByTenantIdAndId(tenantId, order.id).orElse(order)
            if (current.status == Order.Status.COMPLETED) {
                throw new ApiException.Conflict("订单 $orderNo 已确认收货，不能重复确认", 'ORDER_ALREADY_COMPLETED')
            }
            throw new ApiException.Conflict("订单 $orderNo 当前状态 ${current.status}，仅 FULFILLED 可确认收货",
                    'ORDER_NOT_RECEIVABLE')
        }
        outbox.append('ORDER', order.id, new OrderCompleted(tenantId, order.orderNo, order.customerId, receivedAt))
        log.info('order completed tenant={} orderNo={}', tenantId, orderNo)
        new CreateOrderResponse(orderNo: order.orderNo, status: Order.Status.COMPLETED.name(),
                totalCents: order.totalCents, currency: order.currency, idempotentReplay: false)
    }

    // ==================== 库存释放 ====================

    /** 按预留记录精确回补，靠 markReleased 的条件更新保证「一条预留只回补一次」。 */
    int releaseByOrder(String tenantId, Long orderId, String source) {
        int n = 0
        for (def r : reservations.findReleasableByOrder(orderId)) {
            if (reservations.markReleased(r.id) == 1) {
                inventory.release(tenantId, r.productId, r.bucketIndex, r.qty)
                n++
            }
        }
        if (n > 0) log.warn('released {} reservations orderId={} source={}', n, orderId, source)
        n
    }

    /**
     * 支付超时单笔清理（供 OrderTimeoutJob 经代理调用）：
     * transition + 释放库存 + outbox 同事务。任一步骤失败整体回滚，订单保持 PENDING_STOCK 下轮可重试，
     * 避免出现「订单已 EXPIRED 但预留库存永久泄漏且无扫描入口」的孤儿状态。
     */
    @Transactional(rollbackOn = Throwable)
    boolean expirePendingOrder(String tenantId, Long orderId, String orderNo, String customerId, long totalCents) {
        expirePendingOrder(tenantId, orderId, orderNo, customerId, totalCents, 'PAYMENT_TIMEOUT')
    }

    /** 同事务版本：对账任务也复用它，避免「已 EXPIRED 但库存永久泄漏」的中间窗口。 */
    @Transactional(rollbackOn = Throwable)
    boolean expirePendingOrder(String tenantId, Long orderId, String orderNo, String customerId,
                               long totalCents, String reason) {
        int moved = orders.transition(tenantId, orderId,
                Order.Status.PENDING_STOCK, Order.Status.EXPIRED, reason)
        if (moved != 1) return false
        releaseByOrder(tenantId, orderId, reason)
        outbox.append('ORDER', orderId, new OrderExpired(tenantId, orderNo, customerId, totalCents))
        true
    }

    /** 存量 CREATED 订单收敛：条件迁移与库存回补同事务。 */
    @Transactional(rollbackOn = Throwable)
    boolean expireLegacyCreatedOrder(String tenantId, Long orderId) {
        int moved = orders.transition(tenantId, orderId,
                Order.Status.CREATED, Order.Status.CANCELLED, 'LEGACY_EXPIRED')
        if (moved != 1) return false
        releaseByOrder(tenantId, orderId, 'legacy-reconciliation')
        true
    }

    private void releaseHits(String tenantId, List<Hit> hits, String source) {
        for (def h : hits) {
            try {
                inventory.release(tenantId, h.productId, h.bucket, h.qty)
            } catch (Exception e) {
                // 释放失败留给对账兜底：预留记录仍在，租约过期后会被扫描回补
                log.error('release failed (left for reconciliation) product={} bucket={} qty={}: {}',
                        h.productId, h.bucket, h.qty, e.message)
            }
        }
        log.warn('rollback released {} buckets orderSource={}', hits.size(), source)
    }

    // ==================== 工具 ====================

    /** 请求指纹：含渠道，使同一幂等键改换支付渠道时能被 KEY_REUSED 检出。 */
    private String hashOf(String tenantId, String customerId) {
        Integer.toHexString(Objects.hash(tenantId, customerId, defaultChannel())).toString()
    }

    private static CreateOrderResponse decode(String json) {
        try {
            def m = new groovy.json.JsonSlurper().parseText(json) as Map
            new CreateOrderResponse(orderNo: m.orderNo as String, status: m.status as String,
                    payNo: m.payNo as String, channel: m.channel as String,
                    totalCents: (m.totalCents as Number)?.longValue() ?: 0L,
                    currency: m.currency as String ?: CURRENCY,
                    idempotentReplay: Boolean.TRUE.equals(m.idempotentReplay))
        } catch (Exception ignored) {
            null
        }
    }

    private static String encode(CreateOrderResponse r) {
        // payNo 必须一并回放：否则同 key 重试时前端拿不到支付单，用户会重复下单
        groovy.json.JsonOutput.toJson([orderNo: r.orderNo, status: r.status, payNo: r.payNo,
                                       channel: r.channel, totalCents: r.totalCents,
                                       currency: r.currency, idempotentReplay: r.idempotentReplay])
    }

    /** 高熵订单号：秒级时间戳 + 16 位大写十六进制随机（64 bit），全大写 ASCII 便于索引友好的单号模糊搜索。 */
    private static String generateOrderNo() {
        "SO${Instant.now().getEpochSecond()}${UUID.randomUUID().toString().replace('-', '').substring(0, 16).toUpperCase(Locale.ROOT)}"
    }

    /** 统一时长解析（支持 s/sec/m/min/h/d），秒级精度，避免「30s 被向上取整成 60s」。 */
    static long parseSeconds(String v, long fallback) {
        OrderAutoCompleteJob.parseSeconds(v, fallback)
    }

    /** 兼容旧调用方的分钟级封装；需要秒级精度时请使用 {@link #parseSeconds}。 */
    static long parseMinutes(String v) {
        Math.max(1L, Math.floorDiv(parseSeconds(v, 900L), 60L))
    }

    private static final class Hit {
        final Long productId; final String sku; final int bucket; final int qty
        Hit(Long p, String s, int b, int q) { productId = p; sku = s; bucket = b; qty = q }
    }
}
