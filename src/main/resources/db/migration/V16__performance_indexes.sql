-- ============================================================
-- 性能评审修复（H2 / PostgreSQL 双兼容）：
-- 1) 订单/支付/退款/退货按单号查询（去掉 LOWER() 包裹后可用索引）；
-- 2) 定时扫描改为 paid_at / fulfilled_at 直接范围扫描（无 COALESCE）；
-- 3) 发件箱按状态+下次重试时间排序扫描。
-- ============================================================

CREATE INDEX IF NOT EXISTS idx_order_status_paid_at      ON shop_order(status, paid_at, id);
CREATE INDEX IF NOT EXISTS idx_order_tenant_order_no     ON shop_order(tenant_id, order_no);
CREATE INDEX IF NOT EXISTS idx_order_tenant_fulfilled_at ON shop_order(tenant_id, fulfilled_at, id);

CREATE INDEX IF NOT EXISTS idx_payment_tenant_pay_no     ON shop_payment(tenant_id, pay_no);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_order_no   ON shop_payment(tenant_id, order_no);

CREATE INDEX IF NOT EXISTS idx_refund_tenant_order_no    ON shop_refund(tenant_id, order_no);
CREATE INDEX IF NOT EXISTS idx_return_tenant_order_no    ON order_return(tenant_id, order_no);

CREATE INDEX IF NOT EXISTS idx_outbox_status_attempt     ON outbox_event(status, next_attempt_at, id);
