-- v4.3 订单履约发货：物流单号与发货时间。IF NOT EXISTS 兼容存量库与重复执行。

ALTER TABLE shop_order ADD COLUMN IF NOT EXISTS tracking_no VARCHAR(64);
ALTER TABLE shop_order ADD COLUMN IF NOT EXISTS fulfilled_at TIMESTAMPTZ;
