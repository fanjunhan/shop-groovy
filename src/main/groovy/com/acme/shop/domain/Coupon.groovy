package com.acme.shop.domain

import groovy.transform.CompileStatic
import io.micronaut.core.annotation.Nullable
import io.micronaut.data.annotation.*
import io.micronaut.serde.annotation.Serdeable

import java.time.Instant

/**
 * 优惠券模板（v4.13 P1-7）。
 *
 * <p>支持两种类型：
 * <ul>
 *   <li>{@code FIXED_AMOUNT}：固定金额抵扣（如满 100 减 20）</li>
 *   <li>{@code FIXED_PERCENT}：折扣百分比（如 8 折，即 percent=80）</li>
 * </ul>
 */
@CompileStatic
@Serdeable
@MappedEntity('coupon')
class Coupon {

    @Id @GeneratedValue(GeneratedValue.Type.AUTO)
    Long id

    @MappedProperty('tenant_id')
    String tenantId

    @MappedProperty('code')
    String code

    @MappedProperty('name')
    String name

    /** FIXED_AMOUNT / FIXED_PERCENT */
    @MappedProperty('type')
    String type

    @MappedProperty('value_cents')
    @Nullable
    Long valueCents

    /** 折扣百分比（0-100，80 = 8折） */
    @MappedProperty('percent')
    @Nullable
    Integer percent

    @MappedProperty('min_order_cents')
    long minOrderCents = 0L

    @MappedProperty('max_discount_cents')
    @Nullable
    Long maxDiscountCents

    @MappedProperty('valid_from')
    Instant validFrom

    @MappedProperty('valid_to')
    Instant validTo

    @MappedProperty('total_count')
    long totalCount = 100L

    /** 已发放（已领取）张数，用于发行总量控制；核销数见 usedCount。 */
    @MappedProperty('claimed_count')
    long claimedCount = 0L

    @MappedProperty('used_count')
    long usedCount = 0L

    @MappedProperty('active')
    boolean active = true

    @MappedProperty('created_at')
    Instant createdAt = Instant.now()

    Coupon() {}

    Coupon(String tenantId, String code, String name, String type, long minOrderCents) {
        this.tenantId = tenantId
        this.code = code
        this.name = name
        this.type = type
        this.minOrderCents = minOrderCents
    }
}
