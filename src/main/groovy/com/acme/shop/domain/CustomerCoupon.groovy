package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 用户领取的优惠券实例（v4.13 P1-7）。
 * 一个用户可领取同一 coupon 一次，使用后关联订单号。
 */
@CompileStatic
@Serdeable
@MappedEntity('customer_coupon')
class CustomerCoupon {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('customer_id')
    String customerId

    @MappedProperty('coupon_id')
    Long couponId

    @MappedProperty('order_no')
    String orderNo

    /** UNUSED / USED / EXPIRED */
    @MappedProperty('status')
    String status = 'UNUSED'

    @MappedProperty('claimed_at')
    Instant claimedAt = Instant.now()

    @MappedProperty('used_at')
    Instant usedAt

    CustomerCoupon() {}

    CustomerCoupon(String tenantId, String customerId, Long couponId) {
        this.tenantId = tenantId
        this.customerId = customerId
        this.couponId = couponId
    }
}
