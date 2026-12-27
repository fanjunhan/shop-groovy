-- v2 本地/H2 建表脚本（生产由 Flyway/Liquibase 管理，Aurora PostgreSQL 方言）
CREATE TABLE IF NOT EXISTS product (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  sku VARCHAR(64) NOT NULL,
  name VARCHAR(200) NOT NULL,
  price_cents BIGINT NOT NULL,
  currency VARCHAR(8) DEFAULT 'CNY',
  active BOOLEAN DEFAULT TRUE,
  version INT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_product_tenant_sku UNIQUE (tenant_id, sku)
);
CREATE INDEX IF NOT EXISTS idx_product_tenant ON product(tenant_id, active);

CREATE TABLE IF NOT EXISTS inventory_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  product_id BIGINT NOT NULL,
  bucket INT NOT NULL,
  available INT NOT NULL,
  reserved INT DEFAULT 0,
  version INT DEFAULT 0,
  CONSTRAINT uk_inv_tenant_product_bucket UNIQUE (tenant_id, product_id, bucket)
);
CREATE INDEX IF NOT EXISTS idx_inv_tenant_product ON inventory_item(tenant_id, product_id);

CREATE TABLE IF NOT EXISTS shop_order (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  order_no VARCHAR(40) NOT NULL,
  customer_id VARCHAR(64) NOT NULL,
  idempotency_key VARCHAR(64) NOT NULL,
  status VARCHAR(20) DEFAULT 'CREATED',
  total_cents BIGINT NOT NULL,
  currency VARCHAR(8) DEFAULT 'CNY',
  expires_at TIMESTAMP NULL,
  tracking_no VARCHAR(64) NULL,
  fulfilled_at TIMESTAMP NULL,
  received_at TIMESTAMP NULL,
  paid_at TIMESTAMP NULL,
  version INT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_order_tenant_idem UNIQUE (tenant_id, idempotency_key),
  CONSTRAINT uk_order_tenant_no UNIQUE (tenant_id, order_no)
);
CREATE INDEX IF NOT EXISTS idx_order_tenant_customer ON shop_order(tenant_id, customer_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_order_expiry ON shop_order(status, expires_at);

CREATE TABLE IF NOT EXISTS order_tracking_event (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  order_id BIGINT NOT NULL,
  order_no VARCHAR(40) NOT NULL,
  tracking_no VARCHAR(64) NULL,
  description VARCHAR(200) NOT NULL,
  location VARCHAR(64) NULL,
  occurred_at TIMESTAMP NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_tracking_tenant_order ON order_tracking_event(tenant_id, order_no, occurred_at, id);

-- v4.7 售后退货单（本地 H2；PostgreSQL 部分唯一索引见 V10）
CREATE TABLE IF NOT EXISTS order_return (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  return_no VARCHAR(40) NOT NULL,
  order_id BIGINT NOT NULL,
  order_no VARCHAR(40) NOT NULL,
  customer_id VARCHAR(64) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'REQUESTED',
  previous_order_status VARCHAR(20) NOT NULL,
  reason VARCHAR(200) NULL,
  reject_reason VARCHAR(200) NULL,
  return_tracking_no VARCHAR(64) NULL,
  refund_no VARCHAR(40) NULL,
  failure_message VARCHAR(300) NULL,
  approved_at TIMESTAMP NULL,
  rejected_at TIMESTAMP NULL,
  received_at TIMESTAMP NULL,
  refunded_at TIMESTAMP NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  version INT DEFAULT 0,
  CONSTRAINT uk_return_tenant_no UNIQUE (tenant_id, return_no)
);
CREATE INDEX IF NOT EXISTS idx_return_tenant_order ON order_return(tenant_id, order_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_return_tenant_status ON order_return(tenant_id, status, id DESC);
CREATE INDEX IF NOT EXISTS idx_return_tenant_customer ON order_return(tenant_id, customer_id, id DESC);

CREATE TABLE IF NOT EXISTS order_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  order_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  sku VARCHAR(64),
  name VARCHAR(200),
  qty INT NOT NULL,
  unit_price_cents BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_item_tenant_order ON order_item(tenant_id, order_id);

CREATE TABLE IF NOT EXISTS cart_item (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(32) NOT NULL,
  customer_id VARCHAR(64) NOT NULL,
  product_id BIGINT NOT NULL,
  sku VARCHAR(64),
  name VARCHAR(200),
  qty INT NOT NULL,
  unit_price_cents BIGINT NOT NULL,
  added_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_cart_tenant_customer_product UNIQUE (tenant_id, customer_id, product_id)
);
CREATE INDEX IF NOT EXISTS idx_cart_tenant_customer ON cart_item(tenant_id, customer_id);

-- PostgreSQL 追加（SaaS 池化租户强隔离）：
-- ALTER TABLE product ENABLE ROW LEVEL SECURITY;
-- CREATE POLICY tenant_isolation ON product USING (tenant_id = current_setting('app.tenant_id'));

-- ============================================================
-- v3.1 新增：修复项 1/2/3 所需的三张表
-- 全部为新增表，不影响存量数据；上线顺序见 README「迁移与上线」。
-- ============================================================

-- 修复项 1：幂等抢占记录（关系库实现；DynamoDB 后端不需要此表）
-- 抢占靠唯一索引 + ON CONFLICT DO NOTHING，等价 DynamoDB 条件写
CREATE TABLE IF NOT EXISTS idempotency_record (
  pk               VARCHAR(160) NOT NULL PRIMARY KEY,
  status           VARCHAR(16)  NOT NULL DEFAULT 'IN_PROGRESS',  -- IN_PROGRESS|COMPLETED|FAILED
  request_hash     VARCHAR(64),
  owner_token      VARCHAR(64),
  response_json    VARCHAR(4000),
  response_status  INT,
  lease_until      BIGINT       NOT NULL DEFAULT 0,
  created_at       TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  expires_at       BIGINT       NOT NULL
);
-- 租约过期扫描：兜底任务按 lease_until 找僵死记录
CREATE INDEX IF NOT EXISTS idx_idem_lease ON idempotency_record(status, lease_until);

-- 修复项 2：事务性发件箱
CREATE TABLE IF NOT EXISTS outbox_event (
  id               BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id        VARCHAR(32)  NOT NULL,
  aggregate_type   VARCHAR(32)  NOT NULL,
  aggregate_id     VARCHAR(64)  NOT NULL,
  event_type       VARCHAR(64)  NOT NULL,
  payload          VARCHAR(8000) NOT NULL,
  status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING',  -- PENDING|CLAIMED|SENT|DEAD
  attempts         INT          NOT NULL DEFAULT 0,
  next_attempt_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  claimed_by       VARCHAR(96),
  claimed_at       TIMESTAMP,
  last_error       VARCHAR(600),
  created_at       TIMESTAMP    DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_outbox_due ON outbox_event(status, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_outbox_tenant_status ON outbox_event(tenant_id, status, id DESC);
CREATE INDEX IF NOT EXISTS idx_outbox_aggregate ON outbox_event(aggregate_type, aggregate_id);

-- 修复项 3：库存预留租约（订单 PENDING_STOCK 期间占用，确认/取消/对账时终结）
CREATE TABLE IF NOT EXISTS stock_reservation (
  id               BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id        VARCHAR(32)  NOT NULL,
  order_id         BIGINT       NOT NULL,
  product_id       BIGINT       NOT NULL,
  sku              VARCHAR(64),
  qty              INT          NOT NULL,
  bucket_index     INT          NOT NULL DEFAULT -1,   -- -1 表示尚未真正扣减，对账须跳过
  status           VARCHAR(16)  NOT NULL DEFAULT 'RESERVED', -- RESERVED|COMMITTED|RELEASED
  expires_at       TIMESTAMP    NOT NULL,
  created_at       TIMESTAMP    DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_resv_order ON stock_reservation(order_id, status);
CREATE INDEX IF NOT EXISTS idx_resv_expiry ON stock_reservation(status, expires_at);
CREATE INDEX IF NOT EXISTS idx_resv_tenant ON stock_reservation(tenant_id, order_id);

-- v3.1 订单状态扩展：新增 PENDING_STOCK / EXPIRED，并补充两列。
-- 说明：H2 不支持 ADD COLUMN IF NOT EXISTS，故新库（schema-generate=create-drop）
-- 直接由实体注解建列；以下语句仅用于<b>存量库升级</b>，重复执行会报列已存在，属预期。
-- PostgreSQL 存量库请用：ALTER TABLE shop_order ADD COLUMN IF NOT EXISTS ...
-- ALTER TABLE shop_order ADD COLUMN idem_owner   VARCHAR(64);
-- ALTER TABLE shop_order ADD COLUMN cancel_reason VARCHAR(64);
-- 注意：status 列原定义 VARCHAR(20)，已可容纳 PENDING_STOCK(13) / EXPIRED，无需改列定义。

-- PostgreSQL 追加（SaaS 池化租户强隔离，v3.1 新表同样需要）：
-- ALTER TABLE outbox_event      ENABLE ROW LEVEL SECURITY;
-- ALTER TABLE stock_reservation ENABLE ROW LEVEL SECURITY;
-- ALTER TABLE idempotency_record ENABLE ROW LEVEL SECURITY;
-- CREATE POLICY tenant_isolation ON outbox_event
--   USING (tenant_id = current_setting('app.tenant_id', true));
-- CREATE POLICY tenant_isolation ON stock_reservation
--   USING (tenant_id = current_setting('app.tenant_id', true));

-- ============================================================
-- v3.2 新增：支付域三张表（全部新增，不影响存量数据）
-- ============================================================

-- 支付单：一笔支付尝试。一个订单可有多条（失败后重试换新单），
-- 但同一时刻最多一条 PENDING，由 uk_payment_order_active 保证。
CREATE TABLE IF NOT EXISTS shop_payment (
  id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id          VARCHAR(32)  NOT NULL,
  pay_no             VARCHAR(40)  NOT NULL,
  order_id           BIGINT       NOT NULL,
  order_no           VARCHAR(40)  NOT NULL,
  customer_id        VARCHAR(64)  NOT NULL,
  channel            VARCHAR(24)  NOT NULL,
  channel_trade_no   VARCHAR(96),
  status             VARCHAR(16)  NOT NULL DEFAULT 'PENDING',  -- PENDING|PAID|FAILED|CLOSED
  pay_amount_cents   BIGINT       NOT NULL,
  currency           VARCHAR(8)   DEFAULT 'CNY',
  expires_at         TIMESTAMP    NULL,
  paid_at            TIMESTAMP    NULL,
  failure_code       VARCHAR(48),
  failure_message    VARCHAR(300),
  idempotency_key    VARCHAR(160) NOT NULL,
  created_at         TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  updated_at         TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  version            INT          DEFAULT 0,
  CONSTRAINT uk_payment_tenant_payno UNIQUE (tenant_id, pay_no)
);
CREATE INDEX IF NOT EXISTS idx_payment_order      ON shop_payment(tenant_id, order_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_status_exp ON shop_payment(status, expires_at);
CREATE INDEX IF NOT EXISTS idx_payment_stale      ON shop_payment(status, updated_at);
CREATE INDEX IF NOT EXISTS idx_payment_channel_trade ON shop_payment(channel_trade_no);
-- 同一订单只允许一条可支付单（幂等核心约束）
CREATE UNIQUE INDEX IF NOT EXISTS uk_payment_order_active ON shop_payment(tenant_id, order_id)
  WHERE status = 'PENDING';

-- 回调收据：渠道通知的重放屏障。唯一索引是「并发重复投递只入账一次」的根本保证。
CREATE TABLE IF NOT EXISTS payment_callback_receipt (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id     VARCHAR(32) NOT NULL,
  payment_id    BIGINT      NOT NULL,
  channel       VARCHAR(24) NOT NULL,
  event_id      VARCHAR(96) NOT NULL,
  outcome       VARCHAR(24) NOT NULL,
  created_at    TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_payment_channel_event UNIQUE (tenant_id, channel, event_id)
);
CREATE INDEX IF NOT EXISTS idx_receipt_payment ON payment_callback_receipt(payment_id, id);
CREATE INDEX IF NOT EXISTS idx_receipt_created ON payment_callback_receipt(created_at);

-- 支付台账：只追加的资金流水，用于对账与举证。
CREATE TABLE IF NOT EXISTS payment_ledger (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id         VARCHAR(32) NOT NULL,
  payment_id        BIGINT      NOT NULL,
  pay_no            VARCHAR(40) NOT NULL,
  order_no          VARCHAR(40) NOT NULL,
  action            VARCHAR(24) NOT NULL,  -- CREATED|CHARGE_CREATED|PAID|FAILED|CLOSED|REFUNDED|RECONCILE_MISMATCH
  amount_cents      BIGINT      NOT NULL DEFAULT 0,
  currency          VARCHAR(8)  DEFAULT 'CNY',
  channel           VARCHAR(24),
  channel_trade_no  VARCHAR(96),
  source            VARCHAR(24),           -- CALLBACK|QUERY_BACKFILL|EXPIRY_JOB|CHARGE|RETRY|ORDER_CANCEL|RECONCILE
  raw_payload       VARCHAR(4000),
  occurred_at       TIMESTAMP   DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_ledger_payment ON payment_ledger(tenant_id, payment_id, id);
CREATE INDEX IF NOT EXISTS idx_ledger_payno   ON payment_ledger(pay_no, id);
CREATE INDEX IF NOT EXISTS idx_ledger_money   ON payment_ledger(action, occurred_at);

-- v3.7 新增：退款单（订单全额退款）
CREATE TABLE IF NOT EXISTS shop_refund (
  id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id          VARCHAR(32)  NOT NULL,
  refund_no          VARCHAR(40)  NOT NULL,
  order_id           BIGINT       NOT NULL,
  order_no           VARCHAR(40)  NOT NULL,
  payment_id         BIGINT       NOT NULL,
  pay_no             VARCHAR(40)  NOT NULL,
  customer_id        VARCHAR(64)  NOT NULL,
  amount_cents       BIGINT       NOT NULL,
  currency           VARCHAR(8)   DEFAULT 'CNY',
  channel            VARCHAR(24)  NOT NULL,
  channel_refund_no  VARCHAR(96),
  status             VARCHAR(16)  NOT NULL DEFAULT 'PENDING',  -- PENDING|SUCCEEDED|FAILED
  reason             VARCHAR(200),
  return_no          VARCHAR(40) NULL,
  failure_message    VARCHAR(300),
  created_at         TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  updated_at         TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  version            INT          DEFAULT 0,
  CONSTRAINT uk_refund_tenant_refundno UNIQUE (tenant_id, refund_no)
);
CREATE INDEX IF NOT EXISTS idx_refund_order ON shop_refund(tenant_id, order_id, id DESC);

-- v3.9 列表筛选与搜索索引
CREATE INDEX IF NOT EXISTS idx_payment_tenant_created ON shop_payment(tenant_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_customer_created ON shop_payment(tenant_id, customer_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_status ON shop_payment(tenant_id, status, id DESC);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_channel ON shop_payment(tenant_id, channel, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_tenant_created ON shop_refund(tenant_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_tenant_customer_created ON shop_refund(tenant_id, customer_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_tenant_status ON shop_refund(tenant_id, status, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_pay_no ON shop_refund(tenant_id, pay_no, id DESC);
CREATE INDEX IF NOT EXISTS idx_refund_return_no ON shop_refund(tenant_id, return_no);

-- H2 不支持部分索引（WHERE 子句），上面两条在 H2 下会建全量唯一索引或报错，
-- 属预期差异：本地测试依赖实体层校验兜底，生产 PostgreSQL 才有真正的部分索引语义。
-- PostgreSQL 侧建议追加：
-- ALTER TABLE shop_payment        ENABLE ROW LEVEL SECURITY;
-- ALTER TABLE payment_ledger      ENABLE ROW LEVEL SECURITY;
-- ALTER TABLE payment_callback_receipt ENABLE ROW LEVEL SECURITY;
-- CREATE POLICY tenant_isolation ON shop_payment USING (tenant_id = current_setting('app.tenant_id', true));
-- CREATE POLICY tenant_isolation ON payment_ledger USING (tenant_id = current_setting('app.tenant_id', true));

-- ============================================================
-- v3.3 新增：租户登录
-- ============================================================

-- 租户用户表。一个租户下可以有多个用户（不同 role），
-- 登录后 JWT 里携带 tenant_id + user_id + role，鉴权过滤器
-- 从 token 解析并注入 TenantContext + UserContext。
CREATE TABLE IF NOT EXISTS tenant_user (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id       VARCHAR(32)   NOT NULL,
  username        VARCHAR(64)   NOT NULL,
  password_hash   VARCHAR(128)  NOT NULL,                -- BCrypt, $2a$10$...
  role            VARCHAR(24)   NOT NULL DEFAULT 'CUSTOMER',  -- CUSTOMER|ADMIN
  display_name    VARCHAR(100)   NULL,
  active          BOOLEAN       NOT NULL DEFAULT TRUE,
  token_version   INT           NOT NULL DEFAULT 0,      -- v3.8 登出/禁用即时失效
  last_login_at   TIMESTAMP,
  created_at      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
  updated_at      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_tenant_user UNIQUE (tenant_id, username)
);
CREATE INDEX IF NOT EXISTS idx_user_tenant_active ON tenant_user(tenant_id, active);

-- PostgreSQL 追加：
-- ALTER TABLE tenant_user ENABLE ROW LEVEL SECURITY;
-- CREATE POLICY tenant_isolation ON tenant_user USING (tenant_id = current_setting('app.tenant_id', true));

-- ============================================================
-- v3.4 新增：事件消费去重表（SQS 消费者精确一次处理）
-- ============================================================

-- pk 约定：IDEM#{tenantId}#evt#{eventId}，主键唯一约束是并发重复消息只处理一次的保证。
-- 生产使用 DynamoDB 幂等表时可不用本表；JDBC 去重/本地测试使用。
CREATE TABLE IF NOT EXISTS event_consume_record (
  pk           VARCHAR(200) PRIMARY KEY,
  tenant_id    VARCHAR(32)  NOT NULL,
  event_id     VARCHAR(96)  NOT NULL,
  consumed_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_event_consume_tenant ON event_consume_record(tenant_id, consumed_at DESC);

-- ============================================================
-- v3.8 新增：刷新令牌（轮换 + 复用检测）
-- ============================================================

CREATE TABLE IF NOT EXISTS refresh_token (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id         VARCHAR(32)  NOT NULL,
  user_id           BIGINT       NOT NULL,
  token_hash        VARCHAR(64)  NOT NULL,
  family_id         VARCHAR(64)  NOT NULL,
  expires_at        TIMESTAMP    NOT NULL,
  revoked_at        TIMESTAMP,
  replaced_by_hash  VARCHAR(64),
  created_at        TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_refresh_token_hash UNIQUE (token_hash)
);
CREATE INDEX IF NOT EXISTS idx_refresh_user ON refresh_token(tenant_id, user_id, id);
CREATE INDEX IF NOT EXISTS idx_refresh_family ON refresh_token(family_id);

-- ============================================================
-- v4.0 新增：操作审计日志
-- ============================================================

CREATE TABLE IF NOT EXISTS audit_log (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id       VARCHAR(32)   NOT NULL,
  actor_user_id   VARCHAR(64),
  actor_username  VARCHAR(128),
  actor_role      VARCHAR(32),
  action          VARCHAR(64)   NOT NULL,
  resource_type   VARCHAR(32)   NOT NULL,
  resource_id     VARCHAR(128),
  detail          VARCHAR(1000),
  created_at      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_audit_tenant_created ON audit_log(tenant_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_tenant_action_created ON audit_log(tenant_id, action, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_tenant_actor_created ON audit_log(tenant_id, actor_user_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_tenant_resource ON audit_log(tenant_id, resource_type, resource_id, id DESC);

-- ============================================================
-- v4.8 新增：退款回调幂等、承运商物流自动同步、租户级配置
-- ============================================================

-- P2：退款回调收据
CREATE TABLE IF NOT EXISTS refund_callback_receipt (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id     VARCHAR(32) NOT NULL,
  refund_no     VARCHAR(40) NOT NULL,
  channel       VARCHAR(24) NOT NULL,
  event_id      VARCHAR(96) NOT NULL,
  outcome       VARCHAR(24) NOT NULL,
  created_at    TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_refund_callback_event UNIQUE (tenant_id, channel, event_id)
);
CREATE INDEX IF NOT EXISTS idx_rcb_refund ON refund_callback_receipt(refund_no, id);

-- P3：shop_order 增加承运商列
ALTER TABLE shop_order ADD COLUMN carrier VARCHAR(24);
CREATE INDEX IF NOT EXISTS idx_order_carrier ON shop_order(tenant_id, carrier, status);

-- P3：order_tracking_event 增加承运商事件ID
ALTER TABLE order_tracking_event ADD COLUMN carrier_event_id VARCHAR(96);
CREATE INDEX IF NOT EXISTS idx_tracking_carrier_event ON order_tracking_event(tenant_id, carrier_event_id);

-- P4：租户级配置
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

-- ============================================================
-- v4.10 新增：部分金额退货退款
-- ============================================================

ALTER TABLE order_return ADD COLUMN IF NOT EXISTS refund_amount_cents BIGINT;
ALTER TABLE order_return ADD COLUMN IF NOT EXISTS order_amount_cents BIGINT;
CREATE INDEX IF NOT EXISTS idx_return_refund_amount ON order_return(tenant_id, refund_amount_cents);

-- ============================================================
-- v4.12 新增：RBAC 角色扩展 + 商品 SKU 多规格
-- ============================================================

ALTER TABLE tenant_user ALTER COLUMN role SET DEFAULT 'CUSTOMER';

CREATE TABLE IF NOT EXISTS product_sku (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    product_id BIGINT NOT NULL,
    sku_code VARCHAR(64) NOT NULL,
    sku_name VARCHAR(200) NOT NULL,
    price_cents BIGINT NOT NULL,
    currency VARCHAR(8) NOT NULL DEFAULT 'CNY',
    attributes CLOB,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (tenant_id, sku_code)
);
CREATE INDEX IF NOT EXISTS idx_sku_product ON product_sku(tenant_id, product_id);
CREATE INDEX IF NOT EXISTS idx_sku_code ON product_sku(tenant_id, sku_code);

ALTER TABLE inventory_item ADD COLUMN IF NOT EXISTS sku_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_inventory_sku ON inventory_item(tenant_id, sku_id);

ALTER TABLE order_item ADD COLUMN IF NOT EXISTS sku_id BIGINT;
ALTER TABLE order_item ADD COLUMN IF NOT EXISTS sku_code VARCHAR(64);
ALTER TABLE order_item ADD COLUMN IF NOT EXISTS sku_name VARCHAR(200);

-- ============================================================
-- v4.13 新增：发票 + 优惠券 + 租户配额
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
    status VARCHAR(20) NOT NULL DEFAULT 'ISSUED',
    issued_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (tenant_id, invoice_no)
);
CREATE INDEX IF NOT EXISTS idx_invoice_order ON invoice(tenant_id, order_no);

CREATE TABLE IF NOT EXISTS coupon (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(200) NOT NULL,
    type VARCHAR(20) NOT NULL,
    value_cents BIGINT,
    percent INTEGER,
    min_order_cents BIGINT NOT NULL DEFAULT 0,
    max_discount_cents BIGINT,
    valid_from TIMESTAMP WITH TIME ZONE NOT NULL,
    valid_to TIMESTAMP WITH TIME ZONE NOT NULL,
    total_count BIGINT NOT NULL DEFAULT 100,
    claimed_count BIGINT NOT NULL DEFAULT 0,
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
    order_no VARCHAR(64),
    status VARCHAR(20) NOT NULL DEFAULT 'UNUSED',
    claimed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    used_at TIMESTAMP WITH TIME ZONE,
    UNIQUE (tenant_id, customer_id, coupon_id)
);
CREATE INDEX IF NOT EXISTS idx_customer_coupon_customer ON customer_coupon(tenant_id, customer_id, status);

CREATE TABLE IF NOT EXISTS tenant_quota (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    quota_key VARCHAR(64) NOT NULL,
    quota_value BIGINT NOT NULL,
    window_seconds INTEGER NOT NULL DEFAULT 86400,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (tenant_id, quota_key)
);

-- 性能评审修复：单号查询与定时范围扫描索引（与 V16__performance_indexes.sql 对齐）
CREATE INDEX IF NOT EXISTS idx_order_status_paid_at      ON shop_order(status, paid_at, id);
CREATE INDEX IF NOT EXISTS idx_order_tenant_order_no     ON shop_order(tenant_id, order_no);
CREATE INDEX IF NOT EXISTS idx_order_tenant_fulfilled_at ON shop_order(tenant_id, fulfilled_at, id);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_pay_no     ON shop_payment(tenant_id, pay_no);
CREATE INDEX IF NOT EXISTS idx_payment_tenant_order_no   ON shop_payment(tenant_id, order_no);
CREATE INDEX IF NOT EXISTS idx_refund_tenant_order_no    ON shop_refund(tenant_id, order_no);
CREATE INDEX IF NOT EXISTS idx_return_tenant_order_no    ON order_return(tenant_id, order_no);
CREATE INDEX IF NOT EXISTS idx_outbox_status_attempt     ON outbox_event(status, next_attempt_at, id);
