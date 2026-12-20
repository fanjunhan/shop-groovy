-- 订单列表筛选与搜索（状态 / 创建时间窗 / 订单号）配套索引。
-- 全部使用 IF NOT EXISTS，兼容存量库与重复执行。

-- 租户维度按创建时间倒序分页（ADMIN 查看全部 + 时间范围过滤）
CREATE INDEX IF NOT EXISTS idx_order_tenant_created
    ON shop_order(tenant_id, created_at DESC, id DESC);

-- 租户 + 状态 + 创建时间倒序（状态筛选）
CREATE INDEX IF NOT EXISTS idx_order_tenant_status_created
    ON shop_order(tenant_id, status, created_at DESC, id DESC);

-- 租户 + 客户 + 创建时间倒序（用户侧列表与时间范围过滤）
CREATE INDEX IF NOT EXISTS idx_order_tenant_customer_created
    ON shop_order(tenant_id, customer_id, created_at DESC, id DESC);
