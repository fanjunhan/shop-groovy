-- ============================================================
-- 评审修复（H2 / PostgreSQL 双兼容）：
-- 1) coupon.claimed_count：单独记录已发放（已领取）数量，与 used_count（已核销）解耦，
--    配合条件 UPDATE 防止发行总量超发。
-- 2) shop_order.paid_at：记录进入 PAID 的时刻，供发货超时按「支付后 N 天未发货」判定。
-- ============================================================

ALTER TABLE coupon ADD COLUMN IF NOT EXISTS claimed_count BIGINT NOT NULL DEFAULT 0;
UPDATE coupon
   SET claimed_count = (SELECT COUNT(*) FROM customer_coupon cc
                         WHERE cc.coupon_id = coupon.id AND cc.tenant_id = coupon.tenant_id)
 WHERE claimed_count = 0;

ALTER TABLE shop_order ADD COLUMN IF NOT EXISTS paid_at TIMESTAMP WITH TIME ZONE;
UPDATE shop_order SET paid_at = created_at WHERE status = 'PAID' AND paid_at IS NULL;
