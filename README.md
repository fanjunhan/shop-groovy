# micronaut-groovy-shop v3.1

在 v3（Micronaut 5 + Groovy 5 + AWS 组件）基础上完成四项修复：**幂等条件写、事务性发件箱、订单 PENDING_STOCK + 对账、指标降基数**，并附带三个 Spock 测试类与 `/admin/outbox` 人工重放接口。

> ⚠️ **构建状态：未编译、未运行。** 开发环境无外网与 JDK 编译器，`gradle build` 从未执行过。首次构建请先 `./gradlew test`，编译错误请发日志。

## 四项修复

| # | 修复 | 关键类 | 消除的问题 |
|---|---|---|---|
| 1 | 幂等条件写抢占 | `IdempotencyService` + `IdempotencyJdbcStore` / `IdempotencyDynamoStore` | v3「先查后写」并发同 key 会重复扣库存 |
| 2 | 事务性发件箱 | `OutboxEvent`、`OutboxAppender`、`OutboxRelay`、`LocalOutboxRelay` | 订单已提交但 EventBridge 投递失败导致丢单 |
| 3 | PENDING_STOCK + 对账 | `Order.Status`、`StockReservation`、`OrderReconciliationJob` | 进程崩溃留下已扣库存的孤儿订单（v3 只打 warn 日志） |
| 4 | 指标降基数 | `ObservabilitySupport` | tenantId 做维度导致 CloudWatch 费用随租户数线性膨胀 |

行为变化：
- 下单先落 `PENDING_STOCK`，同事务确认到 `PAID`；取消走 `transitionAny`（PAID / PENDING_STOCK → CANCELLED）。
- 事件不再由业务直发：业务写 `outbox`，relay 投递。旧 `EventBridgePublisher` / `InMemoryEventBus` 已删除，避免双通道重复投递。
- 下单请求必须带幂等键（原来在 body 里，语义不变）；并发重复提交返回 409 `REQUEST_IN_PROGRESS`，空购物车同 key 回放 400。
- `OrderJobs` 不再做库存释放，收敛统一由 `OrderReconciliationJob` 负责。

## 快速开始

```bash
sdk install java 25 && sdk install gradle 9.9.3   # 生产镜像构建用 JDK 25
gradle wrapper && ./gradlew test

curl -X POST localhost:8080/api/cart/u1/items -H 'X-Tenant-Id: t1' -H 'Content-Type: application/json' -d '{"sku":"SKU-1","qty":2}'
curl -X POST localhost:8080/api/cart/u1/orders -H 'X-Tenant-Id: t1' -H 'Content-Type: application/json' \
     -d '{"customerId":"u1","idempotencyKey":"k-1"}'                       # 202
curl localhost:8080/admin/outbox/dead?limit=20 -H 'X-Tenant-Id: t1'        # DLQ
curl -X POST localhost:8080/admin/outbox/3/replay -H 'X-Tenant-Id: t1' -H 'X-Admin-User: ops'
```

## 测试

| Spec | 覆盖 |
|---|---|
| `IdempotencyServiceSpec` | 20 线程并发抢占只有 1 个 acquired、租约过期 CAS 接管、非持有者写不进、KEY_REUSED、租户隔离、TTL 解析 |
| `OutboxRelaySpec` | PENDING→SENT、8 线程 60 条不重投、毒消息直接 DEAD、僵尸回收、失败退避写回、非持有者写回被拒、人工重放 |
| `OrderReconciliationJobSpec` | 正常订单不被误伤、孤儿回补、三次/并发对账只释放一次、bucket=-1 跳过、PAID 旧单不超时、租户隔离、取消并发 |

`OrderFlowSpec` 已适配：事件需 `LocalOutboxRelay.drain()` 后才出现在内存总线上；新增同 key 20 并发只扣一次库存。

**H2 限制**：认领 SQL 用到 `FOR UPDATE SKIP LOCKED`，幂等 SQL 用到 `ON CONFLICT`。H2 的 PostgreSQL 模式支持这两者，但语义与生产 PostgreSQL 有差异。涉及行锁的关键用例建议换 Testcontainers（依赖已加入 build.gradle）：

```groovy
// 在 Spec 中替换数据源
@Shared def pg = new org.testcontainers.containers.PostgreSQLContainer<>('postgres:16')
```

## 配置速查

| 键 | 默认 | 说明 |
|---|---|---|
| `shop.idempotency.backend` | jdbc | 生产切 `dynamo` |
| `shop.idempotency.lease` | 60s | 进行中租约，超时可被接管 |
| `shop.outbox.max-attempts` | 8 | 超限置 DEAD，指数退避上限 1h |
| `shop.outbox.claim-timeout` | 120s | 僵尸认领回收阈值 |
| `shop.reconciliation.grace` | 5m | PENDING_STOCK 多久判孤儿 |
| `shop.reconciliation.dry-run` | false | 上线前置 true 只观察 |

## 迁移与上线顺序

1. 执行 `schema.sql` 中 v3.1 新增的三张表；存量库手工 `ALTER TABLE shop_order ADD COLUMN idem_owner / cancel_reason`。
2. 先 `shop.reconciliation.dry-run=true` 部署，观察一周命中量。
3. 客户端统一带幂等键后，切 `shop.idempotency.backend=dynamo`（需先在 DynamoDB 建表，字段见 `IdempotencyEntity`）。
4. 切 `shop.events.backend=eventbridge` 前确认 ECS Task Role 有 `events:PutEvents`。
5. `/admin/*` 生产改用 `@Secured('SERVICE_ADMIN')`，并在网关加内网/IAM 限制。

## 已知限制（沿用 v3）

- 购物车一个客户一行，多商品并发修改会互相覆盖（V3.1 计划：每商品一行 + TransactWriteItems）。
- SQS 触发未接，`OrderPlacedConsumer.handle` 需 JMS-SQS 适配器或 Lambda。
- DynamoDB 幂等存储的 `expireLeases` 用全表扫描，仅适合分钟级低频；量大后改 GSI。
- 支付为「下单即成功」简化，接真实支付时把 `PENDING_STOCK → PAID` 与 outbox 写入移到支付回调。
