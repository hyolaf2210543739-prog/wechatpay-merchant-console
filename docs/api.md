# 接口文档（管理端 + 小程序端 + 回调）

> 这份文档回答什么问题：接口有哪些、路径怎么拼、要什么权限、字段叫什么、金额单位是什么、错了返回哪个错误码。

本文所有路径、字段、权限点均来自 `server/pay-adapter-web/src/main/java/io/github/wxmc/adapter/web/api/*.java`，
机器可读版本见 [`openapi.yaml`](openapi.yaml)（OpenAPI 3.0.3，可直接 import 到 Swagger UI / Postman）。

---

## 1. 全局约定

| 项 | 约定 |
|---|---|
| Base URL | `https://<你的域名>/api/v1`（回调不在 `/api` 下，见第 7 节） |
| 版本 | `/api/v1/**`；破坏性变更升版本，旧版保留 ≥ 6 个月 |
| 时间 | **ISO-8601 UTC**，例如 `2026-12-06T03:30:12Z`；展示按 `Asia/Shanghai` 转换 |
| 金额 | **整数「分」**，字段名一律以 `Cents` 结尾；全链路无浮点，接口不接受"元"字符串 |
| 请求体上限 | `/api/**` 256KB，回调 64KB，超限 `413` |
| 链路追踪 | 响应头 `X-Trace-Id`；也可自带 `X-Trace-Id`（必须 32 位十六进制，否则服务端重新生成） |
| 限流 | 响应头 `X-RateLimit-Remaining`；超限 `429` + `Retry-After: 1` |
| CORS | 默认不开放（同源部署）；需跨域时由 `WXMC_ALLOWED_ORIGINS` 白名单显式放行 |

### 1.1 统一响应体

```json
{
  "code": "0",
  "message": "ok",
  "data": { },
  "trace_id": "8f14e45fceea167a5a36dedd4bea2543"
}
```

- `code` 是**字符串**：成功为 `"0"`，失败为 5 位数字错误码（见第 4 节）。前端请用字符串比较（`code === "0"`）。
- `message` 面向调用方，**永不含堆栈、SQL、类名、内部路径**；成功时为 `"ok"`。
- `data` 在失败时为 `null`（字段仍然存在，`@JsonInclude(ALWAYS)`）。
- `trace_id` 与日志、审计表里的 `trace_id` 是同一个值——报障时只贴它。

### 1.2 游标分页

所有列表接口使用**游标分页**，禁止大偏移 `offset`：

```json
{ "code": "0", "message": "ok",
  "data": { "items": [ ... ], "nextCursor": "aToxMjM0" },
  "trace_id": "..." }
```

- 请求参数：`cursor`（上次返回的 `nextCursor`）+ `limit`；
- `nextCursor` 为 `null` 表示到底；它是 base64url 不透明串（内部是 `i:<id>`），**不要自己拼**；
- 页大小上限：订单/退款 `100`，审计 `200`，商户 `500`（超出会被夹紧，不报错）；
- 游标格式非法 → `10001`（不静默忽略，避免"翻页跳数据"变成隐性 bug）。

---

## 2. 认证流程

### 2.1 三步走（含强制 MFA）

```mermaid
sequenceDiagram
    participant C as 客户端
    participant S as 服务端
    C->>S: POST /api/v1/auth/login {username, password}
    alt 未启用 MFA
        S-->>C: 200 {accessToken, refreshToken, expiresInSeconds=900}
    else 已启用 MFA
        S-->>C: 200 {requiresMfa:true, challengeToken}（challenge 5 分钟有效，不含访问令牌）
        C->>S: POST /api/v1/auth/mfa/verify {challengeToken, code}
        S-->>C: 200 {accessToken, refreshToken, expiresInSeconds=900}
    end
    Note over C,S: 访问令牌 15 分钟；刷新令牌 7 天，一次性使用 + 轮换
    C->>S: POST /api/v1/auth/refresh {refreshToken}
    S-->>C: 200 {accessToken, refreshToken(新), expiresInSeconds}
```

- **刷新令牌重放检测**：同一刷新令牌第二次使用 → 撤销整个会话家族（`familyId`）并返回 `10009`，
  用户必须重新登录。这不是 bug，是"令牌疑似被窃取"的正确处理。
- **并发会话上限 3**：登录/刷新时超出会踢掉最早的会话家族。
- **登录锁定**：同账号 5 次失败锁 15 分钟（`70004`）；同 IP 每小时 20 次（`10004`）。
- **令牌放在 `Authorization: Bearer <token>`**，不要放 Cookie/localStorage（见 [安全文档](security.md#13-已知限制诚实清单)）。

### 2.2 认证接口一览

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/auth/login` | 公开 | 账号密码；MFA 用户只拿 `challengeToken` |
| POST | `/auth/mfa/verify` | 公开 | 动态码换令牌 |
| POST | `/auth/refresh` | 公开（令牌自证） | 轮换刷新令牌 |
| POST | `/auth/logout` | 公开（令牌自证） | 撤销整个会话家族 |
| GET | `/auth/me` | 需登录 | 当前用户 + 角色 + 权限点 + 数据范围 |
| POST | `/auth/password` | 需登录 | 改口令（校验旧口令；成功后撤销该用户**全部**会话） |
| POST | `/auth/mfa/bind` | 需登录 | 开始绑定，返回 `secretBase32` + `otpauthUri` |
| POST | `/auth/mfa/bind/confirm` | 需登录 | 用动态码确认绑定 |

> ⚠️ 已知缺口：`MfaGateFilter`（未绑 MFA 的 `SUPER_ADMIN`/`FINANCE` 只能访问 `/api/v1/auth/**`）
> **已生效**：`MfaGateFilter` 注册在 `JwtAuthenticationFilter` 之后。未绑定 MFA 的 `SUPER_ADMIN`/`FINANCE`
> 只能访问 `/api/v1/auth/**`（用于完成绑定），访问其它业务接口返回 **403 + `10008`**。
> 冒烟测试 `ApplicationSmokeTest.adminWithoutMfaIsGated` 守护这条语义。

---

## 3. 权限点与数据范围

### 3.1 15 个权限点（`Permission` 枚举，code 与 `sys_permission.permission_code` 一致）

| code | 名称 | 主要接口 |
|---|---|---|
| `order:read` | 订单查看 | `GET /orders`、`/orders/{no}`、`POST /orders/{no}/query`、`GET /refunds` |
| `order:fix` | 订单人工处置 | `POST /orders`、`/reprepay`、`/close` |
| `refund:create` | 发起退款 | `POST /refunds`、`POST /refunds/{no}/query` |
| `refund:approve` | 退款复核 | `POST /refunds/{no}/approve` |
| `merchant:read` | 商户查看 | `GET /merchants`、`/merchants/{id}`、`/merchants/{id}/certs` |
| `merchant:manage` | 商户维护 | `POST /merchants`、`PATCH /merchants/{id}`、`/enable`、`/disable`、`/sub-app-id` |
| `cert:manage` | 证书与密钥管理 | `POST /merchants/{id}/certs`、`/certs/{id}/revoke`、`/platform-certs*`、`/merchants/{id}/api-v3-key`、`/app-secret` |
| `reconcile:read` | 对账查看 | `GET /reconcile/**`（除 run/handle）、报告下载 |
| `reconcile:handle` | 对账差异处理 | `POST /reconcile/run`、`POST /reconcile/batches/{b}/diffs/{d}/handle` |
| `report:read` | 报表查看 | `GET /reports/dashboard`、`/reports/daily` |
| `data:export` | 数据导出 | `GET /reports/daily/export` |
| `user:manage` | 用户管理 | `/users*`（除 roles 替换） |
| `role:manage` | 角色与权限 | `GET/POST /roles`、`POST /users/{id}/roles`、`GET /permissions` |
| `audit:read` | 审计查看 | `GET /audit`、`/audit/verify`、`/audit/actions` |
| `config:manage` | 系统配置 | `GET /system/health`、`/system/config` |

### 3.2 数据范围（`DataScope`）

- 类型：`ALL`（全公司）/ `MERCHANT`（指定商户）/ `STORE`（指定门店）。
- **由服务端从访问令牌推导**，前端请求里的 `merchantId` 只是"缩窄条件"，**不是授权依据**。
- `MERCHANT` 且集合为空 = **一个都看不到**（不是"看到全部"）。
- 越权统一返回 `70002`，且**不告诉调用方该对象属于谁**（避免侧信道）。

---

## 4. 错误码全表

分段规则：`1xxxx` 通用/认证、`2xxxx` 商户与证书、`3xxxx` 订单、`4xxxx` 退款、`5xxxx` 对账、`6xxxx` 报表、`7xxxx` 权限与审计。

### 4.1 `1xxxx` 通用与认证

| code | 含义 | HTTP |
|---|---|---|
| `10001` | 参数不合法（含 Bean Validation 失败、游标非法、结案未填理由） | 400 |
| `10002` | 未认证 / 登录状态无效 | 401 |
| `10003` | 无权限（功能权限缺失） | 403 |
| `10004` | 触发限流 | 429 |
| `10005` | 幂等冲突（同 key 不同请求 / 同请求处理中） | 409 |
| `10006` | 资源不存在 | 404 |
| `10007` | 服务内部错误（含未知异常） | 500 |
| `10008` | 需要 MFA | 401 |
| `10009` | 刷新令牌重放（已撤销全家族） | 401 |

### 4.2 `2xxxx` 商户与证书

| code | 含义 | HTTP |
|---|---|---|
| `20001` | 商户不存在 | **404** |
| `20002` | 商户已停用/非 ACTIVE，不允许下单 | 400 |
| `20003` | 特约商户 `sub_appid` 未绑定 | 400 |
| `20004` | 证书不存在/已过期 | 400 |
| `20005` | 证书轮换失败 | 400 |
| `20006` | 密文解密失败（密钥版本不匹配或密文被篡改） | 400 |
| `20007` | 未知的 KEK 标识（轮换后丢了旧 KEK） | 400 |

### 4.3 `3xxxx` 订单

| code | 含义 | HTTP |
|---|---|---|
| `30001` | 订单不存在 | **404** |
| `30002` | 订单号重复（唯一索引冲突 / 重复补录） | 409 |
| `30003` | 状态机不允许该操作 | 400 |
| `30004` | 金额非法（负数/超上限/格式） | 400 |
| `30005` | 订单已支付，不能关闭 | 409 |
| `30006` | 渠道下单/关单失败 | 400 |
| `30007` | 订单已关闭或已过期 | 400 |

### 4.4 `4xxxx` 退款

| code | 含义 | HTTP |
|---|---|---|
| `40001` | 退款单不存在 | **404** |
| `40002` | 退款金额超过可退余额（已扣在途） | 400 |
| `40003` | 退款状态不允许该操作 | 400 |
| `40004` | 需双人复核（风控命中） | 400 |
| `40005` | 退款单重复 | 409 |

### 4.5 `5xxxx` 对账

| code | 含义 | HTTP |
|---|---|---|
| `50001` | 账单下载失败 | 400 |
| `50002` | 账单格式非法 | 400 |
| `50003` | 账单汇总行与解析结果不一致（需整批重下） | 400 |
| `50004` | 对账批次不存在 | **404** |
| `50005` | 差异记录不存在 | **404** |
| `50006` | 该差异已处理，不能重复处理 | 409 |

### 4.6 `6xxxx` / `7xxxx`

| code | 含义 | HTTP |
|---|---|---|
| `60001` | 报表时间范围非法（`from > to` 或超过 366 天） | 400 |
| `70001` | 权限不足 | 403 |
| `70002` | 数据范围越权 | 403 |
| `70003` | 审计链断裂 | 400 |
| `70004` | 账号锁定 | 429 |
| `70005` | 动态码不正确 / MFA 未绑定 | **401** |

> **映射规则已统一**（`GlobalExceptionHandler.SPECIAL_STATUS` 查表 + 分段兜底）：
> 认证类（`10002`/`10008`/`10009`/`70005`）→ **401**；权限类（`10003`/`70001`/`70002`）→ **403**；
> 限流与锁定（`10004`/`70004`）→ **429**；冲突类（`10005`/`30002`/`30005`/`40005`/`50006`）→ **409**；
> 一切 `*_NOT_FOUND`（`10006`/`20001`/`30001`/`40001`/`50004`/`50005`）→ **404**；
> `10007 INTERNAL_ERROR` 与未知异常 → **500**；其余按分段（`1xxxx`→400、`2xxxx`~`7xxxx`→400）。
> 前端 `web/src/utils/errorCode.ts` 与该表一一对应，改一处需同步另一处。

---

## 5. 幂等（`Idempotency-Key`）

- 适用于 `POST` / `PUT` / `PATCH` / `DELETE`，**`/api/v1/auth/**` 除外**（登录不需要幂等键）。
- 请求头：`Idempotency-Key: <客户端生成的唯一串>`（建议 UUID），有效期 **24 小时**。
- 指纹：`method + path + query + SHA256(body)`。

| 情况 | 行为 |
|---|---|
| 同 key + 同指纹 + 已有成功响应 | 直接重放首次响应（不重复执行） |
| 同 key + 同指纹 + 仍在处理中 | `409` + `10005`「相同请求正在处理中」 |
| 同 key + 不同指纹 | `409` + `10005`「同一 Idempotency-Key 被用于不同的请求内容」 |
| 首次执行失败（非 2xx） | 不缓存，允许客户端修正后用同一 key 重试 |

> 幂等键**不能替代**业务幂等：建单的最终兜底是 `out_trade_no` / `out_refund_no` 唯一索引，
> 回调的兜底是 `notify_log.uk_notify_dedup`。

---

## 6. 管理端接口（P0 全量）

> 表内"权限"列即 `@RequirePermission` 的权限点；`—` 表示只需登录。

### 6.1 商户与证书

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/merchants` | `merchant:read` | `status?`, `keyword?`, `limit=100`（服务层夹紧到 ≤500） | `MerchantView[]`（**数组，非分页；无总数**） |
| GET | `/merchants/{id}` | `merchant:read` | — | `MerchantView` |
| POST | `/merchants` | `merchant:manage` | `CreateMerchantRequest` | `MerchantView` |
| PATCH | `/merchants/{id}` | `merchant:manage` | `{feeRateBp?, contactName?}`（当前仅费率生效） | `MerchantView` |
| POST | `/merchants/{id}/enable` | `merchant:manage` | — | `MerchantView`（校验：有 ACTIVE 证书 + 特约商户已绑 `sub_appid`） |
| POST | `/merchants/{id}/disable` | `merchant:manage` | `{reason}` | `MerchantView` |
| POST | `/merchants/{id}/sub-app-id` | `merchant:manage` | `{subAppId}`（`^wx[0-9a-f]{16}$`） | `MerchantView` |
| GET | `/merchants/{id}/certs` | `merchant:read` | `includeRetired=false` | `CertView[]`（**永不返回私钥**） |
| POST | `/merchants/{id}/certs` | `cert:manage` | `{serialNo, privateKeyPem, notBefore, notAfter}` | `CertView`（旧证书转 `ROTATING`，24h 后退役） |
| POST | `/certs/{certId}/revoke` | `cert:manage` | `{reason}` | `data:null` |
| GET | `/platform-certs` | `cert:manage` | — | `{serialNo, notBefore, notAfter, valid}[]` |
| POST | `/platform-certs/refresh` | `cert:manage` | — | `int`（成功刷新的商户数） |
| POST | `/merchants/{merchantId}/api-v3-key` | `cert:manage` | `{secret}`（32 字节） | `data:null` |
| POST | `/merchants/{merchantId}/app-secret` | `cert:manage` | `{secret}` | `data:null` |
| GET | `/merchants/{merchantId}/secrets/status` | `cert:manage` | — | `{apiV3Key:boolean, appSecret:boolean}`（只回答"配没配"） |

**`MerchantView` 字段**

```
id, merchantNo, merchantName, merchantType(NORMAL|SERVICE_PROVIDER|SUB_MERCHANT),
status(PENDING|ACTIVE|DISABLED|EXPIRED), parentMerchantId, appId, subAppId, subAppIdBound,
feeRateBp, feeRatePercent(如 "0.6"), contactName, disabledReason, createdAt, updatedAt
```

**`CertView` 字段**：`id, serialNo, status(ACTIVE|ROTATING|EXPIRED|RETIRED), notBefore, notAfter, createdAt, retiredAt`

### 6.1.1 门店（store）

| 方法 | 路径 | 权限 | 参数 / 请求体 | 返回 |
|---|---|---|---|---|
| GET | `/api/v1/stores` | `merchant:read` | `merchantId`（必填）、`includeDisabled=false`、`limit=100` | `StoreView[]` |
| POST | `/api/v1/stores` | `merchant:manage` | `{merchantId, storeCode, storeName}` | `StoreView` |
| PATCH | `/api/v1/stores/{id}` | `merchant:manage` | `{storeName?, status?("ACTIVE"|"DISABLED")}`（至少一个） | `StoreView` |
| GET | `/api/v1/stores/dict` | `merchant:read` | `merchantId`（可选；不传则取数据范围全量） | `{items: StoreView[], truncated: boolean}` |

`StoreView = {id, merchantId, storeCode, storeName, status, version, createdAt, updatedAt}`

- `storeCode`：6~32 位 `[A-Za-z0-9_-]`，同一商户内唯一（`uk_store_code(merchant_id, store_code)`）；
- 错误码：缺 `merchantId` → 400/10001；编码重复 → 400/10001；商户不存在 → 404/20001；
  门店不存在 → 404/10006；越权 → 403/70002；并发改名冲突 → 409/10005（前端提示"重试"）；
- 门店没有"删除"操作：用停用代替。历史订单引用 `store_id`，物理删除会让报表与对账断链。

### 6.2 订单

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/orders` | `order:read` | `merchantId?`, `storeId?`, `status?`(可重复), `from?`, `to?`, `outTradeNo?`, `transactionId?`, `cursor?`, `limit=20` | `PageBody<OrderView>` |
| GET | `/orders/{outTradeNo}` | `order:read` | — | `OrderView`（含状态时间线 + 关联退款） |
| POST | `/orders` | `order:fix` | `CreateOrderRequest` | `PrepayView` |
| POST | `/orders/{outTradeNo}/reprepay` | `order:fix` | — | `PrepayView`（新 `prepayId`） |
| POST | `/orders/{outTradeNo}/query` | `order:read` | — | `OrderView`（主动查单后） |
| POST | `/orders/{outTradeNo}/close` | `order:fix` | `{reason}` | `OrderView` |

**`CreateOrderRequest`**

```json
{
  "merchantId": 1,
  "storeId": 10,
  "appId": "wx1234567890abcdef",
  "subAppId": null,
  "amountCents": 12900,
  "payMethod": "JSAPI",
  "description": "手冲咖啡×2",
  "payerOpenId": "oX7Yz1...",
  "attach": "table-12"
}
```

- `amountCents`：**必填，1 ~ 100000000（100 万元）**；
- `payMethod`：`JSAPI` / `NATIVE` / `H5` / `APP`——**适配层目前只支持 JSAPI/NATIVE**，H5/APP 会返回 `30006`；
- `payerOpenId`：`JSAPI` 必填（否则 `10001`）；
- **没有 `notifyUrl` 字段**：回调地址由服务端配置决定（`WXMC_NOTIFY_URL_TEMPLATE`），
  前端能指定回调地址等于让前端决定"钱到账后通知谁"。

**`PrepayView`**：`outTradeNo, prepayId, codeUrl, status, expireAt, message`
> `status=CREATED` 且 `prepayId=null` = 本地单已建、渠道下单未成功（可凭单号稍后重试）。

**`OrderView` 字段**

```
id, outTradeNo, merchantId, storeId, appId, subAppId, channel, payMethod,
amountCents, paidAmountCents, refundedAmountCents, refundableAmountCents, feeAmountCents, feeRateBp,
status(CREATED|PAYING|PAID|REFUNDING|PARTIAL_REFUNDED|REFUNDED|CLOSED|PAY_FAILED), refundable,
transactionId, description, payerOpenIdMasked(前6后4), createdAt, expireAt, paidAt, closedAt, closeReason,
stateLogs[{fromStatus, toStatus, event, source(CALLBACK|QUERY|MANUAL|RECONCILE), sourceLabel, detail, occurredAt}],
refunds[RefundView]
```

### 6.3 退款

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/refunds` | `order:read` | `merchantId?`, `status?`, `from?`, `to?`, `outRefundNo?`, `outTradeNo?`, `cursor?`, `limit=20` | `PageBody<RefundView>` |
| POST | `/refunds` | `refund:create` | `{outTradeNo, amountCents, reason?}` | `RefundView`（命中风控时 `requiresApproval=true`，**不提交渠道**） |
| POST | `/refunds/{outRefundNo}/approve` | `refund:approve` | `{note?}` | `RefundView` |
| POST | `/refunds/{outRefundNo}/query` | `refund:create` | — | `RefundView`（主动查退款，收敛异步结果） |

**`RefundView` 字段**：`id, outRefundNo, outTradeNo, amountCents, status(CREATED|PROCESSING|SUCCESS|FAILED), channelRefundId, reason, operatorId, requiresApproval, approvedBy, approvedAt, failureCode, createdAt, finishedAt`

> 双人复核的硬约束：`refund:create` 与 `refund:approve` 是两个权限点，且 `RefundOrder.approve()`
> 拒绝"复核人 == 发起人"。风控阈值见 [安全文档业务风控](security.md#10-业务风控资金侧)。

### 6.4 对账

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/reconcile/batches` | `reconcile:read` | `date`（`yyyy-MM-dd`，必填） | `BatchView[]` |
| POST | `/reconcile/run` | `reconcile:handle` | `{date}` | `{batchesCreated, batchesSucceeded, batchesFailed, diffCount, assetLossRiskCount, failures[]}` |
| GET | `/reconcile/batches/{id}` | `reconcile:read` | — | `BatchDetailView` |
| GET | `/reconcile/batches/{id}/diffs` | `reconcile:read` | `code?`(D01..D07), `onlyOpen=true` | `ReconcileDiffView[]` |
| POST | `/reconcile/batches/{batchId}/diffs/{diffId}/handle` | `reconcile:handle` | `{action, note?}` | `data:null` |
| GET | `/reconcile/batches/{id}/report` | `reconcile:read` | `format=csv` | **CSV 文件流**（`text/csv`，带 BOM） |
| GET | `/reconcile/actions` | `reconcile:read` | — | `[{code, label}]`（前端不要硬编码动作字典） |

**`action` 允许值**：`REBUILD_ORDER`（补录长款）/ `MARK_DUPLICATE` / `SYNC_STATUS` / `FREEZE` / `IGNORE`（必须填 `note`）。
**每个差异码允许哪些动作由后端白名单强制**，见 [对账文档差异矩阵](audit.md#3-差异码处理矩阵d01d07与代码白名单严格一致)。

**`ReconcileDiffView` 字段**：`id, batchId, diffCode, diffCodeLabel, outTradeNo, outRefundNo, channelTxnId, localAmountCents, channelAmountCents, amountGapCents, detail, status(OPEN|HANDLED|IGNORED), assetLossRisk, autoFixable, handledBy, handlingAction, handledNote`

### 6.5 报表

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/reports/dashboard` | `report:read` | — | `{today{...}, trend[], topMerchants[], alerts{...}}` |
| GET | `/reports/daily` | `report:read` | `from`, `to`（必填，≤366 天）, `merchantId?`, `storeId?` | `DailyRow[]` |
| GET | `/reports/daily/export` | `data:export` | 同上 | **CSV 文件流** |

**`DailyRow` 字段**：`statDate, merchantId, storeId, transactionAmountCents, refundAmountCents, feeAmountCents, netReceivedAmountCents, netSettlementAmountCents, orderCount, refundCount, refundRate`

口径定义（唯一实现 `ReportMetrics`）见 [对账文档报表口径](audit.md#7-报表口径定义唯一实现-reportmetrics)。

### 6.6 审计

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/audit` | `audit:read` | `actorId?`, `action?`(`AuditAction` 名，大写), `resourceType?`, `from?`, `to?`, `cursor?`, `limit=50`(≤200) | `PageBody<AuditView>` |
| GET | `/audit/verify` | `audit:read` | `from`, `to`（必填，窗口 ≤10000 条） | `{valid, checkedCount, brokenIndex, reason}` |
| GET | `/audit/actions` | `audit:read` | — | `[{code, label}]`（29 个必审动作） |

**`AuditView` 字段**：`id, traceId, actorType(USER|SYSTEM|API), actorId, action, resourceType, resourceId, ip, result(SUCCESS|FAIL|DENIED), createdAt, prevHash, hash`

> 审计表只有 `INSERT`/`SELECT` 权限，因此**没有**"删除审计""修改审计"接口——这是设计，不是遗漏。

### 6.7 用户与角色

| 方法 | 路径 | 权限 | 请求 | 响应 |
|---|---|---|---|---|
| GET | `/users` | `user:manage` | `limit=50`（≤200）, `offset=0`（用户列表规模小，这里用 offset；**无 keyword/status 过滤**） | `UserView[]` |
| POST | `/users` | `user:manage` | `{username, displayName?, password, roleCodes?}` | `UserView` |
| POST | `/users/{id}/disable` | `user:manage` | `{reason?}` | `data:null` |
| POST | `/users/{id}/enable` | `user:manage` | — | `data:null` |
| POST | `/users/{id}/reset-password` | `user:manage` | `{newPassword}` | `data:null` |
| POST | `/users/{id}/roles` | `role:manage` | `{roleCodes[]}` | `data:null` |
| GET | `/roles` | `role:manage` | — | `RoleView[]` |
| POST | `/roles` | `role:manage` | `{code, name, permissions[], dataScopeType, merchantIds?, storeIds?}` | `data:null`（按 `code` upsert；**没有独立的编辑/删除接口**，改角色也是调它） |
| GET | `/permissions` | `role:manage` | — | `[{code, label}]` |

**`UserView` 字段**：`id, username, displayName, status, mfaEnabled, roles[], permissions[], dataScopeType, mustChangePassword, lastLoginAt`（**不含口令哈希与密钥**）

### 6.8 系统

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/system/health` | `config:manage` | `{version, uptimeSeconds, database{status,latencyMs}, redis{status,latencyMs}, openDiffs, stuckOrders, certAlerts[], auditChain{valid,checkedCount,reason}}` |
| GET | `/system/config` | `config:manage` | 非敏感约定：`{version, timezone:"Asia/Shanghai", currency:"CNY", pageSizeLimit:128, conventions}` |
| GET | `/actuator/health`、`/actuator/info` | 公开 | 容器/负载均衡探针用（`management.endpoint.health.probes.enabled=true`，含 liveness/readiness） |
| GET | `/actuator/metrics`、`/actuator/prometheus` | 需认证 | **指标契约见 [部署手册 · 指标契约](deployment.md#65-指标契约prometheus-告警依赖这些名字)**；由内网 Prometheus 抓取 |

> **公网不暴露 `/actuator`**：`deploy/nginx.conf` 对 `location /actuator` 直接返回 404（含 Prometheus 端点），
> 指标只能在 compose 的 `wxmc-back`（`internal: true`）网络内抓。
> 直接暴露应用端口时请自行加 IP 白名单——`/actuator/prometheus` 会泄露业务量级与错误率。

> `database.status` / `redis.status` 取值：`UP` / `DOWN` / `DEGRADED` / **`UNUSED`**（`UNUSED` = 单机部署未启用 Redis，
> 如实报告，而不是假装健康）。

---

## 7. 小程序端接口（`/api/v1/public/**`）

独立令牌（2 小时），**不接受管理端令牌，也不能用于管理端接口**。详见 [小程序接入指南](miniprogram.md#6-后台为小程序提供的-6-个能力已实现)。

| 方法 | 路径 | 令牌 | 请求 | 响应 |
|---|---|---|---|---|
| POST | `/public/auth/login` | 不需要 | `{appId, code}` | `{token, expiresInSeconds, appId, businessIdentity, unionid, merchantId, storeId}` |
| POST | `/public/orders/precheck` | 不需要 | `{merchantId, storeId?, amountCents}` | `{payable, reasons[], maxAmountCents}` |
| POST | `/public/orders` | `X-Mp-Token` | `{merchantId, storeId?, amountCents, description?, attach?}` | `{outTradeNo, payParams{timeStamp,nonceStr,package,signType,paySign}, status, expireAtEpochSecond}` |
| GET | `/public/orders/{outTradeNo}/status` | `X-Mp-Token` | — | `{outTradeNo, status, amountCents, paidAmountCents, paidAt, terminal}` |
| GET | `/public/stores` | 不需要 | `merchantId`（必填） | `[{merchantId, storeId, merchantName, merchantNo, storeName, storeCode}]`（商户尚未建门店时退回商户级一行，`storeId/storeName/storeCode` 省略） |
| GET | `/public/subscribe-templates` | 不需要 | — | `[{key, templateId, title}]` |

令牌传递：`X-Mp-Token: <token>` 或 `Authorization: Bearer <token>`；失败统一 401（不区分原因）。

---

## 8. 回调接口（不在 `/api` 下）

| 方法 | 路径 | 认证 | 说明 |
|---|---|---|---|
| POST | `/notify/wechat/{merchantId}` | 验签（非令牌） | 微信支付回调。成功/重复 → `200 {"code":"SUCCESS","message":"成功"}`；**报文问题（验签不符/时间戳超窗/解密失败/超 64KB）→ 401**；**我方暂时不可用（平台证书或商户证书/APIv3 密钥不可用）→ 503**，让微信退避重试 |

处理 7 步（限大小 → 验签 → 时间戳 ±5 分钟 → 解密 → 幂等 → 落库 → 立即 200）见 [安全文档回调安全](security.md#8-回调安全7-步顺序固定)。

> 注意：回调路径里的 `{merchantId}` 是**本地商户主键**，与微信回调报文无关——
> 由 `WXMC_NOTIFY_URL_TEMPLATE` 拼出（默认 `https://notify.example.com/notify/wechat/{merchantId}`）。
> 因此**每个商户的回调 URL 不同**，需要在商户接入时把对应 URL 配到下单的 `notify_url`（后台自动做）。

---

## 9. 请求示例（可直接跑）

```bash
BASE=http://127.0.0.1:8080/api/v1

# 1) 登录
curl -s -X POST $BASE/auth/login -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"Demo#Passw0rd!"}'
# → {"code":"0","data":{"requiresMfa":true,"challengeToken":"..."}}

# 2) 过 MFA 拿令牌
curl -s -X POST $BASE/auth/mfa/verify -H 'Content-Type: application/json' \
  -d '{"challengeToken":"...","code":"123456"}'
# → {"code":"0","data":{"accessToken":"eyJ...","refreshToken":"...","expiresInSeconds":900}}

# 3) 查订单列表（游标分页）
curl -s "$BASE/orders?limit=20" -H "Authorization: Bearer $TOKEN"

# 4) 下单（带幂等键）
curl -s -X POST $BASE/orders \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $(uuidgen)" \
  -d '{"merchantId":1,"amountCents":1,"payMethod":"NATIVE","description":"1 分钱连通性测试"}'

# 5) 发起退款
curl -s -X POST $BASE/refunds -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $(uuidgen)" -d '{"outTradeNo":"WXMC...","amountCents":1,"reason":"测试"}'
```

---

## 10. 已知缺口（接口层面）

1. **支付方式只支持 JSAPI / NATIVE**：`H5` / `APP` / 付款码、分账、微信支付公钥模式均未实现
   （API 层会收下 `H5`/`APP` 参数，到适配层抛 `UNSUPPORTED_PAY_METHOD`——建议后续在 API 层直接 400）。
2. ~~`/api/v1/public/stores` 按商户维度返回~~ —— **已修复**：门店模块已落地（`store` 表 + `StoreRepository` + 管理端接口），
   商户配置门店后按门店维度返回，停用门店不出现。
3. **契约瑕疵**：`DailyRow.merchantId` 是 `string`（其它视图是 number）；
   `GET /merchants` 返回数组且无分页/总数；`GET /users` 只有 `limit/offset`（无 `keyword`/`status`）；
   角色只能 upsert、无独立编辑/删除接口。
4. **开放 API（AppID + AppSecret HMAC）未实现**（P1）：`AuditContext.api(...)` 已预留。
5. **无 `/api/v1/docs`**：未集成 Swagger UI，请导入 [`openapi.yaml`](openapi.yaml) 到自己的工具。
6. **限流只有 IP 级三层桶**：企划书 11.7 的"App 级 + 接口级（下单 20/s、查询 50/s）"未实现。
7. **成功码是字符串 `"0"`**：第三方集成方请按字符串处理（前端 `web/src/api/http.ts` 已按字符串兼容）。
8. **无 E2E / 真机 / 渗透测试**：接口行为有 587 个服务端测试覆盖（含越权矩阵端到端用例）；
   压测脚本已就绪但未执行，真实渠道验证也没有。
