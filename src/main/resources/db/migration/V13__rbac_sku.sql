-- ============================================================
-- v4.12 P0-2：租户级 RBAC 权限模型扩展
-- tenant_user.role 从 CUSTOMER|ADMIN 扩展为 CUSTOMER|ADMIN|OPERATOR|FINANCE|AUDITOR
-- 不改变列类型（VARCHAR(24)），仅更新注释与应用层校验
-- ============================================================

ALTER TABLE tenant_user ALTER COLUMN role SET DEFAULT 'CUSTOMER';
COMMENT ON COLUMN tenant_user.role IS 'CUSTOMER | ADMIN | OPERATOR | FINANCE | AUDITOR';

-- ============================================================
-- v4.12 P0-3：商品 SKU 级多规格（SPU → SKU 树形结构）
-- product 表升级为 SPU（商品单元），新增 product_sku 表（具体规格）
-- inventory_item 从关联 product_id 改为关联 sku_id（保持兼容：旧数据 sku_id 为 NULL 时回退 product_id）
-- ============================================================

-- product_sku 表：同一 SPU 下的多个规格（颜色/尺寸/套餐等）
CREATE TABLE IF NOT EXISTS product_sku (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    product_id BIGINT NOT NULL,           -- 关联 SPU
    sku_code VARCHAR(64) NOT NULL,        -- 规格编码（如 RED-L、BLUE-XL）
    sku_name VARCHAR(200) NOT NULL,      -- 规格名（如 红色-L码）
    price_cents BIGINT NOT NULL,          -- 该规格独立定价（可为 NULL 时继承 SPU 价）
    currency VARCHAR(8) NOT NULL DEFAULT 'CNY',
    attributes CLOB,                      -- JSON 格式规格属性 {"color":"红","size":"L"}
    active BOOLEAN NOT NULL DEFAULT TRUE,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (tenant_id, sku_code)
);

CREATE INDEX IF NOT EXISTS idx_sku_product ON product_sku(tenant_id, product_id);
CREATE INDEX IF NOT EXISTS idx_sku_code ON product_sku(tenant_id, sku_code);

-- inventory_item 新增 sku_id 列（关联具体 SKU，NULL 表示旧数据按 product_id 维度）
ALTER TABLE inventory_item ADD COLUMN IF NOT EXISTS sku_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_inventory_sku ON inventory_item(tenant_id, sku_id);

-- order_item 新增 sku_id 列（下单时记录具体规格）
ALTER TABLE order_item ADD COLUMN IF NOT EXISTS sku_id BIGINT;
ALTER TABLE order_item ADD COLUMN IF NOT EXISTS sku_code VARCHAR(64);
ALTER TABLE order_item ADD COLUMN IF NOT EXISTS sku_name VARCHAR(200);
