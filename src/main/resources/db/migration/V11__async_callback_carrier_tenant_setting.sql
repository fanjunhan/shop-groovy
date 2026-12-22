-- ============================================================
-- v4.8 新增：退款回调幂等、承运商物流自动同步、租户级配置
-- 全部为新增表/新增列，不影响存量数据
-- ============================================================

-- P2：退款回调收据——渠道异步退款通知的重放屏障
-- 唯一索引保证并发重复投递只入账一次
CREATE TABLE IF NOT EXISTS refund_callback_receipt (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id     VARCHAR(32) NOT NULL,
  refund_no     VARCHAR(40) NOT NULL,
  channel       VARCHAR(24) NOT NULL,
  event_id      VARCHAR(96) NOT NULL,
  outcome       VARCHAR(24) NOT NULL,  -- SUCCEEDED|FAILED
  created_at    TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_refund_callback_event UNIQUE (tenant_id, channel, event_id)
);
CREATE INDEX IF NOT EXISTS idx_rcb_refund ON refund_callback_receipt(refund_no, id);

-- P3：shop_order 增加承运商标识列（NULL 表示未指定）
ALTER TABLE shop_order ADD COLUMN IF NOT EXISTS carrier VARCHAR(24);
CREATE INDEX IF NOT EXISTS idx_order_carrier ON shop_order(tenant_id, carrier, status);

-- P3：order_tracking_event 增加承运商事件ID（用于去重）
ALTER TABLE order_tracking_event ADD COLUMN IF NOT EXISTS carrier_event_id VARCHAR(96);
CREATE INDEX IF NOT EXISTS idx_tracking_carrier_event ON order_tracking_event(tenant_id, carrier_event_id);

-- P4：租户级配置表——KV 形式，key 唯一
CREATE TABLE IF NOT EXISTS tenant_setting (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id     VARCHAR(32) NOT NULL,
  setting_key   VARCHAR(64) NOT NULL,
  setting_value VARCHAR(500) NOT NULL,
  description   VARCHAR(200),
  created_at    TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
  updated_at    TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_tenant_setting UNIQUE (tenant_id, setting_key)
);
CREATE INDEX IF NOT EXISTS idx_setting_tenant ON tenant_setting(tenant_id);
