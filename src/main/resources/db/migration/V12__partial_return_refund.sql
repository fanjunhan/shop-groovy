-- ============================================================
-- v4.10 新增：部分金额退货退款
-- shop_return 表新增 refund_amount_cents（申请退款金额）与 order_amount_cents（订单金额快照）
-- 用于区分「退差价/小额度补偿」与「全额退货退款」。
-- ============================================================

ALTER TABLE order_return ADD COLUMN IF NOT EXISTS refund_amount_cents BIGINT;
ALTER TABLE order_return ADD COLUMN IF NOT EXISTS order_amount_cents BIGINT;

-- 加速按退款金额排查
CREATE INDEX IF NOT EXISTS idx_return_refund_amount ON order_return(tenant_id, refund_amount_cents);
