-- v3.9 支付单/退款单列表筛选与搜索索引。
-- 全部使用 IF NOT EXISTS，兼容存量库与重复执行。

CREATE INDEX IF NOT EXISTS idx_payment_tenant_created ON shop_payment(tenant_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_customer_created ON shop_payment(tenant_id, customer_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_status ON shop_payment(tenant_id, status, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_channel ON shop_payment(tenant_id, channel, id DESC);

CREATE INDEX IF NOT EXISTS idx_refund_tenant_created ON shop_refund(tenant_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_tenant_customer_created ON shop_refund(tenant_id, customer_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_tenant_status ON shop_refund(tenant_id, status, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_pay_no ON shop_refund(tenant_id, pay_no, id DESC);
