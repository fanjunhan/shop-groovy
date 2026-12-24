-- ============================================================
-- v4.13 P1-6: 发票/开票模块
-- ============================================================
CREATE TABLE IF NOT EXISTS invoice (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    order_no VARCHAR(64) NOT NULL,
    invoice_no VARCHAR(64) NOT NULL,
    title VARCHAR(200) NOT NULL,
    tax_no VARCHAR(32),
    amount_cents BIGINT NOT NULL,
    currency VARCHAR(8) NOT NULL DEFAULT 'CNY',
    status VARCHAR(20) NOT NULL DEFAULT 'ISSUED',  -- ISSUED / VOID
    issued_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (tenant_id, invoice_no)
);
CREATE INDEX IF NOT EXISTS idx_invoice_order ON invoice(tenant_id, order_no);

-- ============================================================
-- v4.13 P1-7: 优惠券/促销引擎
-- ============================================================
CREATE TABLE IF NOT EXISTS coupon (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(200) NOT NULL,
    type VARCHAR(20) NOT NULL,           -- FIXED_AMOUNT / FIXED_PERCENT
    value_cents BIGINT,                   -- 固定金额抵扣（分）
    percent INTEGER,                      -- 折扣百分比（0-100，如 80 = 8折）
    min_order_cents BIGINT NOT NULL DEFAULT 0,
    max_discount_cents BIGINT,           -- 最高抵扣金额（百分比券用）
    valid_from TIMESTAMP WITH TIME ZONE NOT NULL,
    valid_to TIMESTAMP WITH TIME ZONE NOT NULL,
    total_count BIGINT NOT NULL DEFAULT 100,
    used_count BIGINT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (tenant_id, code)
);

CREATE TABLE IF NOT EXISTS customer_coupon (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    customer_id VARCHAR(64) NOT NULL,
    coupon_id BIGINT NOT NULL,
    order_no VARCHAR(64),                 -- 使用时关联订单
    status VARCHAR(20) NOT NULL DEFAULT 'UNUSED',  -- UNUSED / USED / EXPIRED
    claimed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    used_at TIMESTAMP WITH TIME ZONE,
    UNIQUE (tenant_id, customer_id, coupon_id)
);
CREATE INDEX IF NOT EXISTS idx_customer_coupon_customer ON customer_coupon(tenant_id, customer_id, status);

-- ============================================================
-- v4.13 P1-9: 租户配额
-- ============================================================
CREATE TABLE IF NOT EXISTS tenant_quota (
    tenant_id VARCHAR(64) NOT NULL,
    quota_key VARCHAR(64) NOT NULL,       -- 如 daily_orders / daily_payments
    quota_value BIGINT NOT NULL,
    window_seconds INTEGER NOT NULL DEFAULT 86400,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, quota_key)
);

-- ============================================================
-- v4.13 P1-10: 分布式锁（基于 Redis，无需表，仅记录配置）
-- ============================================================
