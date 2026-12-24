# 系统需求规格说明书（SRS）

**项目名称**：Micronaut Groovy Shop —— 多租户电商后端
**版本**：v4.13
**日期**：2026-12-24
**技术栈**：Micronaut 5.2 + Groovy 5.1.4 + JDK 25 + H2/PostgreSQL

---

## 1. 引言

### 1.1 目的

本文档定义多租户电商后端系统的功能需求、非功能需求与约束，作为开发、测试与验收的依据。

### 1.2 范围

系统覆盖电商交易全链路：商品管理 → 购物车 → 下单 → 支付 → 履约发货 → 物流轨迹 → 确认收货 → 售后退货退款 → 发票 → 优惠券，以及多租户隔离、RBAC 权限、审计日志、事件驱动、对账等基础设施。

### 1.3 术语

| 术语 | 含义 |
|---|---|
| SPU | 标准产品单元（商品主体） |
| SKU | 库存保有单位（具体规格，如红色-L码） |
| Outbox | 事务性发件箱模式，保证本地事务与事件投递的原子性 |
| DLQ | 死信队列，投递失败的事件在此等待人工重放 |
| RBAC | 基于角色的访问控制 |

---

## 2. 总体描述

### 2.1 产品视角

```
用户(Web/App) ──HTTPS──▶ Micronaut 后端 ──┬── H2(开发) / PostgreSQL(生产)
                                          ├── Redis(限流/锁)
                                          ├── SQS(事件投递)
                                          └── MockChannel(支付沙箱)
```

### 2.2 用户角色

| 角色 | 权限范围 |
|---|---|
| `CUSTOMER` | 自己的购物车、订单、支付单、退货申请、优惠券领取 |
| `OPERATOR` | 发货、退货审批、库存调整（运营操作） |
| `FINANCE` | 退款审批、每日对账（财务操作） |
| `AUDITOR` | 审计日志查询、发件箱 DLQ 只读 |
| `ADMIN` | 全部权限（含商品管理、配置管理、租户管理） |

### 2.3 运行环境

- **开发**：H2 内存库，`schema-generate=create-drop` 自动建表
- **生产**：PostgreSQL，Flyway 执行 V1~V14 迁移
- **部署**：GraalVM Native Image 可选（启动 ~50ms）

---

## 3. 功能需求

### 3.1 商品与库存（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-1.1 | 商品 SPU 管理：创建/查询/上下架，按租户隔离 | Must | 同一商品在不同租户间不可见 |
| FR-1.2 | 商品 SKU 多规格：SPU 下挂多个 SKU，独立定价与规格属性 | Must | 下单时必须指定 skuId；无 SKU 的旧商品回退 productId 维度 |
| FR-1.3 | 库存分桶预留：按 `(tenantId, productId/skuId, bucket)` 分桶扣减 | Must | 并发下单不超卖；预留库存可释放 |
| FR-1.4 | 库存回补：退款/取消时自动回补预留库存 | Must | 退款成功后 available 库存恢复 |

### 3.2 购物车（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-2.1 | 购物车持久化：`cart_item` 表存储，跨会话保留 | Must | 用户重新登录后购物车内容不变 |
| FR-2.2 | 增删改查：加购/改数量/清空，按用户隔离 | Must | A 用户看不到 B 用户购物车 |

### 3.3 订单（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-3.1 | 下单：幂等键防重复，空购物车拦截，扣库存生成待支付单 | Must | 同一幂等键重复请求返回同一订单 |
| FR-3.2 | 订单状态机：`PENDING_STOCK → PAID → FULFILLED → COMPLETED` | Must | 所有迁移用条件 UPDATE，并发只成功一次 |
| FR-3.3 | 订单查询：按租户/状态/时间范围分页 | Must | 普通用户只能查自己的订单 |
| FR-3.4 | 支付超时清理：`PENDING_STOCK` 超过 `expiresAt` 未付款 → 释放库存 → `EXPIRED` | Must | 超时订单不阻塞库存 |
| FR-3.5 | 发货超时清理：`PAID` 超过发货窗口（默认 7 天）未发货 → 自动退款 | Must | 退款成功后订单进入 REFUNDED 并发 cancelled 事件 |

### 3.4 支付与退款（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-4.1 | 支付：MockChannel 渠道，PAID 订单支付成功 | Must | 支付单状态 PENDING → PAID |
| FR-4.2 | 普通退款：PAID 订单退款，`PAID → REFUNDING → REFUNDED` | Must | 退款失败回退 PAID，可重试 |
| FR-4.3 | 渠道异步回调：退款完成后渠道回调自动收敛 PENDING 退款单 | Must | 回调幂等（receipt 表挡重放） |
| FR-4.4 | 每日对账：自动扫描 PAID/REFUNDED 台账与渠道比对 | Must | 不一致写 RECONCILE_MISMATCH 台账 + outbox 事件 |
| FR-4.5 | 悬挂退款补偿：PENDING 退款单由 RefundReconciliationJob 幂等收敛 | Must | 崩溃恢复后自动收敛 |

### 3.5 售后退货（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-5.1 | 退货申请：FULFILLED/COMPLETED 订单可申请全额或部分退货 | Must | 退货单状态 `REQUESTED → APPROVED/REJECTED` |
| FR-5.2 | 审批：ADMIN 审批通过 → 进入收货流程；拒绝 → 恢复原订单状态 | Must | 拒绝后订单回到 FULFILLED/COMPLETED |
| FR-5.3 | 收货：ADMIN 确认收到退货 → 触发渠道退款 | Must | 退款成功 → 订单 REFUNDED + 回补库存 |
| FR-5.4 | 部分金额退货：指定 `refundAmountCents`（0 < amount ≤ 订单金额） | Should | 部分退款后订单保持 RETURN_RECEIVED，不自动回补库存 |
| FR-5.5 | 退款重试：渠道失败的退货退款进入 RECEIVED 状态可重试 | Must | 重试不重复退款（幂等） |

### 3.6 履约与物流（P1）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-6.1 | 发货：ADMIN 将 PAID → FULFILLED，记录 trackingNo | Must | 发货写 ORDER_FULFILLED 审计 + outbox `order.fulfilled` |
| FR-6.2 | 确认收货：用户/ADMIN 将 FULFILLED → COMPLETED | Must | 写 ORDER_COMPLETED 审计 |
| FR-6.3 | 自动确认收货：定时 Job 将 FULFILLED 超时订单自动 COMPLETED | Must | 全局配置 `shop.order.auto-complete-after` |
| FR-6.4 | 租户级自动确认配置：每租户可独立设置启用/时长 | Should | 租户 t-test 可关闭自动确认 |
| FR-6.5 | 物流轨迹：手动追加 + 承运商自动同步 | Must | 自动同步按 `carrier_event_id` 去重 |

### 3.7 发票（P1）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-7.1 | 开票：COMPLETED 订单可申请开票，支持分次开票 | Should | 累计开票金额不超订单总额 |
| FR-7.2 | 发票查询：按订单号查询已开发票列表 | Should | 已作废发票不返回 |

### 3.8 优惠券（P1）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-8.1 | 优惠券模板：固定金额抵扣 / 折扣百分比两种类型 | Should | Admin 创建券，设有效期/最低消费/总数量 |
| FR-8.2 | 用户领取：一人一券，领取后状态 UNUSED | Must | 重复领取返回 Conflict |
| FR-8.3 | 下单抵扣：计算抵扣金额（FIXED_AMOUNT 或 FIXED_PERCENT） | Should | 折扣券有最高抵扣上限 |
| FR-8.4 | 使用标记：下单成功后条件迁移 UNUSED → USED | Must | 并发下单不重复使用同一券 |

### 3.9 安全与权限（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-9.1 | JWT 认证：access token + refresh token 轮换 | Must | 登出/禁用即时失效（token_version 比对） |
| FR-9.2 | RBAC 角色校验：@AccessControl 注解按角色放行 | Must | CUSTOMER 不能访问管理端接口 |
| FR-9.3 | 登录限流：滑动窗口防爆破，内存/Redis 双实现 | Must | 超限返回 429 + 审计 |
| FR-9.4 | 租户隔离：所有查询带 tenantId 条件 | Must | 跨租户数据不可见 |
| FR-9.5 | 租户配额：按租户/key 设置 API 调用窗口配额 | Could | 超配额返回 429 |

### 3.10 基础设施（P0）

| 编号 | 需求 | 优先级 | 验收标准 |
|---|---|---|---|
| FR-10.1 | 事务性发件箱：业务事务内写 outbox，后台 Relay 投递 SQS | Must | 本地事务与事件投递原子性保证 |
| FR-10.2 | 事件消费者：消费 SQS 事件，失败重试 → DLQ | Must | DLQ 事件可人工重放 |
| FR-10.3 | 操作审计：管理端操作写审计日志 | Must | 审计按租户/动作/时间可查询 |
| FR-10.4 | 分布式锁：try-with-resources 自动释放 | Could | 单实例 JVM 锁，预留 Redis 扩展 |
| FR-10.5 | 幂等性：支付/退款/下单按幂等键去重 | Must | 重复请求不产生副作用 |

---

## 4. 非功能需求

### 4.1 性能

| 指标 | 要求 |
|---|---|
| 订单创建 P99 | < 200ms（含库存扣减 + 支付单创建） |
| 订单查询 P99 | < 50ms（分页 20 条） |
| 退款回调处理 | < 100ms（验签 + 幂等 + 落库） |
| 定时 Job 批量 | 每轮最多 200 单（支付超时）/ 50 单（发货超时） |

### 4.2 可靠性

| 指标 | 要求 |
|---|---|
| 可用性 | 99.9%（月度停机 < 43 分钟） |
| 数据一致性 | 最终一致性（outbox + 对账收敛） |
| 并发安全 | 所有状态迁移用条件 UPDATE，防并发重复 |
| 崩溃恢复 | RefundReconciliationJob + OrderReconciliationJob 自动收敛 |

### 4.3 安全

| 指标 | 要求 |
|---|---|
| 认证 | JWT + refresh token 轮换，登出即时失效 |
| 授权 | RBAC 五角色（CUSTOMER/OPERATOR/FINANCE/AUDITOR/ADMIN） |
| 限流 | 登录失败滑动窗口（内存/Redis），租户配额 |
| 数据隔离 | 所有查询带 tenantId，跨租户不可见 |
| 回调安全 | 渠道回调验签（SHA-256），receipt 表挡重放 |

### 4.4 可维护性

| 指标 | 要求 |
|---|---|
| 数据库迁移 | Flyway V1~V14，H2/PG 双兼容 |
| 代码结构 | Groovy 5.1.4，分层 domain/repo/service/controller |
| 测试覆盖 | 22 个 Suite，148 个用例，H2 全量 + PG 定向 |
| 配置外部化 | `application.yml` + 租户级 tenant_setting 表 |

---

## 5. 约束

1. **数据库**：H2（开发）与 PostgreSQL（生产）双兼容，SQL 用 ANSI 语法
2. **JDK**：必须 JDK 25（record/sealed class 语法）
3. **事件投递**：SQS（生产）/ 本地 Relay（开发），不依赖外部 MQ
4. **支付渠道**：MockChannel 为沙箱实现，生产需替换为真实渠道 SPI

---

## 6. 需求跟踪矩阵

| 模块 | 需求编号 | 实现文件 | 测试用例 |
|---|---|---|---|
| 商品 | FR-1.1~1.4 | Product.groovy, InventoryItem.groovy, ProductSku.groovy | OrderFlowSpec, AfterSalesReturnSpec |
| 购物车 | FR-2.1~2.2 | CartService.groovy, JdbcCartRepository.groovy | OrderFlowSpec |
| 订单 | FR-3.1~3.5 | OrderService.groovy, OrderTimeoutJob.groovy | OrderFlowSpec, OrderReconciliationJobSpec |
| 支付退款 | FR-4.1~4.5 | RefundService.groovy, DailyReconciliationJob.groovy | AfterSalesReturnSpec |
| 售后退货 | FR-5.1~5.5 | OrderReturnService.groovy | AfterSalesReturnSpec |
| 履约物流 | FR-6.1~6.5 | OrderTrackingService.groovy, CarrierTrackingService.groovy | OrderTrackingSpec, FulfillmentSpec |
| 发票 | FR-7.1~7.2 | InvoiceService.groovy | — |
| 优惠券 | FR-8.1~8.4 | CouponService.groovy | — |
| 安全权限 | FR-9.1~9.5 | AuthService.groovy, AccessControl.groovy, RedisAuthRateLimiter.groovy | AuthFlowSpec, AuthRateLimitSpec, AdminRbacSpec |
| 基础设施 | FR-10.1~10.5 | OutboxAppender.groovy, LocalOutboxRelay.groovy, DistributedLockService.groovy | OutboxRelaySpec, EventConsumerSpec |

---

## 7. 附录

### 7.1 数据库迁移清单

| 版本 | 内容 |
|---|---|
| V1~V9 | 基础 schema（商品/库存/订单/支付/用户/审计） |
| V10 | 售后退货表 `order_return` + 退款关联 `return_no` |
| V11 | 退款回调幂等表 + 承运列传 + 租户配置表 |
| V12 | 部分退款金额字段 |
| V13 | RBAC 角色扩展 + 商品 SKU 表 |
| V14 | 发票 + 优惠券 + 租户配额表 |

### 7.2 配置项速查

| 配置 | 默认值 | 说明 |
|---|---|---|
| `shop.order.payment-timeout-enabled` | true | 支付超时清理开关 |
| `shop.order.ship-timeout` | 7d | 发货超时窗口 |
| `shop.auth.rate-limit.redis-enabled` | false | Redis 限流开关 |
| `shop.reconcile.daily-enabled` | true | 每日对账开关 |
| `shop.carrier.tracking.sync.enabled` | true | 承运商轨迹同步开关 |
