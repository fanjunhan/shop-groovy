# micronaut-groovy-shop v3.5

基于 **Micronaut 5.2 + Groovy 5.1.4 + JDK 25** 的多租户电商示例后端，包含商品、库存、购物车、下单、支付、订单/支付单查询与取消、对账、事务性发件箱、SQS 事件消费和 JWT 身份授权。

当前代码已在 Windows / JDK 25 下完成构建和 HTTP 链路验证：

```text
11 个 Spock Suite，95 个测试（默认 H2 89 个通过；6 个 PostgreSQL 集成测试在 Docker/外部 PostgreSQL 可用时执行）
```

## 核心能力

| 模块 | 实现 | 解决的问题 |
|---|---|---|
| 租户登录 | `AuthService` + Nimbus HS256 JWT + BCrypt | 租户内用户登录、token 验签、过期与签发者校验 |
| 请求鉴权 | `TenantFilter` + `TenantContext` + `UserContext` | 注入租户/用户上下文、traceId、MDC 和租户并发限制 |
| 管理端点授权 | `/admin/**` 要求 `ADMIN` | DLQ 查询、详情和人工重放的角色控制与审计 |
| 身份与资源授权 | `AccessControl` + JWT `user_id` | 普通用户只能访问自己的购物车、订单和支付单；ADMIN 可代操作；商品/库存写操作仅 ADMIN |
| 支付回调安全 | 渠道验签 + `payNo` 租户反查 | 不信任可伪造的 `X-Tenant-Id`，回调按支付单号唯一解析租户后入账 |
| 幂等下单 | `IdempotencyService` + JDBC / DynamoDB store | 同 key 并发提交导致重复下单、重复扣库存 |
| 事务性发件箱 | `OutboxAppender` + `OutboxRelay` + `LocalOutboxRelay` | 业务已提交但事件投递失败造成丢事件 |
| 事件消费闭环 | `SqsEventConsumer` + `EventDispatcher` + 消费去重 + DLQ | 至少一次投递下的重复消费、失败重试与毒消息隔离 |
| 数据库迁移与方言兼容 | Flyway `V1__baseline.sql` + Repository `Dialect.ANSI` | 生产 PostgreSQL 自动迁移；H2 与 PostgreSQL 共用一套双引号 SQL |
| 订单与对账 | `PENDING_STOCK` + `StockReservation` + `OrderReconciliationJob` | 进程崩溃后留下已扣库存的孤儿订单 |
| 订单/支付单查询与取消 | `OrderController` + `OrderQueryService` + `PaymentService.list` | 用户侧订单列表/详情/取消与支付单列表，按 JWT 归属过滤并分页（ADMIN 可代查全部） |
| 支付域 | `PaymentService` + 渠道路由 + 回调回执 + 资金台账 | 重复回调、金额不符、回调丢失、重复退款与失败重试 |
| 指标降基数 | `ObservabilitySupport` | 避免把 tenantId 作为全局指标维度导致 CloudWatch 费用膨胀 |

### 下单与支付状态

```text
加购 → 下单 → PENDING_STOCK + PENDING 支付单
                 │
                 ├─ 预下单 charge → 渠道收银台
                 ├─ 支付回调 / 查单回填成功
                 │      → 支付单 PAID + 订单 PAID + 同事务写 order.placed outbox
                 ├─ 支付失败 / 超时关单 / 换新支付单重试
                 └─ 对账或取消任务 → 释放预留库存、订单 CANCELLED / EXPIRED
```

**下单本身不代表已支付，也不会提前发出 `order.placed`。**

## 环境要求

- JDK 25
- Git
- 无需单独安装 Gradle，仓库已包含 Gradle Wrapper **9.9.4**
- 本地默认使用 H2 内存库；生产可切换 PostgreSQL / Aurora 与 DynamoDB

## 快速开始

### 1. 构建与测试

Linux / macOS：

```bash
./gradlew clean build
```

Windows PowerShell：

```powershell
.\gradlew.bat clean build
```

只运行测试：

```powershell
.\gradlew.bat test
```

运行单个认证测试类：

```powershell
.\gradlew.bat test --tests "com.acme.shop.AuthFlowSpec"
```

> 运行测试前请停止占用 `8080` 的本地服务，否则 `@MicronautTest` 可能因端口冲突启动失败。

### 2. 启动服务

```powershell
.\gradlew.bat run
```

Linux / macOS：

```bash
./gradlew run
```

启动后：

- API：<http://localhost:8080>
- 健康检查：<http://localhost:8080/health>
- 登录探针：`POST http://localhost:8080/api/auth/ping`

本地 H2 启动时会自动建表并写入演示数据。种子用户：

| tenantId | username | password | role |
|---|---|---|---|
| `acme-corp` | `admin` | `admin123` | `ADMIN` |
| `acme-corp` | `customer` | `customer123` | `CUSTOMER` |

种子商品属于 `acme-corp` 和 `public` 租户；新种子商品初始可用库存为 `0`，下单前需要先初始化库存。

### 3. 登录并调用接口

PowerShell 可使用 `Invoke-RestMethod`：

```powershell
$login = Invoke-RestMethod `
  -Uri 'http://localhost:8080/api/auth/login' `
  -Method Post `
  -ContentType 'application/json' `
  -Body '{"tenantId":"acme-corp","username":"admin","password":"admin123"}'

$headers = @{ Authorization = "Bearer $($login.token)" }

Invoke-RestMethod -Uri 'http://localhost:8080/api/catalog' -Headers $headers
```

curl（PowerShell 中使用 `curl.exe`）：

```bash
curl.exe -X POST http://localhost:8080/api/auth/login -H "Content-Type: application/json" -d '{"tenantId":"acme-corp","username":"admin","password":"admin123"}'

curl.exe http://localhost:8080/api/catalog -H "Authorization: Bearer <ACCESS_TOKEN>"
```

登录响应：

```json
{
  "token": "<JWT>",
  "expiresIn": 3600,
  "tokenType": "Bearer",
  "user": {
    "userId": "1",
    "username": "admin",
    "role": "ADMIN"
  }
}
```

### 4. 完整联调示例

以下示例使用 PowerShell，变量 `$headers` 来自上一步 **admin 登录**（ADMIN 可代任意 `customerId` 操作）。商品 `1` 是本地种子数据中的 `SKU-001`。

> 普通用户（CUSTOMER）调用购物车/订单接口时，路径中的 `{customerId}` 必须等于登录响应里的 `user.userId`（种子用户 `customer` 为 `2`），否则返回 `403 CUSTOMER_SCOPE_FORBIDDEN`。

```powershell
# 初始化库存：注意 body 必须是 JSON，total 从请求体绑定
Invoke-RestMethod -Uri 'http://localhost:8080/api/inventory/1/seed' `
  -Method Post -Headers $headers -ContentType 'application/json' `
  -Body '{"total":100}'

# 加购 2 件
Invoke-RestMethod -Uri 'http://localhost:8080/api/cart/u-demo/items' `
  -Method Post -Headers $headers -ContentType 'application/json' `
  -Body '{"sku":"SKU-001","qty":2}'

# 下单；idempotencyKey 必须唯一，重复提交同一 key 用于验证幂等回放
$order = Invoke-RestMethod -Uri 'http://localhost:8080/api/cart/u-demo/orders' `
  -Method Post -Headers $headers -ContentType 'application/json' `
  -Body '{"customerId":"u-demo","idempotencyKey":"demo-order-001"}'

$order | ConvertTo-Json -Depth 5

# 发起 MOCK 预下单
$charge = Invoke-RestMethod `
  -Uri "http://localhost:8080/api/payments/$($order.payNo)/charge" `
  -Method Post -Headers $headers -ContentType 'application/json' -Body '{}'

$charge.credential

# 查询支付单与资金台账
Invoke-RestMethod -Uri "http://localhost:8080/api/payments/$($order.payNo)" -Headers $headers
Invoke-RestMethod -Uri "http://localhost:8080/api/payments/$($order.payNo)/ledger" -Headers $headers
```

本地开发还可以用 `X-Tenant-Id` 代替 JWT：

```bash
curl.exe http://localhost:8080/api/catalog -H "X-Tenant-Id: acme-corp"
```

该模式由 `shop.auth.dev-allow-header` 控制，默认仅建议在 local/test 使用；`aws` 环境已强制设为 `false`。`X-Tenant-Id` 开发模式注入的用户角色为本地 ADMIN，会跳过普通用户的客户归属校验，不能用于验证越权边界。

## 认证与授权规则

| 路径 | 规则 |
|---|---|
| `POST /api/auth/login` | 公开，使用 tenantId + username + password 登录 |
| `POST /api/auth/ping` | 公开探针 |
| `POST /api/payments/notify/{channel}` | 公开的渠道回调入口；必须通过渠道验签、金额和交易校验，租户按 `payNo` 反查 |
| `/api/**` 其他路径 | 要求有效 JWT；开发模式可使用 `X-Tenant-Id` |
| `/admin/**` | 有效 JWT 且 `role=ADMIN`；开发头模式视为本地 ADMIN |
| `/api/cart/**`、`/api/cart/{customerId}/orders` | 普通用户的路径 `customerId` 必须等于 JWT `user_id`，否则 403；ADMIN 可代操作任意客户 |
| `/api/payments/{payNo}/**` | 普通用户只能查询/操作自己名下的支付单；ADMIN 可查看本租户任意支付单 |
| `GET /api/orders`、`GET /api/payments` | 普通用户固定只查自己的 `customerId`，传他人 `customerId` 返回 403；ADMIN 可按 `customerId` 过滤，不传则查本租户全部 |
| `GET /api/orders/{orderNo}`、`POST /api/orders/{orderNo}/cancel` | 按订单实际归属校验：普通用户只能访问/取消自己的订单，ADMIN 可代查/代取消 |
| `POST /api/catalog`、`POST /api/inventory/{id}/seed` | 仅 ADMIN 可调用 |

JWT 使用 HS256，claims 包含 `iss=shop-groovy`、`exp`、`tenant_id`、`user_id`、`username` 和 `role`。验签失败、过期、缺少必要 claims 或签发者不正确均返回 `401`；普通用户访问管理端点返回 `403`。

生产环境必须设置至少 32 字节的高熵 `JWT_SECRET`。`application-aws.yml` 不提供默认密钥，未配置时应用会启动失败。

### 事件消费链路

```text
业务事务写 outbox → OutboxRelay → EventBridge → SQS
  → SqsEventConsumer → EventMessageProcessor → EventDispatcher → OrderPlacedConsumer
```

- **消息格式**：支持 EventBridge 标准 envelope（`detail-type` + `detail`）和直投 JSON（事件类型来自 SQS 消息属性 `eventType` 或消息体 `type`/`eventType` 字段）。
- **ACK 语义**：处理成功或重复消息才删除 SQS 消息；解析失败、无处理器或处理器抛异常时不删除，等待 visibility timeout 重投，由队列 redrive policy 在超过 `maxReceiveCount` 后送入 DLQ。
- **消费幂等**：按 `tenantId + eventId` 抢占去重记录（`IDEM#{tenantId}#evt#{eventId}`）；本地/测试默认 JDBC 表 `event_consume_record`，AWS 环境使用 DynamoDB 条件写，TTL 7 天。
- **本地默认关闭**：`shop.events.sqs.enabled=false`，因此本地不会连接 SQS；AWS 环境需提供 `EVENTS_QUEUE_URL`，缺少时应用会启动失败。
- **扩展新事件**：实现 `DomainEventHandler` 并注册为 Bean，即可被 `EventDispatcher` 自动路由；当前内置 `order.placed` → `OrderPlacedConsumer` 示例。

## 主要 HTTP 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/auth/login` | 登录并获取 JWT |
| POST | `/api/auth/ping` | 公开探针 |
| GET | `/api/catalog` | 当前租户商品列表 |
| GET | `/api/catalog/{id}` | 商品详情 |
| POST | `/api/catalog?sku=...&name=...&priceCents=...` | 创建商品（仅 ADMIN） |
| GET | `/api/inventory/{productId}` | 查询可用库存 |
| POST | `/api/inventory/{productId}/seed` | 初始化库存，body：`{"total":100}`（仅 ADMIN） |
| GET | `/api/cart/{customerId}` | 查看购物车 |
| POST | `/api/cart/{customerId}/items` | 加购，body：`{"sku":"SKU-001","qty":2}` |
| PUT | `/api/cart/{customerId}/items/{productId}?qty=3` | 修改数量 |
| POST | `/api/cart/{customerId}/orders` | 下单，body 含 `customerId`、`idempotencyKey` |
| GET | `/api/orders?customerId=&page=0&size=20` | 订单列表（分页，`size` 最大 100；普通用户强制查自己，ADMIN 可查全部/按客户过滤） |
| GET | `/api/orders/{orderNo}` | 订单详情（含订单项明细，校验归属） |
| POST | `/api/orders/{orderNo}/cancel?reason=USER_CANCEL` | 取消订单（校验归属，关闭支付单、释放库存、写取消事件；重复取消 409） |
| GET | `/api/payments?customerId=&page=0&size=20` | 支付单列表（分页，`size` 最大 100；归属规则同订单列表） |
| GET | `/api/payments/{payNo}` | 查询支付单 |
| POST | `/api/payments/{payNo}/charge` | 预下单 / 获取唤起凭据 |
| POST | `/api/payments/{payNo}/backfill` | 主动向渠道查单并回填 |
| POST | `/api/payments/{payNo}/close` | 关闭支付单 |
| POST | `/api/payments/{payNo}/retry` | 失败后换新支付单，body 可为 `{}` 或 `{"channel":"MOCK"}` |
| GET | `/api/payments/{payNo}/ledger` | 查询资金流水 |
| POST | `/api/payments/notify/MOCK` | MOCK 支付回调 |
| GET | `/admin/outbox/dead?limit=100` | 当前租户 DEAD 事件 |
| GET | `/admin/outbox/{id}` | 事件详情 |
| POST | `/admin/outbox/{id}/replay` | 重放事件；`forceSettled=true` 可重放 SENT |
| POST | `/admin/outbox/replay-all?limit=500` | 批量重放 DEAD 事件 |
| GET | `/admin/outbox/stats` | 按状态统计 |

`/admin/outbox/{id}`、`/replay` 等路径需替换 `{id}` 为实际事件 ID。审计日志记录 JWT 中的用户，不信任 `X-Admin-User`。

### MOCK 回调

MOCK 渠道不联网，签名算法为：

```text
X-Mock-Sign = sha256Hex(rawBody + "|mock-secret")
```

回调报文示例：

```json
{
  "outTradeNo": "PAY...",
  "channelTradeNo": "MOCK-T...",
  "status": "SUCCESS",
  "amountCents": 19800,
  "paidAt": 1797361406618,
  "dup": false
}
```

回调请求不需要携带 `X-Tenant-Id`（即使携带也不会被信任）；服务会先验签，再按 `payNo` 反查唯一租户后处理。接入真实渠道时仍需补正式验签、证书/密钥管理和回调报文映射。

## 测试覆盖

| Spec | 主要覆盖 |
|---|---|
| `AuthFlowSpec` | 登录成功、错误密码/不存在租户、无效/伪造/过期 JWT、普通用户 403、管理员 200 |
| `IdempotencyServiceSpec` | 并发抢占、租约过期 CAS 接管、非持有者写入拒绝、KEY_REUSED、租户隔离、TTL |
| `OutboxRelaySpec` | PENDING→SENT、并发不重投、毒消息 DEAD、僵尸认领回收、失败退避、人工重放 |
| `OrderFlowSpec` | 租户隔离、下单与库存、支付成功后只发一次 `order.placed`、幂等并发、库存不足与超卖保护 |
| `OrderReconciliationJobSpec` | 孤儿订单回补、重复/并发对账只释放一次、宽限期、租户隔离、取消与并发取消 |
| `PaymentFlowSpec` | 下单不直接 PAID、回调幂等、金额不符与伪造签名拒绝、查单回填、关单、重试、跨租户隔离 |
| `IdentityScopeSpec` | 普通用户购物车/订单越权 403、ADMIN 代操作、支付单归属校验、回调按 payNo 反查租户、商品/库存写操作仅 ADMIN |
| `OrderQuerySpec` | 订单列表归属过滤与分页、订单详情与订单项、跨用户 403/不存在 404、用户与 ADMIN 取消（关支付单/释放库存/重复取消 409/超长原因 400）、支付单列表归属与 ADMIN 过滤 |
| `EventConsumerSpec` | EventBridge envelope / 直投 JSON 解析、重复事件幂等跳过、租户隔离、非法消息抛错 |
| `SqsEventConsumerSpec` | 成功才 ack 删除、失败保留给重投/DLQ、长轮询异常处理、配置校验 |
| `PostgresIntegrationSpec` | 真实 PostgreSQL：Flyway V1 建表与历史记录、部分唯一索引、订单幂等、并发下单不超卖、多线程 outbox 认领不重复不丢失、订单/支付单分页查询与取消 |

默认测试使用 H2 内存库（`MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE`），Repository 统一使用 `Dialect.ANSI`，生成的双引号小写标识符同时兼容 H2 与 PostgreSQL。

PostgreSQL 集成测试优先使用 Docker + Testcontainers（`postgres:16-alpine`）；Docker 不可用时可通过环境变量连接已有 PostgreSQL：

```powershell
$env:TEST_PG_JDBC_URL = 'jdbc:postgresql://127.0.0.1:5432/shop_test'
$env:TEST_PG_USER = 'postgres'
$env:TEST_PG_PASSWORD = 'your-password'
.\gradlew.bat test --tests "com.acme.shop.PostgresIntegrationSpec" --no-daemon
```

两者都不可用时该 Spec 会自动跳过，不阻塞普通 H2 测试。

## 配置速查

配置主要位于 `src/main/resources/application.yml`，AWS 环境覆盖项位于 `application-aws.yml`。

| 配置 / 环境变量 | 默认值 | 说明 |
|---|---|---|
| `micronaut.server.port` / `SERVER_PORT` | `8080` | HTTP 端口 |
| `datasources.default.url` / `JDBC_URL` | 内存 H2 | 生产改为 PostgreSQL JDBC URL |
| `datasources.default.schema-generate` / `SCHEMA_GENERATE` | `create-drop` | 本地自动建表；AWS 环境默认 `none`，由 Flyway 管理 |
| `flyway.enabled` / `FLYWAY_ENABLED` | `false` | 本地 H2 默认关闭；AWS 环境强制 `true`，执行 `classpath:db/migration/V*__*.sql` |
| `shop.auth.jwt-secret` / `JWT_SECRET` | 仅本地开发默认值 | HS256 密钥；AWS 必须显式注入 |
| `shop.auth.access-token-ttl` / `AUTH_ACCESS_TTL` | `3600` | access token 有效期（秒） |
| `shop.auth.dev-allow-header` / `AUTH_DEV_ALLOW_HEADER` | `true` | 是否允许 `X-Tenant-Id` 代替 JWT；AWS 强制 false |
| `shop.inventory.buckets` | `10` | 库存分桶数 |
| `shop.order.pay-ttl` | `15m` | 订单支付期限 |
| `shop.order.reservation-ttl` | `30m` | 库存预留租约 |
| `shop.idempotency.backend` / `IDEMPOTENCY_BACKEND` | `jdbc` | `jdbc` 或 `dynamo` |
| `shop.idempotency.lease` | `60s` | 进行中租约，超时可被接管 |
| `shop.idempotency.ttl` | `24h` | DynamoDB 幂等记录 TTL |
| `shop.outbox.enabled` | `true` | 业务事件写 outbox |
| `shop.outbox.relay.enabled` | `true` | 是否启用本地 relay |
| `shop.outbox.batch-size` | `50` | 每批认领数量 |
| `shop.outbox.claim-timeout` | `120s` | 僵尸认领回收阈值 |
| `shop.outbox.max-attempts` | `8` | 超过后置 DEAD，等待人工处理 |
| `shop.reconciliation.enabled` | `true` | 是否启用订单对账 |
| `shop.reconciliation.grace` | `5m` | `PENDING_STOCK` 孤儿判定宽限期 |
| `shop.reconciliation.dry-run` | `false` | 上线初期可设为 true 只观察 |
| `shop.payment.channels` / `PAYMENT_CHANNELS` | `MOCK` | 启用渠道白名单；生产必须移除 MOCK |
| `shop.payment.backfill.delay` | `30s` | 支付单反查延迟 |
| `shop.payment.backfill.lookback` | `10m` | 反查时间窗口 |
| `shop.events.backend` / `EVENTS_BACKEND` | `memory` | `memory` 或 `eventbridge` |
| `shop.events.dedup` / `EVENTS_DEDUP` | `jdbc` | 消费去重后端：`jdbc` 或 `dynamo`；AWS 环境为 `dynamo` |
| `shop.events.sqs.enabled` / `EVENTS_SQS_ENABLED` | `false` | 是否启用 SQS 事件消费入口；AWS 环境为 `true` |
| `shop.events.sqs.queue-url` / `EVENTS_QUEUE_URL` | 空 | EventBridge 规则目标 SQS 主队列 URL；启用时必填 |
| `shop.events.sqs.max-messages` | `10` | 每次长轮询拉取数量（1~10） |
| `shop.events.sqs.wait-time` | `20s` | 长轮询等待时间（0~20 秒） |
| `shop.events.sqs.poll-interval` | `1s` | 两轮轮询间隔 |
| `shop.metrics.tenant-whitelist` | 空 | 允许保留租户指标维度的大客户白名单 |
| `shop.metrics.tenant-metrics-enabled` | `true` | 是否输出租户维度 EMF 日志 |

> `shop.tenant.header`、`shop.tenant.default`、`shop.tenant.require-header` 目前只是保留配置；实际鉴权由 `TenantFilter` 和 `shop.auth.*` 控制，不能把 `REQUIRE_TENANT=false` 当作关闭鉴权的开关。

## 数据库与部署注意事项

1. **生产迁移文件：`src/main/resources/db/migration/V1__baseline.sql`**（PostgreSQL / Aurora PostgreSQL），包含商品、订单、购物车、幂等、outbox、库存预留、支付、`tenant_user` 和 `event_consume_record` 等全部表、索引与部分唯一索引。
2. 本地默认使用 H2：`schema-generate=create-drop` + `LocalSchemaInitializer` 补建原生 SQL 表并写入演示数据；`schema.sql` 仅作为本地/参考 DDL，不参与 Flyway。
3. AWS 环境（`application-aws.yml`）已设置 `schema-generate=none`、`dialect=POSTGRES` 并开启 `flyway.enabled=true`；应用启动时在 DataSource 就绪前执行 Flyway。
4. `V1__baseline.sql` 全部使用 `IF NOT EXISTS`，并配合 `baseline-on-migrate=true`、`baseline-version=0`：存量库首次接入 Flyway 时会以版本 0 建立基线，再幂等补齐缺失表、索引和 `shop_order.idem_owner/cancel_reason` 字段。
5. 后续结构变更请新增 `V2__xxx.sql`，不要修改已在生产执行过的 `V1`；迁移脚本需保持幂等或在升级前评估锁表风险。
6. 上线初期建议先将 `shop.reconciliation.dry-run` 设为 `true`，观察孤儿订单命中量后再开启实际释放。
7. 使用 DynamoDB 幂等存储前先建表；使用 EventBridge 前确认 ECS Task Role 具备 `events:PutEvents`、`sqs:ReceiveMessage/DeleteMessage/GetQueueAttributes` 权限，并在 EventBridge 规则目标上配置 SQS 主队列与 redrive policy（`maxReceiveCount` → DLQ），同时配置数据库、密钥、CloudWatch 等最小权限。
8. 生产必须：
   - 设置高熵 `JWT_SECRET`；
   - 设置 `SCHEMA_GENERATE=none`；
   - 关闭并移除 MOCK 支付渠道；
   - 在 API Gateway / ALB 与服务侧继续实施网络、限流和审计策略；
   - 为真实支付渠道实现正式验签、证书/密钥管理和回调报文映射（租户反查已按 `payNo` 实现）。

## 当前已知边界

- 购物车/订单路径中的 `customerId` 已强制等于当前 JWT `user_id`（ADMIN 例外）；演示种子用户 `customer` 的 JWT `user_id` 为 `2`，调用时路径需使用 `2` 或改用 ADMIN 联调。
- 订单/支付单列表当前仅支持分页，暂不支持按状态、时间范围筛选；取消原因长度上限 64 个字符。
- JWT 当前只有 access token，没有 refresh token、吊销列表或用户实时状态复核；禁用用户后，已签发 token 在过期前仍有效。
- 支付回调已按 `payNo` 反查唯一租户；若历史数据出现跨租户同号，回调会被拒绝（`PAYMENT_TENANT_AMBIGUOUS`），需人工排查。
- 本地 JDBC 购物车按“租户 + 客户 + 商品”存储；DynamoDB 购物车的同一商品数量使用原子 ADD，不同商品仍需注意整项覆盖语义。
- 事件消费闭环已实现：`OutboxRelay → EventBridge → SQS → SqsEventConsumer → EventDispatcher → OrderPlacedConsumer`，消费幂等支持 JDBC（本地/测试）和 DynamoDB（生产），失败消息不 ack 由队列重投并进入 DLQ。EventBridge 规则目标与 DLQ redrive policy 仍由部署侧 IaC 配置；当前只有 `order.placed` 处理器示例，其他事件类型需新增 `DomainEventHandler` 并注册。
- DynamoDB 幂等存储的过期租约扫描使用全表扫描，仅适合低频场景；数据量增大后应改为 GSI 或分区扫描。
- 管理端点目前只有统一 ADMIN 角色，没有更细粒度的权限（如只读、重放、审计查看）。
