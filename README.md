# micronaut-groovy-shop v4.3

基于 **Micronaut 5.2 + Groovy 5.1.4 + JDK 25** 的多租户电商示例后端，包含商品、库存、购物车、下单、支付、订单/支付单/退款单查询与取消、履约发货、售后退款、对账、事务性发件箱、SQS 事件消费、操作审计日志、管理端 RBAC、登录失败限流和 JWT 身份授权（refresh token 轮换 / 登出与禁用即时失效）。

当前代码已在 Windows / JDK 25 下完成构建和 HTTP 链路验证：

```text
19 个 Spock Suite，134 个测试（默认 H2 125 个通过；9 个 PostgreSQL 集成测试在 Docker/外部 PostgreSQL 可用时执行）
```

## 核心能力

| 模块 | 实现 | 解决的问题 |
|---|---|---|
| 租户登录与会话 | `AuthService` + Nimbus HS256 JWT + BCrypt + `refresh_token` | 登录签发 access + refresh token；refresh 轮换与复用检测（吊销整族）；登出/禁用通过 `token_version` 让 access token 即时失效 |
| 请求鉴权 | `TenantFilter` + `TenantContext` + `UserContext` | 注入租户/用户上下文、traceId、MDC 和租户并发限制 |
| 管理端 RBAC | `AccessControl` + `TenantFilter` | `/admin/**` 按角色细分：`ADMIN` 全部；`OPERATOR` 发件箱读写/重放（不可看审计）；`AUDITOR` 发件箱只读 + 审计查询（不可重放）；`CUSTOMER` 403 |
| 登录失败限流与失败审计 | `AuthRateLimiter` + `AuthService` | 按 `tenantId\|username` 滑动窗口统计失败次数（默认 5 次/60 秒），超限返回 429 `LOGIN_RATE_LIMITED`；成功登录清零计数；密码错误/用户不存在或禁用/被限流均写入审计日志 |
| 订单履约发货 | `AdminOrderController` + `OrderService.fulfill` | 仅 ADMIN 可将 `PAID` 订单发货为 `FULFILLED`（记录 `trackingNo` / `fulfilledAt`）；条件迁移并发只成功一次，写 `ORDER_FULFILLED` 审计并发出 `order.fulfilled` outbox 事件；发货后不可退款/取消 |
| 身份与资源授权 | `AccessControl` + JWT `user_id` | 普通用户只能访问自己的购物车、订单和支付单；ADMIN 可代操作；商品/库存写操作仅 ADMIN |
| 支付回调安全 | 渠道验签 + `payNo` 租户反查 | 不信任可伪造的 `X-Tenant-Id`，回调按支付单号唯一解析租户后入账 |
| 幂等下单 | `IdempotencyService` + JDBC / DynamoDB store | 同 key 并发提交导致重复下单、重复扣库存 |
| 事务性发件箱 | `OutboxAppender` + `OutboxRelay` + `LocalOutboxRelay` | 业务已提交但事件投递失败造成丢事件 |
| 事件消费闭环 | `SqsEventConsumer` + `EventDispatcher` + 消费去重 + DLQ | 至少一次投递下的重复消费、失败重试与毒消息隔离 |
| 数据库迁移与方言兼容 | Flyway `V1__baseline.sql` + Repository `Dialect.ANSI` | 生产 PostgreSQL 自动迁移；H2 与 PostgreSQL 共用一套双引号 SQL |
| 订单与对账 | `PENDING_STOCK` + `StockReservation` + `OrderReconciliationJob` | 进程崩溃后留下已扣库存的孤儿订单 |
| 订单/支付单/退款单查询与取消 | `OrderController` + `OrderQueryService` + `PaymentController` + `RefundController` + `RefundQueryService` | 用户侧订单列表/详情/取消、支付单列表与退款单列表/详情，按 JWT 归属过滤并分页（ADMIN 可代查全部）；订单/支付单/退款单列表均支持状态、创建时间窗、单号模糊搜索组合筛选，支付单另支持渠道筛选 |
| 操作审计日志 | `AuditService` + `AuditLogController` + `audit_log` 表 | 记录登录成功、登出、refresh token 复用检测、订单取消、退款发起、发件箱人工重放；ADMIN 可按操作人/动作/资源/时间窗查询，强制租户隔离；写入 best-effort，失败只记日志不阻断主业务 |
| 售后退款 | `RefundService` + `Refund` + 渠道 `refund` SPI | PAID 订单全额退款：订单 `PAID→REFUNDING→REFUNDED` 条件抢占、事务外调渠道、成功回补库存并写台账与 `refund.succeeded`/`refund.failed` 事件，失败回滚 `PAID` 可重试，重复请求幂等 |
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
| `acme-corp` | `operator` | `operator123` | `OPERATOR`（发件箱读写/重放） |
| `acme-corp` | `auditor` | `auditor123` | `AUDITOR`（只读发件箱 + 审计日志） |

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
  "refreshToken": "<opaque-refresh-token>",
  "refreshExpiresIn": 2592000,
  "user": {
    "userId": "1",
    "username": "admin",
    "role": "ADMIN"
  }
}
```

刷新与登出：

```bash
curl.exe -X POST http://localhost:8080/api/auth/refresh -H "Content-Type: application/json" -d '{"refreshToken":"<REFRESH_TOKEN>"}'
curl.exe -X POST http://localhost:8080/api/auth/logout -H "Authorization: Bearer <ACCESS_TOKEN>"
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
| `POST /api/auth/login` | 公开，使用 tenantId + username + password 登录，返回 access token + refresh token |
| `POST /api/auth/refresh` | 公开，用 refresh token 换新 access token 并轮换 refresh token；旧 token 复用会吊销整条令牌族 |
| `POST /api/auth/logout` | 要求有效 access token；`token_version+1` 并吊销全部 refresh token，旧令牌立即失效 |
| `POST /api/auth/ping` | 公开探针 |
| `POST /api/payments/notify/{channel}` | 公开的渠道回调入口；必须通过渠道验签、金额和交易校验，租户按 `payNo` 反查 |
| `/api/**` 其他路径 | 要求有效 JWT；开发模式可使用 `X-Tenant-Id` |
| `/admin/**` | 有效 JWT 且 `role` 为 `ADMIN` / `OPERATOR` / `AUDITOR`；开发头模式视为本地 ADMIN。具体端点：发件箱只读三角色均可、重放需 `ADMIN`/`OPERATOR`、审计查询需 `ADMIN`/`AUDITOR` |
| `/api/cart/**`、`/api/cart/{customerId}/orders` | 普通用户的路径 `customerId` 必须等于 JWT `user_id`，否则 403；ADMIN 可代操作任意客户 |
| `/api/payments/{payNo}/**` | 普通用户只能查询/操作自己名下的支付单；ADMIN 可查看本租户任意支付单 |
| `GET /api/orders`、`GET /api/payments` | 普通用户固定只查自己的 `customerId`，传他人 `customerId` 返回 403；ADMIN 可按 `customerId` 过滤，不传则查本租户全部 |
| `GET /api/orders/{orderNo}`、`POST /api/orders/{orderNo}/cancel` | 按订单实际归属校验：普通用户只能访问/取消自己的订单，ADMIN 可代查/代取消 |
| `POST /api/orders/{orderNo}/refund`、`GET /api/orders/{orderNo}/refunds` | 普通用户只能对自己的订单发起/查看退款，ADMIN 可代操作 |
| `GET /api/refunds`、`GET /api/refunds/{refundNo}` | 按退款单实际归属校验：普通用户只能查看自己的退款单，ADMIN 可按 `customerId` 过滤或查看租户全部 |
| `POST /api/catalog`、`POST /api/inventory/{id}/seed` | 仅 ADMIN 可调用 |

JWT 使用 HS256，claims 包含 `iss=shop-groovy`、`exp`、`jti`、`tenant_id`、`user_id`、`username`、`role` 和 `tv`（`token_version`）。TenantFilter 验签并校验过期时间/签发者后，会按 `tenant_id + user_id` 查询用户，要求用户仍启用且 `tv` 等于库内 `token_version`；登出、修改版本或禁用用户后旧 access token 立即返回 `401`。普通用户访问管理端点返回 `403`。
refresh token 为 32 字节随机串（库内仅存 SHA-256 哈希），每次刷新轮换；已吊销/已轮换 token 再次使用会触发 `REFRESH_TOKEN_REUSED` 并吊销整条 family。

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
| POST | `/api/auth/login` | 登录并获取 JWT access token + refresh token；同一租户+用户名窗口内连续失败达到上限（默认 5 次/60 秒，`shop.auth.rate-limit.*` / `AUTH_LOGIN_MAX_ATTEMPTS` / `AUTH_LOGIN_WINDOW_SECONDS` 可调）返回 429 `LOGIN_RATE_LIMITED` |
| POST | `/api/auth/refresh` | 用 refresh token 刷新并轮换令牌 |
| POST | `/api/auth/logout` | 登出（旧 access/refresh token 立即失效） |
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
| GET | `/api/orders?customerId=&status=&from=&to=&orderNo=&page=0&size=20` | 订单列表（分页，`size` 最大 100；普通用户强制查自己，ADMIN 可查全部/按客户过滤；`status` 状态名不区分大小写，`from`/`to` 创建时间窗左闭右开，支持 ISO-8601 或毫秒时间戳，`orderNo` 大小写不敏感模糊匹配且 `%`/`_` 按字面量转义） |
| GET | `/api/orders/{orderNo}` | 订单详情（含订单项明细，校验归属） |
| POST | `/api/orders/{orderNo}/cancel?reason=USER_CANCEL` | 取消订单（校验归属，关闭支付单、释放库存、写取消事件；重复取消 409） |
| POST | `/admin/orders/{orderNo}/fulfill?trackingNo=` | 订单发货（仅 ADMIN；`PAID → FULFILLED`，`trackingNo` 可选且 ≤64 字符；非 PAID 409 `ORDER_NOT_FULFILLABLE`，重复发货 409 `ORDER_ALREADY_FULFILLED`） |
| POST | `/api/orders/{orderNo}/refund?reason=USER_REFUND` | 订单全额退款（仅 PAID 订单；幂等：已退款返回最近成功退款单，处理中 409；成功回补库存，失败回滚 PAID 可重试） |
| GET | `/api/orders/{orderNo}/refunds` | 某订单的退款记录列表（按 id 倒序） |
| GET | `/api/payments?customerId=&status=&channel=&from=&to=&payNo=&orderNo=&page=0&size=20` | 支付单列表（分页，`size` 最大 100；支持状态、渠道、创建时间窗、支付单号/订单号模糊搜索组合筛选；归属规则同订单列表） |
| GET | `/api/refunds?customerId=&status=&from=&to=&orderNo=&payNo=&page=0&size=20` | 退款单列表（分页，`size` 最大 100；支持状态、创建时间窗、订单号/支付单号模糊搜索组合筛选；归属规则同订单列表） |
| GET | `/api/refunds/{refundNo}` | 退款单详情（普通用户只能查自己的，ADMIN 可代查） |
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
| GET | `/admin/audit-logs?actorUserId=&action=&resourceType=&resourceId=&from=&to=&page=0&size=20` | 审计日志列表（仅 ADMIN；精确筛选 + 时间窗 + 分页） |
| GET | `/admin/audit-logs/{id}` | 审计日志详情（仅 ADMIN，跨租户返回 404） |

`/admin/outbox/{id}`、`/replay` 等路径需替换 `{id}` 为实际事件 ID。审计日志记录 JWT 中的用户，不信任 `X-Admin-User`。

审计动作：`AUTH_LOGIN_SUCCESS`、`AUTH_LOGIN_FAILED`、`AUTH_LOGIN_RATE_LIMITED`、`AUTH_LOGOUT`、`AUTH_REFRESH_REUSE_DETECTED`、`ORDER_CANCELLED`、`ORDER_FULFILLED`、`REFUND_CREATED`、`OUTBOX_REPLAY`、`OUTBOX_REPLAY_ALL`。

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
| `AuthSessionSpec` | 登录签发 refresh token、refresh 轮换、旧 refresh token 复用吊销整族、登出即时失效、禁用用户即时失效、非法/缺失 refresh token 400/401 |
| `IdempotencyServiceSpec` | 并发抢占、租约过期 CAS 接管、非持有者写入拒绝、KEY_REUSED、租户隔离、TTL |
| `OutboxRelaySpec` | PENDING→SENT、并发不重投、毒消息 DEAD、僵尸认领回收、失败退避、人工重放 |
| `OrderFlowSpec` | 租户隔离、下单与库存、支付成功后只发一次 `order.placed`、幂等并发、库存不足与超卖保护 |
| `OrderReconciliationJobSpec` | 孤儿订单回补、重复/并发对账只释放一次、宽限期、租户隔离、取消与并发取消 |
| `PaymentFlowSpec` | 下单不直接 PAID、回调幂等、金额不符与伪造签名拒绝、查单回填、关单、重试、跨租户隔离 |
| `IdentityScopeSpec` | 普通用户购物车/订单越权 403、ADMIN 代操作、支付单归属校验、回调按 payNo 反查租户、商品/库存写操作仅 ADMIN |
| `OrderQuerySpec` | 订单列表归属过滤与分页、按状态/创建时间窗/订单号搜索组合筛选与非法参数 400、LIKE 通配符转义、订单详情与订单项、跨用户 403/不存在 404、用户与 ADMIN 取消（关支付单/释放库存/重复取消 409/超长原因 400）、支付单列表归属与 ADMIN 过滤 |
| `EventConsumerSpec` | EventBridge envelope / 直投 JSON 解析、重复事件幂等跳过、租户隔离、非法消息抛错 |
| `SqsEventConsumerSpec` | 成功才 ack 删除、失败保留给重投/DLQ、长轮询异常处理、配置校验 |
| `RefundFlowSpec` | 全额退款成功（订单 REFUNDED/台账/库存回补/`refund.succeeded`）、重复退款幂等、跨用户 403/未支付 409/原因过长 400/ADMIN 代退款、渠道失败回滚 PAID 并重试成功、并发退款只成功一次、超时 PENDING 退款经补偿任务成功/失败回滚、超长渠道报文截断到列宽内、支付单/退款单列表筛选与参数校验 |
| `TenantFilterSpec` | 用户复核查询异常返回 503 `AUTH_BACKEND_UNAVAILABLE` 而非 401、userId 非法/用户不存在/禁用/`token_version` 不一致/缺少 tv 返回 401、校验通过放行 |
| `PostgresIntegrationSpec` | 真实 PostgreSQL：Flyway V1~V7 迁移与历史记录、部分唯一索引、订单幂等、并发下单不超卖、多线程 outbox 认领不重复不丢失、订单/支付单/退款单分页查询与筛选、取消、全额退款回补库存与悬挂退款补偿收敛、refresh token 轮换/复用吊销/登出版本号、审计日志写入与筛选查询、`shop_order.tracking_no/fulfilled_at` 列 |
| `AuditLogSpec` | 登录成功/登出/refresh token 复用写入审计日志、仅 ADMIN/AUDITOR 可查询（普通用户 403）、订单取消与发件箱重放审计、筛选/详情/400/404 |
| `AdminRbacSpec` | `AUDITOR` 只读发件箱与审计日志但重放 403；`OPERATOR` 可重放发件箱且审计记录角色为 OPERATOR、查审计 403；`CUSTOMER` 访问管理端点全部 403 |
| `AuthRateLimiterSpec` | 滑动窗口限流：达到上限返回等待秒数、上限前放行、窗口滑动过期恢复、reset 清零、并发记录计数不丢、非法窗口/上限直接放行 |
| `AuthRateLimitSpec` | HTTP 端到端：连续 5 次失败后第 6 次（即使密码正确）返回 429；成功登录清零后重新累计；未知用户同样受限；`AUTH_LOGIN_FAILED`/`AUTH_LOGIN_RATE_LIMITED` 审计可查 |
| `FulfillmentSpec` | ADMIN 发货 `PAID→FULFILLED`（物流单号/时间、用户列表与详情可见、`order.fulfilled` 事件、审计）、发货后退款/取消/重复发货 409、非 PAID/不存在/超长/非 ADMIN 校验、并发发货只成功一次且只发一次事件 |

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
| `shop.auth.refresh-token-ttl` / `AUTH_REFRESH_TTL` | `2592000` | refresh token 有效期（秒，默认 30 天） |
| `shop.refund.recovery.enabled` | `true` | 是否启用超时 PENDING 退款补偿任务 |
| `shop.refund.recovery.grace-seconds` | `120` | 退款单停留在 PENDING 多少秒后由补偿任务接管 |
| `shop.refund.recovery.interval` | `60s` | 补偿任务执行间隔 |
| `shop.refund.recovery.batch-size` | `100` | 每轮补偿最多处理的退款单数 |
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
5. 后续结构变更请新增 `V2__xxx.sql`，不要修改已在生产执行过的 `V1`；迁移脚本需保持幂等或在升级前评估锁表风险。当前已有 `V2__order_search_indexes.sql`（订单列表筛选索引）、`V3__refund.sql`（`shop_refund` 表与唯一索引）、`V4__auth_refresh.sql`（`tenant_user.token_version`、`refresh_token` 表与索引）、`V5__payment_refund_query_indexes.sql`（支付单/退款单列表筛选与搜索索引）、`V6__audit_log.sql`（`audit_log` 表与查询索引）与 `V7__order_fulfillment.sql`（`shop_order.tracking_no/fulfilled_at`）。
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
- 订单/支付单/退款单列表均支持状态、创建时间窗、单号模糊搜索（单号条件长度上限 64）及组合筛选，支付单额外支持渠道筛选；退款单提供 `GET /api/refunds` 与详情接口。单号模糊搜索使用 `%...%` 包含匹配，无法命中普通 B-Tree 索引，大表场景后续可评估 PostgreSQL trigram 索引或改为前缀搜索。
- 认证已支持 refresh token 轮换、复用检测与登出/禁用即时失效；TenantFilter 会对每个已认证请求查询一次 `tenant_user` 校验 `token_version` 与 `active`（按主键 + tenant，后续高并发可加本地/Redis 缓存），该查询遇到数据库异常时返回 503 `AUTH_BACKEND_UNAVAILABLE`（不再伪装成 401），refresh token 表暂未做过期自动清理（可定时清理 `expires_at < now` 的历史行）。
- 支付回调已按 `payNo` 反查唯一租户；若历史数据出现跨租户同号，回调会被拒绝（`PAYMENT_TENANT_AMBIGUOUS`），需人工排查。
- 本地 JDBC 购物车按“租户 + 客户 + 商品”存储；DynamoDB 购物车的同一商品数量使用原子 ADD，不同商品仍需注意整项覆盖语义。
- 事件消费闭环已实现：`OutboxRelay → EventBridge → SQS → SqsEventConsumer → EventDispatcher → OrderPlacedConsumer`，消费幂等支持 JDBC（本地/测试）和 DynamoDB（生产），失败消息不 ack 由队列重投并进入 DLQ。EventBridge 规则目标与 DLQ redrive policy 仍由部署侧 IaC 配置；当前只有 `order.placed` 处理器示例，其他事件类型需新增 `DomainEventHandler` 并注册。
- DynamoDB 幂等存储的过期租约扫描使用全表扫描，仅适合低频场景；数据量增大后应改为 GSI 或分区扫描。
- 管理端已按 `ADMIN` / `OPERATOR` / `AUDITOR` 做端点级 RBAC（发件箱只读、重放、审计查询分离），但尚无按资源/租户粒度的权限矩阵，商品/库存管理等写操作仍仅 `ADMIN`；审计日志写入为 best-effort（失败只记日志不阻断业务），权限拒绝、管理端只读查询等事件尚未纳入审计；`audit_log` 暂未做历史归档/清理。
- 登录失败限流为单实例内存滑动窗口（按 `tenantId|username`，默认 5 次/60 秒），多实例部署时各实例独立计数，需配合网关或 Redis 做全局限制；refresh/其他接口尚未限流；失败达到上限会暂时锁定该用户名，属于防暴力破解与可用性的常规权衡。
- 订单履约仅支持一次性发货 `PAID → FULFILLED`（仅 ADMIN，记录物流单号与发货时间并发出 `order.fulfilled`），未实现物流轨迹查询、分批发货与用户确认收货；`FULFILLED` 为终态，不可取消也不可退款。
- 退款当前仅支持订单**全额退款**（不支持部分金额/部分商品退款），且只接受 `PAID` 订单；`FULFILLED` 订单退款、渠道退款异步回调对账、`ORDER_DEAD_NEEDS_REFUND` 场景自动退款尚未接入，仍需人工或后续扩展。`RefundReconciliationJob` 会定时扫描超过宽限期的 PENDING 退款单，按同一 `refundNo` 幂等重试渠道并完成订单/库存/台账/事件收尾（`shop.refund.recovery.*` 可调开关、宽限期、间隔与批量）。历史「取消 PAID 订单」接口不触发渠道退款，已支付订单退款请使用 `/api/orders/{orderNo}/refund`。
- 退款库存回补针对 `COMMITTED` 预留执行 `COMMITTED→RELEASED` 并按桶回补；本地 H2 的 `cart_item`/`idempotency_record` 为原生 SQL 表，不随 `schema-generate=create-drop` 重建，跨 Spec 可能残留同 `customerId` 的购物车行（测试中需按客户清理）。
