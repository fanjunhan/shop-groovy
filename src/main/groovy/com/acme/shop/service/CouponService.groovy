package com.acme.shop.service

import com.acme.shop.domain.Coupon
import com.acme.shop.domain.CustomerCoupon
import com.acme.shop.error.ApiException
import com.acme.shop.repo.CouponRepository
import com.acme.shop.repo.CustomerCouponRepository
import groovy.transform.CompileStatic
import jakarta.inject.Singleton
import jakarta.transaction.Transactional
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

    /**
     * 创建券模板。FIXED_AMOUNT 需 valueCents > 0；FIXED_PERCENT 的 percent 表示「几折的十进制×10」，
     * 即 percent=80 为 8 折（顾客付 80%，抵扣 20%），合法范围 1..99。
     */
    Coupon createCoupon(String tenantId, String code, String name, String type,
                         Long valueCents, Integer percent, long minOrderCents,
                         Long maxDiscountCents, Instant validFrom, Instant validTo, long totalCount) {
        if (type != 'FIXED_AMOUNT' && type != 'FIXED_PERCENT') {
            throw new ApiException.BadRequest("未知券类型 $type", 'COUPON_TYPE_INVALID')
        }
        if (type == 'FIXED_AMOUNT' && (valueCents == null || valueCents <= 0)) {
            throw new ApiException.BadRequest('FIXED_AMOUNT 券必须提供正整数 valueCents', 'COUPON_VALUE_INVALID')
        }
        if (type == 'FIXED_PERCENT' && (percent == null || percent <= 0 || percent >= 100)) {
            throw new ApiException.BadRequest('FIXED_PERCENT 券 percent 须在 1..99 之间（80 表示 8 折）', 'COUPON_PERCENT_INVALID')
        }
        if (minOrderCents < 0 || totalCount <= 0) {
            throw new ApiException.BadRequest('minOrderCents 不能为负，totalCount 必须为正', 'COUPON_PARAM_INVALID')
        }
        if (validFrom == null || validTo == null || !validTo.isAfter(validFrom)) {
            throw new ApiException.BadRequest('有效期非法：validTo 必须晚于 validFrom', 'COUPON_VALIDITY_INVALID')
        }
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
        try {
            couponRepo.save(c)
        } catch (Exception e) {
            // 并发创建撞 UNIQUE(tenant_id, code)：转 409，不抛裸 500
            if (isUniqueViolation(e)) {
                throw new ApiException.Conflict("优惠券码 $code 已存在", 'COUPON_CODE_DUPLICATE')
            }
            throw e
        }
        log.info('coupon created tenant={} code={} type={}', tenantId, code, type)
        c
    }

    // ============ 用户 ============

    /**
     * 用户领取优惠券。先条件 UPDATE 原子占发行名额（claimed_count < total_count），
     * 再写领取实例；并发重复领取撞唯一约束时抛 Conflict 触发事务回滚，名额自动退还。
     */
    @Transactional(rollbackOn = Throwable)
    CustomerCoupon claim(String tenantId, String customerId, String code) {
        Coupon coupon = couponRepo.findActiveByCode(tenantId, code).orElseThrow {
            new ApiException.NotFound("优惠券 $code 不存在", 'COUPON_NOT_FOUND')
        }
        Instant now = Instant.now()
        if (now.isBefore(coupon.validFrom) || now.isAfter(coupon.validTo)) {
            throw new ApiException.Conflict("优惠券 $code 不在有效期内", 'COUPON_EXPIRED')
        }
        // 快速失败：已领过不占发行名额（并发下仍由唯一索引兜底）
        if (customerCouponRepo.findByCustomerAndCoupon(tenantId, customerId, coupon.id).present) {
            throw new ApiException.Conflict("已领取过该优惠券", 'COUPON_ALREADY_CLAIMED')
        }
        if (couponRepo.claimQuota(tenantId, coupon.id) != 1) {
            throw new ApiException.Conflict("优惠券 $code 已领完", 'COUPON_EXHAUSTED')
        }
        try {
            CustomerCoupon cc = customerCouponRepo.save(new CustomerCoupon(tenantId, customerId, coupon.id))
            log.info('coupon claimed tenant={} customer={} code={}', tenantId, customerId, code)
            return cc
        } catch (Exception e) {
            if (isUniqueViolation(e)) {
                // 抛出异常使事务回滚，已占用的 claimed_count 一并回退
                throw new ApiException.Conflict("已领取过该优惠券", 'COUPON_ALREADY_CLAIMED')
            }
            throw e
        }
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
        long discount
        if (coupon.type == 'FIXED_AMOUNT') {
            discount = Math.min(coupon.valueCents ?: 0L, orderCents)
        } else if (coupon.type == 'FIXED_PERCENT') {
            // percent=80 表示 8 折：顾客付 80%，抵扣 (100 - 80)% = 20%，不是抵扣 80%
            Integer p = coupon.percent
            if (p == null || p <= 0 || p >= 100) {
                throw new ApiException.Conflict('优惠券折扣配置非法', 'COUPON_PERCENT_INVALID')
            }
            discount = orderCents * (100L - p.longValue()) / 100L
            if (coupon.maxDiscountCents != null) {
                discount = Math.min(discount, coupon.maxDiscountCents)
            }
            discount = Math.max(0L, Math.min(discount, orderCents))
        } else {
            throw new ApiException.BadRequest("未知券类型 ${coupon.type}", 'COUPON_TYPE_INVALID')
        }
        log.info('coupon discount tenant={} code={} orderCents={} discount={}', tenantId, code, orderCents, discount)
        discount
    }

    /**
     * 下单成功后标记优惠券已用（条件迁移 + 模板计数同事务）。
     * 同一订单重复调用幂等成功；被其它订单占用则抛 COUPON_ALREADY_USED，绝不静默放过。
     */
    @Transactional(rollbackOn = Throwable)
    void markUsed(String tenantId, String customerId, String code, String orderNo) {
        Coupon coupon = couponRepo.findActiveByCode(tenantId, code).orElse(null)
        if (coupon == null) return
        int moved = customerCouponRepo.markUsed(tenantId, customerId, coupon.id, orderNo, Instant.now())
        if (moved == 1) {
            if (couponRepo.incrementUsedCount(tenantId, coupon.id) != 1) {
                throw new ApiException.Conflict('优惠券核销计数已达上限，无法核销', 'COUPON_USAGE_LIMIT')
            }
            log.info('coupon used tenant={} customer={} code={} order={}', tenantId, customerId, code, orderNo)
            return
        }
        def cur = customerCouponRepo.findByCustomerAndCoupon(tenantId, customerId, coupon.id).orElse(null)
        if (cur != null && cur.status == 'USED' && orderNo == cur.orderNo) {
            return // 同一订单重试，幂等放行
        }
        throw new ApiException.Conflict("优惠券 $code 已被使用或不属于该订单", 'COUPON_ALREADY_USED')
    }

    private static boolean isUniqueViolation(Exception e) {
        String msg = (e.message ?: '').toLowerCase(Locale.ROOT)
        msg.contains('unique') || msg.contains('duplicate') || msg.contains('violation') || msg.contains('constraint')
    }
}
