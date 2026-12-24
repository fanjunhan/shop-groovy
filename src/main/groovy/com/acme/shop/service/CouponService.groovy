package com.acme.shop.service

import com.acme.shop.domain.Coupon
import com.acme.shop.domain.CustomerCoupon
import com.acme.shop.error.ApiException
import com.acme.shop.repo.CouponRepository
import com.acme.shop.repo.CustomerCouponRepository
import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

import java.time.Instant

/**
 * 优惠券服务（v4.13 P1-7）。
 *
 * <p>核心流程：
 * <ol>
 *   <li>Admin 创建 coupon 模板（code/type/value/有效期）</li>
 *   <li>用户领取（claim）→ 生成 CustomerCoupon 实例</li>
 *   <li>下单时计算抵扣金额（calculateDiscount）</li>
 *   <li>下单成功后标记已用（markUsed）</li>
 * </ol>
 */
@CompileStatic
@Singleton
class CouponService {

    private static final log = LoggerFactory.getLogger(CouponService)

    private final CouponRepository couponRepo
    private final CustomerCouponRepository customerCouponRepo

    CouponService(CouponRepository couponRepo, CustomerCouponRepository customerCouponRepo) {
        this.couponRepo = couponRepo
        this.customerCouponRepo = customerCouponRepo
    }

    // ============ Admin ============

    Coupon createCoupon(String tenantId, String code, String name, String type,
                         Long valueCents, Integer percent, long minOrderCents,
                         Long maxDiscountCents, Instant validFrom, Instant validTo, long totalCount) {
        if (couponRepo.findActiveByCode(tenantId, code).present) {
            throw new ApiException.Conflict("优惠券码 $code 已存在", 'COUPON_CODE_DUPLICATE')
        }
        Coupon c = new Coupon(tenantId, code, name, type, minOrderCents)
        c.valueCents = valueCents
        c.percent = percent
        c.maxDiscountCents = maxDiscountCents
        c.validFrom = validFrom
        c.validTo = validTo
        c.totalCount = totalCount
        couponRepo.save(c)
        log.info('coupon created tenant={} code={} type={}', tenantId, code, type)
        c
    }

    // ============ 用户 ============

    /** 用户领取优惠券。 */
    CustomerCoupon claim(String tenantId, String customerId, String code) {
        Coupon coupon = couponRepo.findActiveByCode(tenantId, code).orElseThrow {
            new ApiException.NotFound("优惠券 $code 不存在", 'COUPON_NOT_FOUND')
        }
        Instant now = Instant.now()
        if (now.isBefore(coupon.validFrom) || now.isAfter(coupon.validTo)) {
            throw new ApiException.Conflict("优惠券 $code 不在有效期内", 'COUPON_EXPIRED')
        }
        if (coupon.usedCount >= coupon.totalCount) {
            throw new ApiException.Conflict("优惠券 $code 已领完", 'COUPON_EXHAUSTED')
        }
        // 检查是否已领取
        if (customerCouponRepo.findByCustomerAndCoupon(tenantId, customerId, coupon.id).present) {
            throw new ApiException.Conflict("已领取过该优惠券", 'COUPON_ALREADY_CLAIMED')
        }
        CustomerCoupon cc = customerCouponRepo.save(new CustomerCoupon(tenantId, customerId, coupon.id))
        log.info('coupon claimed tenant={} customer={} code={}', tenantId, customerId, code)
        cc
    }

    /** 查询用户未使用的优惠券列表。 */
    List<CustomerCoupon> listUnused(String tenantId, String customerId) {
        customerCouponRepo.findUnused(tenantId, customerId)
    }

    /**
     * 计算抵扣金额。
     * @return 抵扣金额（分），0 表示不抵扣
     */
    long calculateDiscount(String tenantId, String customerId, String code, long orderCents) {
        Coupon coupon = couponRepo.findActiveByCode(tenantId, code).orElseThrow {
            new ApiException.NotFound("优惠券 $code 不存在", 'COUPON_NOT_FOUND')
        }
        // 检查用户是否有未使用的该券
        CustomerCoupon cc = customerCouponRepo.findByCustomerAndCoupon(tenantId, customerId, coupon.id)
                .filter { it.status == 'UNUSED' }
                .orElseThrow {
                    new ApiException.Conflict("优惠券 $code 未领取或已使用", 'COUPON_NOT_CLAIMED')
                }
        // 有效期
        Instant now = Instant.now()
        if (now.isBefore(coupon.validFrom) || now.isAfter(coupon.validTo)) {
            throw new ApiException.Conflict("优惠券 $code 不在有效期内", 'COUPON_EXPIRED')
        }
        // 最低消费
        if (orderCents < coupon.minOrderCents) {
            throw new ApiException.Conflict("订单金额 $orderCents 未达到最低消费 $coupon.minOrderCents", 'COUPON_MIN_NOT_MET')
        }
        long discount = 0L
        if (coupon.type == 'FIXED_AMOUNT') {
            discount = Math.min(coupon.valueCents ?: 0L, orderCents)
        } else if (coupon.type == 'FIXED_PERCENT') {
            long pct = coupon.percent ?: 100L
            discount = orderCents * pct / 100L
            if (coupon.maxDiscountCents != null) {
                discount = Math.min(discount, coupon.maxDiscountCents)
            }
        }
        log.info('coupon discount tenant={} code={} orderCents={} discount={}', tenantId, code, orderCents, discount)
        discount
    }

    /** 下单成功后标记优惠券已用（条件迁移，防并发重复）。 */
    void markUsed(String tenantId, String customerId, String code, String orderNo) {
        Coupon coupon = couponRepo.findActiveByCode(tenantId, code).orElse(null)
        if (coupon == null) return
        int moved = customerCouponRepo.markUsed(tenantId, customerId, coupon.id, orderNo, Instant.now())
        if (moved == 1) {
            couponRepo.incrementUsedCount(tenantId, coupon.id)
            log.info('coupon used tenant={} customer={} code={} order={}', tenantId, customerId, code, orderNo)
        }
    }
}
