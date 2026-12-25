package com.acme.shop

import com.acme.shop.domain.Coupon
import com.acme.shop.domain.CustomerCoupon
import com.acme.shop.domain.Invoice
import com.acme.shop.domain.Order
import com.acme.shop.error.ApiException
import com.acme.shop.repo.CouponRepository
import com.acme.shop.repo.CustomerCouponRepository
import com.acme.shop.repo.InvoiceRepository
import com.acme.shop.repo.OrderRepository
import com.acme.shop.service.CouponService
import com.acme.shop.service.InvoiceService
import spock.lang.Specification

import java.time.Instant

/**
 * v4.13 评审修复回归：券折扣方向、发行名额原子控制、核销一致性、首张开票空列表边界。
 * 纯单元测试（不起容器），repo 用 Stub 隔离。
 */
class CouponAndInvoiceServiceSpec extends Specification {

    private static Coupon percentCoupon(int percent) {
        Coupon c = new Coupon('t1', 'C80', '8折券', 'FIXED_PERCENT', 0L)
        c.percent = percent
        c.totalCount = 100L
        c.validFrom = Instant.now().minusSeconds(3600)
        c.validTo = Instant.now().plusSeconds(3600)
        c
    }

    def '8折券 percent=80 只抵扣 20% 而不是 80%'() {
        given:
        def couponRepo = Stub(CouponRepository) {
            findActiveByCode('t1', 'C80') >> Optional.of(percentCoupon(80))
        }
        def ccRepo = Stub(CustomerCouponRepository) {
            findByCustomerAndCoupon('t1', 'u1', _) >> Optional.of(new CustomerCoupon(tenantId: 't1', customerId: 'u1', couponId: 1L, status: 'UNUSED'))
        }
        def svc = new CouponService(couponRepo, ccRepo)

        expect:
        svc.calculateDiscount('t1', 'u1', 'C80', 10000L) == 2000L
        svc.calculateDiscount('t1', 'u1', 'C80', 999L) == 199L
    }

    def 'createCoupon 拒绝非法 percent 和负金额'() {
        given:
        def svc = new CouponService(Stub(CouponRepository), Stub(CustomerCouponRepository))
        def now = Instant.now()

        when:
        svc.createCoupon('t1', 'BAD', '坏券', 'FIXED_PERCENT', null, 0, 0L, null, now, now.plusSeconds(60), 10L)
        then:
        thrown(ApiException.BadRequest)

        when:
        svc.createCoupon('t1', 'BAD2', '坏券', 'FIXED_AMOUNT', -5L, null, 0L, null, now, now.plusSeconds(60), 10L)
        then:
        thrown(ApiException.BadRequest)
    }

    def 'claim 在原子占名额失败时抛 COUPON_EXHAUSTED，不依赖 usedCount'() {
        given:
        Coupon c = percentCoupon(80)
        c.usedCount = 0L   // 核销数为 0 也不能证明还有发行余量
        def couponRepo = Stub(CouponRepository) {
            findActiveByCode('t1', 'C80') >> Optional.of(c)
            claimQuota('t1', _) >> 0
        }
        def ccRepo = Stub(CustomerCouponRepository) {
            findByCustomerAndCoupon('t1', 'u1', _) >> Optional.empty()
        }
        def svc = new CouponService(couponRepo, ccRepo)

        when:
        svc.claim('t1', 'u1', 'C80')
        then:
        ApiException.Conflict ex = thrown()
        ex.code == 'COUPON_EXHAUSTED'
    }

    def 'markUsed 同一订单幂等通过，被其它订单占用抛 COUPON_ALREADY_USED'() {
        given:
        Coupon c = percentCoupon(80)
        def couponRepo = Stub(CouponRepository) {
            findActiveByCode('t1', 'C80') >> Optional.of(c)
            incrementUsedCount('t1', _) >> 1
        }
        def ccRepo = Mock(CustomerCouponRepository) {
            // 第一次本订单调用 moved=1；第二次重试 moved=0 但已是 USED 且同订单；第三次别的订单调用 moved=0 且属 ORDER-A
            markUsed('t1', 'u1', _, 'ORDER-A', _) >>> [1, 0, 0]
            findByCustomerAndCoupon('t1', 'u1', _) >>> [
                Optional.of(new CustomerCoupon(tenantId: 't1', customerId: 'u1', couponId: 1L, status: 'USED', orderNo: 'ORDER-A')),
                Optional.of(new CustomerCoupon(tenantId: 't1', customerId: 'u1', couponId: 1L, status: 'USED', orderNo: 'ORDER-A'))
            ]
        }
        def svc = new CouponService(couponRepo, ccRepo)

        when:
        svc.markUsed('t1', 'u1', 'C80', 'ORDER-A')
        then:
        noExceptionThrown()

        when:
        svc.markUsed('t1', 'u1', 'C80', 'ORDER-A')
        then:
        noExceptionThrown()

        when:
        svc.markUsed('t1', 'u1', 'C80', 'ORDER-B')
        then:
        ApiException.Conflict ex = thrown()
        ex.code == 'COUPON_ALREADY_USED'
    }

    def '首张发票空列表 sum=null 正常开票且一次 save，超额拒绝'() {
        given:
        Order order = new Order(tenantId: 't1', orderNo: 'SO1', customerId: 'u1')
        order.status = Order.Status.COMPLETED
        order.totalCents = 5000L
        def orderRepo = Stub(OrderRepository) {
            findForUpdateByOrderNo('t1', 'SO1') >> Optional.of(order)
        }
        Invoice saved = null
        def invoiceRepo = Mock(InvoiceRepository) {
            findIssuedByOrderNo('t1', 'SO1') >>> [[], [new Invoice(tenantId: 't1', orderNo: 'SO1', invoiceNo: 'I1', title: 't', amountCents: 4000L)]]
            save(_) >> { Invoice inv -> saved = inv; inv }
        }
        def svc = new InvoiceService(invoiceRepo, orderRepo)

        when:
        def inv = svc.issue('t1', 'SO1', '抬头', 'TAX123', null)
        then:
        saved != null
        inv.amountCents == 5000L
        inv.taxNo == 'TAX123'

        when:
        svc.issue('t1', 'SO1', '抬头', null, 2000L)
        then:
        ApiException.Conflict ex = thrown()
        ex.code == 'INVOICE_AMOUNT_EXCEEDED'
    }
}
