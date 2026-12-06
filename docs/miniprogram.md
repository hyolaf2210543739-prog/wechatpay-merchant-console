# 小程序端接入指南

> 这份文档回答什么问题：小程序要接这个后台，接口怎么调、哪些坑会让你上线当天才炸、后台现在到底给你提供了什么。

---

## 🔴 第一页：普通模式 vs 服务商模式，接口与参数完全不同

**这是本项目最常见、代价最大的一类错误：按普通商户模式写完才发现自己是服务商模式，全线报错。**

对照表（路径与字段来自 [`WechatPayChannel`](../server/pay-adapter-wechat/src/main/java/io/github/wxmc/adapter/wechat/channel/WechatPayChannel.java) 的实际常量，不是抄文档）：

| 动作 | 普通商户模式（`NORMAL`） | 服务商模式（`SERVICE_PROVIDER` / `SUB_MERCHANT`） |
|---|---|---|
| JSAPI 下单 | `POST /v3/pay/transactions/jsapi` | `POST /v3/pay/partner/transactions/jsapi` |
| Native 下单 | `POST /v3/pay/transactions/native` | `POST /v3/pay/partner/transactions/native` |
| 查单 | `GET /v3/pay/transactions/out-trade-no/{no}?mchid=` | `GET /v3/pay/partner/transactions/out-trade-no/{no}?sp_mchid=&sub_mchid=` |
| 关单 | `POST /v3/pay/transactions/out-trade-no/{no}/close`（body `mchid`） | `POST /v3/pay/partner/transactions/out-trade-no/{no}/close`（body `sp_mchid`+`sub_mchid`） |
| 退款 | `POST /v3/refund/domestic/refunds` | 同左，**body 额外带 `sub_mchid`** |
| 查退款 | `GET /v3/refund/domestic/refunds/{no}` | 同左，额外带 `?sub_mchid=` |
| 身份字段 | `appid` + `mchid` + `openid` | `sp_appid` + `sp_mchid` + `sub_appid` + `sub_mchid`，付款人 `sub_openid`（或 `openid`，见下） |
| 谁收钱 | 该商户号自己 | **特约商户（`sub_mchid`）自己**，服务商不碰钱 |

### 付款人字段到底填 `openid` 还是 `sub_openid`？

微信有一条容易忽略的规则，本项目已把它写死在适配层（`WechatPayChannel.openIdField`）：

- 普通模式 → 一律 `openid`
- 服务商模式且 `sp_appid` 与 `sub_appid` **相同** → `openid`
- 服务商模式且 `sp_appid` 与 `sub_appid` **不同** → `sub_openid`

> 所以你**不需要**在业务代码里判断 appid 组合，但你必须保证：传进来的 openid 是「属于当前 appid 的 openid」。
> 见第 3 节（openid 是 per-appid 的）。

### 怎么知道自己是哪种模式？

后台的商户主档有 `merchantType`（`MerchantType`）：`NORMAL` / `SERVICE_PROVIDER` / `SUB_MERCHANT`。
它决定 `ChannelContext.partnerMode()`，进而决定调哪套接口——**由数据决定，不是配置开关**。
「配置写成普通模式、服务商商户全线报错」这类事故在本项目里被结构性地排除了。

---

## 1. 三种商户类型的关系

```
SERVICE_PROVIDER（服务商，sp_mchid）
        │  代发起
        ▼
SUB_MERCHANT（特约商户，sub_mchid）── 资金直接清算到这里
        │
NORMAL（普通商户，mchid）── 自己收款，与服务商无关
```

- `SUB_MERCHANT` 建档时**必须**指定 `parentMerchantId`（否则 `10001` 参数不合法："特约商户必须指定所属服务商"）。
- 后台在 `MerchantApplicationService.channelContext()` 里自动带出父商户的服务商号，
  特约商户不需要自己拼 `sp_mchid`。

---

## 2. `sub_appid` 必须先完成授权绑定，否则报错信息完全不提示原因

**症状**：下单返回 `APPID_MCHID_NOT_MATCH`，报错信息不说为什么，排查极耗时。

**原因**：特约商户的小程序 AppID 与服务商 AppID 之间没有授权关系（需在微信侧完成绑定）。

**本项目的处理方式**（这是"把踩坑做成流程强制项"，不是提示）：

| 关卡 | 位置 | 行为 |
|---|---|---|
| 建档时 | `MerchantController.create` → `Merchant` 构造 | 允许 `subAppId` 为空（先建档后绑定） |
| 绑定 AppID | `POST /api/v1/merchants/{id}/sub-app-id` | `sub_appid` 必须匹配 `^wx[0-9a-f]{16}$`，否则"格式不合法" |
| **启用时** | `Merchant.activate()` | 特约商户未绑定并授权 `sub_appid` → 抛 `20003 MERCHANT_APPID_NOT_BOUND`，**拒绝启用** |
| 下单时 | `Merchant.canPrepay()` | 非 `ACTIVE` 一律拒绝（`20002 MERCHANT_DISABLED`） |

对应字段：`merchant.sub_app_id` / `merchant.sub_app_id_bound`（`V1__init_schema.sql`）。
接口返回的 `MerchantView` 含 `subAppId`、`subAppIdBound`，前端据此提示"待绑定"。

> **给接入方的建议**：把"`sub_appid` 绑定完成"写进你自己的上线检查清单第 1 条。
> 这活儿在微信侧做，后台只能拦住你"没绑就启用"，不能替你绑。

---

## 3. openid 是 per-appid 的：不要当全局唯一

**同一个用户在不同小程序里的 openid 完全不同。** 把 openid 当全局主键 = 用户串号 + 订单归属错。

数据库层已经强制（`V1__init_schema.sql`）：

```sql
CREATE TABLE mp_user (
  ...
  appid  VARCHAR(32) NOT NULL,
  openid VARCHAR(64) NOT NULL,
  unionid VARCHAR(64) NULL,
  business_id VARCHAR(64) NULL,   -- 在本后台内的业务身份
  ...
  UNIQUE KEY uk_appid_openid (appid, openid),   -- ← 联合唯一，不是 openid 单独唯一
  KEY idx_mp_unionid (unionid)
)
```

- 联合唯一：`(appid, openid)`
- 跨端识别用 `unionid`，**前提**是所有小程序绑定到同一个开放平台账号
- 支付单里存的是 `payer_open_id_cipher`（字段级密文，L3），接口返回时脱敏为前 6 后 4
  （`OrderView.maskOpenId`，如 `oX7Yz1****9Kp2`）

> 换 openid 的接口已实现：`POST /api/v1/public/auth/login`（入参 `appId` + `code`，见第 6 节能力 3）。
> openid 只在服务端留档，返回给前端的是 `businessIdentity` 与（可选的）`unionid`——前端不需要、也不应该拿到 openid。

---

## 4. `prepay_id` 有效期 2 小时，且**不能被并发复用**

- 后台的订单有效期固定为 2 小时（`OrderApplicationService.ORDER_TTL = Duration.ofHours(2)`），
  落库到 `payment_order.expire_at`，同时作为 `time_expire` 下发给微信（北京时间 `+08:00` 格式）。
- **不能"下单一次存起来反复用"**。正确做法：
  1. 每次拉起支付前重新下单；或
  2. 同一订单 2 小时内缓存，但**限制单一 `prepay_id` 只拉起一次**。
- 本项目提供专门的重拉接口：`POST /api/v1/orders/{outTradeNo}/reprepay`
  → 重新向渠道下单取新 `prepay_id`，返回 `PrepayView`。
  - 允许的状态：`CREATED` / `PAYING` / `PAY_FAILED`；已支付/已关闭会返回 `30003` / `30007`。
  - 订单已过期 → `30007 ORDER_CLOSED`（"订单已过期，请重新下单"）。

`PrepayView` 字段（前端就用这几个）：

```json
{
  "outTradeNo": "WXMC20261206093012A1B2C3D4",
  "prepayId": "wx061234567890abcdef1234567890ab",
  "codeUrl": null,
  "status": "PAYING",
  "expireAt": "2026-12-06T03:30:12Z",
  "message": "支付凭证已下发"
}
```

> `status=CREATED` 且 `prepayId=null` 表示**本地单已建、渠道下单没成功**。
> 前端此时应提示"支付暂不可用，请稍后重试"，**绝对不要**拿空 `prepayId` 去调 `wx.requestPayment`。

---

## 5. 上线卡点：域名白名单与审核

### 5.1 请求域名白名单（经典事故）

必须满足：**HTTPS、已备案、不能用 IP、不能带端口、TLS 1.2 以上、不支持自签名证书**，且修改次数有限。

最容易翻车的路径：开发者工具勾了"不校验合法域名" → 本地正常；真机预览同 WiFi → 也正常；上线后全炸。

> **开发第一天就用真机 + 未勾选校验的方式联调一次。**（企划书 10.3，这不是建议，是省下三天工期的做法）

需要配的域名：
- `request 合法域名`：你的管理端 API 域名（如 `https://api.example.com`）
- 回调不需要小程序配：它由**微信服务器**访问你的 `notify_url`（`wxmc.wechat.notify-url-template`，
  默认示例 `https://notify.example.com/notify/wechat/{merchantId}`），因此回调域名必须公网可达且证书链完整。

### 5.2 iOS 虚拟支付禁令（硬规定）

**iOS 端严禁虚拟支付**：卖课、卖会员、卖点卡、卖虚拟道具，一律不能用微信支付。
若你的企业客户涉及此类业务，小程序方案从根上不成立，得转 H5 或 App。

这件事必须在**立项阶段**排掉，不能等审核被拒（见 [安全设计 · 合规](security.md#137-合规类)）。

### 5.3 类目与审核

- 收款需对应类目资质（电商平台、商家自营等），类目不符直接驳回
- 常见驳回：功能不完整、诱导分享、类目与实际功能不符
- 审核前自查：隐私保护指引已配、UGC 已接内容安全、iOS 侧无虚拟支付入口

---

## 6. 后台为小程序提供的 6 个能力（已实现）

接口全部挂在 `/api/v1/public/**`，**与管理端权限完全隔离**：小程序令牌只代表"某个 appid 下的某个用户"，
不能用于任何管理端接口（`$typ` 声明不同 + 路径不重叠）。

### 6.1 一张表看清 6 个能力

| # | 能力 | 方法与路径 | 是否需要小程序令牌 | 请求 | 响应 |
|---|---|---|---|---|---|
| 1 | 统一下单 | `POST /api/v1/public/orders` | ✅ `X-Mp-Token` | `{merchantId, storeId?, amountCents, description?, attach?}` | `{outTradeNo, payParams{timeStamp,nonceStr,package,signType,paySign}, status, expireAtEpochSecond}` |
| 2 | 支付结果查询 | `GET /api/v1/public/orders/{outTradeNo}/status` | ✅ `X-Mp-Token` | — | `{outTradeNo, status, amountCents, paidAmountCents, paidAt, terminal}` |
| 3 | 用户身份 | `POST /api/v1/public/auth/login` | ❌（公开） | `{appId, code}` | `{token, expiresInSeconds, appId, businessIdentity, unionid, merchantId, storeId}` |
| 4 | 可支付性预检 | `POST /api/v1/public/orders/precheck` | ❌（公开） | `{merchantId, storeId?, amountCents}` | `{payable, reasons[], maxAmountCents}` |
| 5 | 门店/商户列表 | `GET /api/v1/public/stores?merchantId=` | ❌（公开） | — | `[{merchantId, storeId, merchantName, merchantNo}]` |
| 6 | 订阅消息模板 | `GET /api/v1/public/subscribe-templates` | ❌（公开） | — | `[{key, templateId, title}]` |

**令牌怎么带**：`X-Mp-Token: <token>`，或 `Authorization: Bearer <token>`（两种都接受）。
令牌有效期 **2 小时**（比管理端刷新周期短：小程序可以随时重新 `wx.login`）。解析失败统一 401，不区分"格式错/过期/类型不对"。

### 6.2 各能力的落地细节

**能力 1 · 统一下单**（`MiniProgramApplicationService.createOrder`）

- 后端按 `merchantId` 自动装配 `ChannelContext`：特约商户自带父服务商的 `sp_mchid`，前端不需要拼任何服务商参数。
- 下单前会**先跑一遍预检**（复用能力 4），不通过直接 `20002 MERCHANT_DISABLED` 并带上原因。
- `payParams` 已按小程序 SDK 要求签好（`timeStamp/nonceStr/package/signType/paySign`），
  **前端不做任何签名计算**——前端算签名等于把私钥逻辑暴露出去。
- 渠道下单失败（`prepayId=null`）→ 抛 `30006 ORDER_CHANNEL_ERROR`，不返回半成品。
- 只支持 **JSAPI**（小程序场景本来也只有 JSAPI）。

**能力 2 · 支付结果查询**

- **只允许查自己的单**：用令牌里的 `openid` 与订单的 `payer_open_id` 比对，不匹配直接回 `30001 订单不存在`
  （不暴露"存在但不属于你"，防横向越权）。
- 返回 `terminal` 布尔值，前端判断"还要不要继续轮询"。

**能力 3 · 用户身份**

- 后端用 `code` 调 `jscode2session` 换 `openid`/`unionid`，按 `(appid, openid)` 落 `mp_user`，
  生成/复用 `businessId` 作为"本系统内的业务身份"。
- **`session_key` 永不下发前端**（只在服务端用于换取身份）。

**能力 4 · 可支付性预检**

检查项（`precheck`）：商户存在 → 商户 `ACTIVE` → 特约商户 `sub_appid` 已绑定 → 金额 > 0 → 金额 ≤ 100 万元。
返回 `reasons[]` 中文说明（例如"商户尚未完成 sub_appid 授权绑定（直接下单会得到 APPID_MCHID_NOT_MATCH）"）。

> 这正是"把错误前置"：比用户点了支付再报错体验好，也避免"付不了还占了一个 `out_trade_no`"的脏单。

**能力 5 · 门店/商户列表**

⚠️ **当前实现只返回商户维度一行**（`storeId=null`）：`store` 表已建（`V1__init_schema.sql`），
门店模块已落地（`StoreRepository` + `/api/v1/stores` 管理端接口），因此"按门店切换"可用：
商户建好门店后，本接口按门店维度返回；一家门店都没建时退回商户级一行（兼容存量小程序）。

**能力 6 · 订阅消息模板**

模板 ID 由**环境变量**注入（`wxmc.miniprogram.templates`），格式 `key:templateId:标题,key2:templateId2:标题2`。
不落库是刻意的：避免多环境模板 ID 混用。AppSecret 侧走 `wxmc.miniprogram.app-secrets`（`appid:secret,...`）作为兜底，
生产建议把 AppSecret 写入商户表（`merchant.app_secret_cipher`，信封加密）。

### 6.3 为什么把这 6 个能力单独做成一套接口

如果让小程序直接用管理端接口（`POST /api/v1/orders` 等），就必须给小程序发一个管理员令牌——
令牌泄露 = 全商户可下单、可退款、可查所有订单。**这在安全上不可接受**，所以：
小程序侧只有四件事可做（登录、预检、下单、查自己的单），其余全部关在管理端权限体系后面。

---

## 7. 支付结果：前端 `success` 不代表钱到账

`wx.requestPayment` 的 `success` 只代表"用户完成了支付动作并返回"，**不代表资金到账或订单成功**。

### 7.1 正确流程

```mermaid
sequenceDiagram
    participant U as 用户
    participant MP as 小程序
    participant BE as 后台
    participant WX as 微信支付

    U->>MP: 点击支付
    MP->>BE: 下单（拿 prepayId）
    BE->>WX: /v3/pay/(partner/)transactions/jsapi
    WX-->>BE: prepay_id
    BE-->>MP: PrepayView(prepayId, expireAt)
    MP->>U: wx.requestPayment(prepayId)
    U-->>MP: success（只代表动作完成）
    MP->>U: 展示「支付处理中」
    loop 轮询 1s / 2s / 3s 递减，最多 10 次
        MP->>BE: 查订单终态
        BE->>WX: （可选）主动查单
        BE-->>MP: status
    end
    alt 已终态（PAID / PARTIAL_REFUNDED / REFUNDED / CLOSED）
        MP->>U: 展示终态
    else 超时仍未终态
        MP->>U: 「支付结果确认中，请稍后在订单列表查看」
    end
```

要点：

1. `success` → 只展示"处理中"，**不要**展示"支付成功"。
2. 轮询后台查询接口（1s / 2s / 3s 递减，最多 10 次），不是自己定时查微信。
   小程序用 `GET /api/v1/public/orders/{outTradeNo}/status`（带 `X-Mp-Token`），
   返回里的 `terminal=true` 即为终态。
3. 后台以**回调或主动查单**的结果为准返回终态。
4. 超时未终态 → 明确告诉用户"稍后在订单列表查看"，不要一直转圈。
5. **必须区分 `fail` 的两种情况**：用户主动取消（`errMsg` 含 `cancel`）与真实失败。
   混在一起会让「用户自己点了取消」看到红色"支付失败"，体验极差。

### 7.2 终态枚举（与后端一致）

`OrderStatus`：`CREATED` / `PAYING` / `PAID` / `REFUNDING` / `PARTIAL_REFUNDED` / `REFUNDED` / `CLOSED` / `PAY_FAILED`。

- 可视为"钱已到"：`PAID`、`REFUNDING`、`PARTIAL_REFUNDED`、`REFUNDED`（`isPaidLike()`）
- 终态：`REFUNDED`、`CLOSED`（`isTerminal()`）
- `CLOSED` 之后又来钱 → 不允许改回 `PAID`，只能走次日对账**长款 D01 补录**（这是审计要求，不是 bug）

---

## 8. 合规：隐私保护指引不能漏

- 调用 `getPhoneNumber`、`getLocation`、`chooseAddress` 等接口前，必须在小程序后台配置
  《用户隐私保护指引》并完成用户授权。**未配置的接口会静默失败**，且不报明显错误。
- 手机号快速验证组件是**按次计费**的，接入前测算成本。
- **`session_key` 永不下载到前端**（后台不返回，也不该由前端解密手机号）。
- `code` 校验必须一次性使用。
- UGC 场景必须接内容安全（`msgSecCheck`），否则小程序可能被下架。

---

## 9. 高频坑对照表

| 坑 | 后果 | 规避 | 本项目的防线 |
|---|---|---|---|
| 用普通模式接口接服务商 | 全线报错 | 文档首页标注差异（就是本页第 1 节） | 由 `MerchantType` 自动决定路径 |
| `sub_appid` 未绑定 | `APPID_MCHID_NOT_MATCH`，难排查 | 接入流程强制校验 | 启用时 `Merchant.activate()` 直接拒绝 |
| openid 当全局唯一 | 用户串号、订单归属错 | `(appid, openid)` 联合唯一 | `mp_user.uk_appid_openid` |
| 域名白名单没配 | 上线后才炸 | 第一天真机 + 不勾校验联调 | 见 5.1 |
| 信前端 `success` | 未到账显示成功 | 轮询后端终态 | 见第 7 节 |
| 隐私指引未配 | 接口静默失败 | 上线清单强制项 | 见第 8 节 |
| iOS 做虚拟支付 | 审核必拒 | 立项阶段就排掉 | 见 5.2 |
| 同一 `prepay_id` 复用 | 第二次拉起失败 | 每次支付重新下单 | `reprepay` 接口 + 2h TTL |
| **`access_token` 每实例各自刷新** | **互相踢掉，消息随机失败** | **全局中控 + 分布式锁** | `AccessTokenManager`：`LockRegistry` 分布式锁 + 锁内双重检查 + 提前 5 分钟刷新 |
| `session_key` 下发前端 | 用户数据可解密 | 只在服务端持有 | 后台不返回 |
| 内容安全漏接 | 小程序被下架 | UGC 强制 `msgSecCheck` | 待接入（后台不代做，属于你的小程序义务） |
| 用 `H5`/`APP` 支付方式下单 | 渠道直接拒绝 | 只用 JSAPI / NATIVE | 适配层对 H5/APP 抛 `UNSUPPORTED_PAY_METHOD`（**当前只支持 JSAPI/NATIVE**） |

> **`access_token` 单独强调**：微信的 `access_token` 有效期 7200 秒、**全局唯一，新获取会使旧的立即失效**。
> 部署 4 个实例各刷各的，就会得到"消息时好时坏、日志全是 token 失效"这种极难排查的故障。
> 本项目已实现单一刷新点（`AccessTokenManager`）：`LockRegistry` 分布式锁 + 锁内双重检查 + 提前 5 分钟刷新 +
> "刷新失败绝不返回过期 token"。`LockRegistry` 有 Redis（`RedisLockRegistry`）与进程内（`InMemoryLockRegistry`）
> 两种实现——**多实例部署必须开 Redis**，否则锁退化为单进程语义，"互相踢掉"的老问题会回来。

---

## 10. 给接入方的落地清单（可直接抄）

- [ ] 确认自己的商户类型（`NORMAL` / `SERVICE_PROVIDER` / `SUB_MERCHANT`），并确认调用的是对应模式的接口
- [ ] 特约商户已完成 `sub_appid` 授权绑定（后台 `subAppIdBound=true`）
- [ ] `request 合法域名` 已配置，且用**真机 + 不勾校验**联调过
- [ ] 部署了 1 分钱测试订单，走过完整链路：下单 → 支付 → 回调 → 查单 → 退款 → 对账
- [ ] 隐私保护指引已配置；`session_key` 未下发前端
- [ ] iOS 侧确认无虚拟支付业务
- [ ] 支付结果轮询逻辑已实现（含取消 vs 失败的区分文案）
- [ ] 退款到账时间文案已写清（1–3 个工作日）
- [ ] `access_token` 全局单点刷新（多实例部署时检查）
- [ ] 主包 < 2MB（支付逻辑轻量化 + 分包预下载）

---

## 11. 已知缺口（小程序相关）

1. ~~门店列表不完整~~（能力 5）—— **已修复**：门店维度返回，停用门店不出现。
   多门店切换功能因此只能"按商户切"，不能"按门店切"。
2. **`H5` / `APP` 支付方式在管理端 API 被接受、到适配层才报错**：`CreateOrderRequest.payMethod` 是 `PayMethod` 枚举，
   但 `WechatPayChannel` 对 `H5`/`APP` 抛 `UNSUPPORTED_PAY_METHOD`。建议后续在 API 层直接拒绝（400），
   避免"参数收下了、渠道才报错"。小程序侧不受影响（固定 JSAPI）。
3. **退款事件回调的契约缺口**：`NotifyEvent` 没有 `refundState` 字段，适配层把 `refund_status=SUCCESS`
   退化为 `TradeState.REFUND`、其余为 `UNKNOWN`（代码注释已标注为"建议的契约变更"）。
4. **真机测试（iOS + Android）未执行**：没有可用商户号与已备案域名；`deploy/` 已交付但未在真实环境验证
   （见 [部署手册 1.7 验证清单](deployment.md#17-部署验证清单当前状态待部署环境验证)）。
5. **只支持 JSAPI / NATIVE**：`H5`、`APP`、付款码、分账、微信支付公钥模式未实现（见第 9 节末的说明）。
5. **小程序端无消息推送**：订阅消息模板只是"下发模板 ID"，真正发消息还需要 `access_token` + 发送逻辑（当前未实现发送），
   属于 P1 通知中心范围。
