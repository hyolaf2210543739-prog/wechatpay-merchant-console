# 安全设计

> 这份文档回答什么问题：这套系统可能被怎么打、每一层用什么挡住、哪些地方现在还挡不住（是的，这份文档会诚实列出未完成的安全控制）。

资金类系统的安全不是"加了登录就算完成"。本章按七层纵深展开：威胁建模 → 身份 → 密钥 → 传输 →
数据 → 应用 → 业务风控，最后是供应链、漏洞响应，以及**已知限制**。

---

## 1. STRIDE 威胁建模

| 威胁 | 本系统的具体场景 | 控制措施 | 代码落点 |
|---|---|---|---|
| **S**poofing 仿冒 | 伪造支付回调、冒充商户、盗用令牌 | 平台证书验签（按 `Wechatpay-Serial` 精确匹配）+ JWT HS256 签名校验 + 时间戳窗口 | `WechatNotifyVerifier`、`JwtAuthenticationFilter`、`JwtTokenIssuer` |
| **T**ampering 篡改 | 改前端金额、直接改库改单、对账"改账对平" | 金额服务端重算（不接受前端传"元"）+ 状态机唯一入口 + 审计哈希链 + 差异处理只允许"补录/冻结"不允许改金额 | `Money.ofAmount`、`OrderStateMachine`、`AuditHasher`、`ReconcileApplicationService.allowedActions` |
| **R**epudiation 抵赖 | 员工否认发起过退款、否认改过费率 | 不可静默改写的审计（`INSERT`-only + 哈希链 + 每日校验）+ 退款发起/复核双权限点 + before/after | `AuditService`、`audit_log`、`refund:create` vs `refund:approve` |
| **I**nformation 泄露 | 手机号/openid 外泄、密钥被 dump、导出失控 | 字段级 AES-GCM（`payer_open_id_cipher`、`contact_phone_cipher`）+ 展示脱敏 + 导出需 `data:export` 权限 + 日志不含敏感字段 | `EnvelopeCipher`、`OrderView.maskOpenId`、`ReportController.export` |
| **D**oS 拒绝服务 | 回调风暴、撞库、超大报文 | IP 令牌桶（三层阈值）+ 请求体 256KB/回调 64KB 上限 + 回调立即 200 + 有界批处理任务 | `RateLimitFilter`、`RequestSizeLimitFilter`、`TokenBucketRateLimiter` |
| **E**levation 提权 | 门店店长看到全公司数据、篡改 URL 里的 `merchantId`、未绑 MFA 的管理员越权操作 | 数据范围由**服务端会话**推导（JWT `ds` 声明），前端传的 `merchantId` 只作缩窄；详情接口做对象级鉴权；越权统一 `70002` 不泄露归属；未绑 MFA 的强制角色被闸门挡在业务接口之外 | `DataScope`、`PermissionInterceptor`、`WxmcPrincipal`、`MfaGateFilter` |

---

## 2. 身份认证

| 项 | 要求 | 实现 | 状态 |
|---|---|---|---|
| 口令存储 | Argon2id（64MiB / 3 轮 / 并行 4），历史 bcrypt(12) 兼容校验 | `PasswordHashers` | ✅ |
| 口令策略 | 长度 ≥12（上限 128 防 Argon2 DoS）、≥3 类字符、禁含用户名、禁弱口令表、禁重复/连续序列；**不做 90 天强制轮换**（NIST SP 800-63B） | `PasswordPolicy` | ✅ |
| 登录锁定 | 同账号 5 次失败锁 15 分钟；同 IP 20 次/小时 | `AuthApplicationService` + `LoginAttemptStore` | ✅ `RedisLoginAttemptStore` / `InMemoryLoginAttemptStore` |
| 二次验证 | 管理员/财务强制 TOTP（RFC 6238） | `Rfc6238TotpVerifier` + **`MfaGateFilter`（已注册进 Security 链，位于 `JwtAuthenticationFilter` 之后）** | ✅ 未绑定 MFA 的 `SUPER_ADMIN`/`FINANCE` 只能访问 `/api/v1/auth/**`，其它业务接口返回 403 + `10008`；冒烟测试 `ApplicationSmokeTest.adminWithoutMfaIsGated` 守护 |
| 会话 | 访问令牌 15 分钟；刷新令牌 7 天，一次性使用 + 轮换，复用即撤销全家族 | `AuthApplicationService.refresh` + `JdbcSessionRepository` | ✅ |
| 并发会话 | 同账号最多 3 个，超出踢最早 | `enforceConcurrentSessionLimit` | ✅ |
| 首次登录改密 | 首启创建的管理员 `must_change_password=1` | `AdminBootstrapRunner`、`/auth/me` 返回 `mustChangePassword` | ✅ |
| 服务间 | 开放 API 用 AppID + AppSecret（HMAC），Secret 可轮换且有双活期 | — | ⬜ P1 规划（`AuditContext.api(...)` 已预留） |

### 2.1 令牌里到底放了什么

`JwtTokenIssuer` 只放"做出授权判断所需的最小集合"：`uid`、`roles`、`perms`、`ds`（数据范围）、`mfa`、`typ`、`jti`。

- 密钥必须来自 `WXMC_JWT_SECRET` 且 ≥32 字节，**缺失直接启动失败**（不提供默认值，防止线上误用默认密钥）。
- `typ` 区分 `access` 与 `mfa` 两类令牌，`parse()` 会拒绝类型不符的令牌（拿 MFA 挑战令牌当访问令牌用会被拒）。
- 数据范围编码为 `{"t":"ALL|MERCHANT|STORE","m":[...],"s":[...]}`；
  `MERCHANT` 且 `m` 为空会被解码成 `DataScope.none()`（**一个都看不到**），而不是"看到全部"。

### 2.2 小程序端令牌是另一套（互不通用）

`MpTokenIssuer`（`MpSessionTokenPort`）用**同一把 HS256 密钥**签发，但用独立的 `typ` 声明与 **2 小时**短有效期，
只代表"某个 appid 下的某个用户"；管理端 `JwtAuthenticationFilter` 与管理端令牌解析都不接受它，
反之小程序拦截器也不接受管理端令牌。两套令牌的路径也严格不重叠：
管理端 `/api/v1/**`（`PermissionInterceptor`，排除 `public`），小程序 `/api/v1/public/orders*`（`MpAuthInterceptor`）。

---

## 3. 密钥与证书管理（本项目最容易出事的地方）

### 3.1 密钥分级

| 等级 | 对象 | 存储 | 轮换周期 |
|---|---|---|---|
| L4 | APIv3 密钥（32 字符，回调解密用） | 信封加密 | 按需，变更需新旧并存 24h |
| L4 | 商户 API 私钥（PEM） | 信封加密，DB 存密文（`merchant_cert.private_key_cipher`） | 365 天 |
| L3 | 平台证书（公钥） | 明文，仅用于验签 | 随微信自动拉取，新旧并存 |
| L3 | 开放 API AppSecret | 信封加密 | 180 天 |
| L2 | 数据加密 DEK | 每次加密随机生成，被 KEK 包裹（`wrapped_dek`） | 用完即弃 |
| L4 | KEK（主密钥） | **只在环境变量 / KMS**，代码与配置文件里永不出现 | 按需，多版本并存 |

### 3.2 信封加密与 KEK 轮换

实现在 [`EnvelopeCipher`](../server/pay-adapter-persistence/src/main/java/io/github/wxmc/adapter/persistence/crypto/EnvelopeCipher.java)：

```
明文 ──AES-256-GCM(随机 DEK, 随机 12B IV 前置拼接)──▶ cipherText
DEK  ──AES-256-GCM(KEK)──▶ wrappedDek     + kekId + keyVersion + algorithm
落库：cipherText, wrapped_dek, kek_id, key_version, algorithm（"AES-256-GCM"）
```

四条硬约束（都有代码保证）：

1. **IV 每次随机且前置拼接**：调用方没有机会复用 IV。GCM 的 IV 复用会直接暴露明文相等关系——对 openid 这种低熵数据几乎是灾难。
2. **明文用后清零**：`Arrays.fill(dekBytes, 0)`、`Arrays.fill(plain, 0)`，降低 heap dump 捞走明文的概率。
3. **失败即停**：KEK 缺失/长度不对时构造直接抛 `IllegalStateException`，让应用**启动失败**。
   "带着不可用的密钥体系跑起来"比"起不来"危险得多。
4. **解密失败收敛到同一错误码**（`20006 SECRET_DECRYPT_FAILED`），不区分"密钥版本不匹配/密文被篡改/截断"，避免变成解密预言机。

**轮换流程**（多版本并存）：

```bash
# 1. 旧 KEK 改名保留（否则历史密文永久不可解）
export WXMC_KEK_ID_1="<旧 KEK base64>"
# 2. 新 KEK 作为当前版本
export WXMC_KEK_VERSION=2
export WXMC_KEK_BASE64="$(openssl rand -base64 32)"
# 3. 重启后：新数据用 v2 加密，旧数据仍能用 v1 解开
# 4. 待所有历史密文重新加密（或自然过期）后，才能移除 WXMC_KEK_ID_1
```

> **KEK 刻意不走 Spring 配置**：`EnvelopeCipher` 直接读环境变量
> `WXMC_KEK_BASE64`（必填）、`WXMC_KEK_VERSION`、`WXMC_KEK_ID_<版本号>`（探测 1~16 版），
> `application.yml` 里已不再保留任何 `wxmc.crypto.*` 键——主密钥只有一条进入路径，减少它出现在配置文件/日志里的机会。
> 变量清单见 [部署手册](deployment.md#3-环境变量全表)。

### 3.3 商户证书轮换（新旧并存 24 小时）

实现在 [`CertApplicationService`](../server/pay-application/src/main/java/io/github/wxmc/application/service/CertApplicationService.java)：

```
导入新证书 → 旧证书 beginRotation()（状态 ACTIVE → ROTATING）
           → 新证书 status=ACTIVE 插入
           → 定时任务（wxmc.jobs.certificate-cron，默认每小时 :15）把 ROTATING 且超过 24h 的退役
```

- **不变式**：同一商户同一时刻只有一张 `ACTIVE` 证书用于签名；旧证书保留 `ROTATING` 24 小时，
  用于验签存量报文。少了这个并存期，某个凌晨会突然全量回调验签失败。
- 证书到期提醒：`MerchantCert.expiryAlertLevel()` 返回分级（见 `GET /api/v1/system/health` 的 `certAlerts`）。
- 吊销：`POST /api/v1/certs/{certId}/revoke`（需 `cert:manage`，`reason` 必填，写审计 `CERT_REVOKE`）。
- 私钥**永不返回**：`CertView` 只有 `serialNo` / `status` / `notBefore` / `notAfter`，没有私钥字段。

### 3.4 平台证书轮换（不做的后果：某天全站回调验签失败）

实现在 [`PlatformCertManager`](../server/pay-adapter-wechat/src/main/java/io/github/wxmc/adapter/wechat/cert/PlatformCertManager.java)：

| 规则 | 行为 |
|---|---|
| 按商户缓存 | `serial_no → 证书` 的不可变快照，`volatile` 整体替换（读无锁、写互斥） |
| 新旧并存 | 合并时保留"旧快照里未过期"的证书，即便本次接口只返回新证书，存量重试的旧回调依然验得过 |
| 精确命中 | 只按请求头 `Wechatpay-Serial` 匹配，不做"猜" |
| 未命中强刷一次 | 应对"微信刚换证、每日刷新还没跑"的窗口 |
| **刷新节流 30s** | 只在**失败后**退避；否则伪造随机序列号的回调会把微信证书接口变成放大攻击面 |
| 告警钩子 | 临期/已过期回调 `PlatformCertExpiryListener`（告警通道故障不影响验签主链路） |

> **实现方式（诚实说明）**：平台证书是**进程内存缓存**（`PlatformCertManager`），
> `platform_cert` 表已建但**未被读写**——刻意的取舍：不做持久化，避免出现"库里的证书与实际用于验签的证书不一致"
> 这种最难排查的状态。三条刷新路径都已就位：
> ① **每日 03:30 全量刷新**（`ScheduledJobs.refreshPlatformCertificates` ← `wxmc.wechat.pay.platform-cert-refresh-cron`）；
> ② **未命中强刷**（带 30s 节流）；③ **手动强刷**（`POST /api/v1/platform-certs/refresh`）。
> 代价：重启后缓存为空，第一波回调会走一次惰性强刷（不影响正确性，只影响延迟）。

---

## 4. 传输安全

| 项 | 要求 | 现状 |
|---|---|---|
| TLS | 1.2 起，禁 1.0/1.1，禁弱套件（RC4/3DES/SHA-1） | ⚠️ 由 Nginx 配置负责（`deploy/nginx.conf` **待补**） |
| HSTS | `max-age=31536000; includeSubDomains` | ✅ `SecurityConfiguration` |
| 调微信必须校验证书链 | 禁 `trustAllCerts` | ✅ `JdkWechatHttpClient` 用 JDK HttpClient 默认信任链；代码中无 `trustAll` |
| 管理后台与回调网关不同域名 | 回调域名可独立封禁 | ⚠️ 部署约定（`wxmc.wechat.notify-url-template` 默认 `notify.example.com`），需你在 Nginx 落实 |
| 证书链完整 | 缺中间证书会让部分安卓机握手失败 | ⚠️ 部署检查项 |
| 内网 mTLS | P2 | ⬜ |

---

## 5. 数据安全

| 级别 | 内容 | 存储 | 展示 | 导出 |
|---|---|---|---|---|
| L1 公开 | 商户名、门店名 | 明文 | 明文 | 自由 |
| L2 内部 | 订单号、金额 | 明文 | 明文 | 需登录 |
| L3 敏感 | 手机号、openid、地址 | 字段级 AES-GCM（`contact_phone_cipher`、`payer_open_id_cipher`） | 脱敏（openid 前 6 后 4；手机号 `138****8888`） | 需 `data:export` 权限 |
| L4 极敏感 | 密钥、证书私钥、APIv3 密钥 | 信封加密 | **永不展示**（`CertView` 无私钥字段） | 禁止 |

- **导出管控**：`GET /api/v1/reports/daily/export` 需要 `data:export`；审计记录 `DATA_EXPORT`；
  CSV 输出防公式注入（`=`/`+`/`-`/`@` 前置 `'`，见 `ReconcileController.escape`）+ BOM + 单元格转义。
  > ⚠️ 企划书 11.5 要求的"超 1000 行需审批、文件带水印与 2h 过期链接"**尚未实现**（当前是同步流式下载）。
- **备份加密**：AES-256、密钥与备份分离（**部署侧责任**，见 [部署手册](deployment.md#5-备份与恢复)）。
- **留存**：交易与账务数据 ≥ 5 年（会计档案）；用户注销删除可识别信息，但账务记录依法保留。
- **测试数据**：生产数据脱敏后方可用于测试，禁止直接拷库。

---

## 6. 应用安全（OWASP Top 10 对照）

| 风险 | 本项目场景 | 措施 | 落点 |
|---|---|---|---|
| A01 越权 | 改 URL 里的 `orderId`/`outTradeNo` 看别家订单；前端传 `merchantId` 决定范围 | 数据范围一律由会话推导；详情接口 `scope.requireMerchantAccess()`；越权统一 `70002` | `DataScope`、各 Controller 的 `CurrentUser.dataScope()` |
| A02 加密失效 | 密钥硬编码、明文存手机号 | 信封加密 + 变量只来自环境 + CI gitleaks | 第 3 节 |
| A03 注入 | 报表自定义查询拼 SQL | 全参数化（`SqlWhere` 只拼"列名+命名参数"）；排序/筛选字段走白名单，**绝不接受请求字符串拼列名** | `AbstractJdbcRepository`、`SqlWhere` |
| A04 不安全设计 | 前端传金额、状态可任意改 | 金额服务端以"分"重算并夹限（`Money.ofAmount`，≤100 万元）；状态只能经 `OrderStateMachine` | `Money`、`OrderStateMachine` |
| A05 配置错误 | 默认管理员密码、生产开 debug、错误页泄露堆栈 | 首启**必须**显式设 `WXMC_ADMIN_INITIAL_PASSWORD`（否则拒绝启动），并强制首登改密；`server.error.include-stacktrace: never`；统一异常只返回错误码 | `AdminBootstrapRunner`、`application.yml`、`GlobalExceptionHandler` |
| A06 组件漏洞 | 老旧 fastjson/log4j | 依赖锁版本（`pom.xml` 全部显式版本，禁 `LATEST`）；Trivy CI + nightly 全量扫描；Dependabot 每周 | `.github/workflows/ci.yml` |
| A07 认证失效 | JWT 无签名校验、令牌永不过期 | 强制 `verifyWith(key)` + `typ` 校验 + 15 分钟 TTL；令牌类型混用被拒 | `JwtTokenIssuer.parse` |
| A08 数据完整性 | 反序列化 gadget、依赖投毒 | 无反序列化入口（不接收 Java 序列化流）；`spring.jackson.deserialization.fail-on-unknown-properties: false` 但不做多态类型；锁版本 + 校验和 | `application.yml`、`pom.xml` |
| A09 日志不足 | 出事查不到 | `trace_id` 全链路（MDC + 响应头 + 日志 pattern）；必审事件枚举（`AuditAction` 29 项） | `TraceIdFilter`、`AuditAction` |
| A10 SSRF | Webhook 地址填 `127.0.0.1` 探测内网 | **出站白名单/内网禁访尚未实现**（通知中心是 P1）；当前唯一出站目标是固定的微信域名（`WechatPaySettings` 强制 `https://`） | ⬜ P1 实现通知中心时必须加 |

---

## 7. 接口安全

| 机制 | 实现 |
|---|---|
| 认证 | JWT `Authorization: Bearer <token>`；`/auth/login`、`/auth/mfa/verify`、`/auth/refresh` 放行 |
| 授权 | `@RequirePermission(Permission.X)` + `PermissionInterceptor`（拦截 `/api/**`）；默认拒绝（`anyRequest().authenticated()`） |
| 限流 | 三层令牌桶（IP 级）：常规 `100/s`（burst 200，可配 `wxmc.security.ip-rate-limit-*`）；登录 `5/s`（burst 10）；回调 `200/s`（burst 400）。超限 `429` + `Retry-After: 1` + `X-RateLimit-Remaining`。**IP 口径**：`wxmc.security.trust-forwarded-headers` 默认 `false` → 取 `remoteAddr`；只有前置代理确实覆写 `X-Forwarded-For` 时才设 `true`（启动时 `ProxyTrustInitializer` 打印当前取值） |
| 防重放 | 回调侧：`Wechatpay-Timestamp` ±5 分钟窗口（`notifyTimestampTolerance`），超窗拒收 |
| 幂等 | `Idempotency-Key`（写方法、非 `/api/v1/auth/**`）；同 key 同指纹重放首次响应，处理中 `409`，指纹不同 `409`；失败不缓存 |
| 参数校验 | Bean Validation（`@NotBlank`/`@Min`/`@Max`/`@NotNull`）；单笔金额上限 100 万元 |
| 报文限制 | 请求体 ≤256KB（`/api/*`），回调 ≤64KB（`/notify/*`），超限 `413` |
| 错误响应 | `{code,message,data:null,trace_id}`；`message` 永不含堆栈/SQL/类名/内部路径 |

---

## 8. 回调安全（7 步，顺序固定）

回调是系统最暴露的入口（公网、无认证、高频）。实现分两层：
**接收端**（`CallbackApplicationService.ingest`）只做 1~7 步；**业务处理**异步（`NotifyProcessingService`）。

| 步 | 动作 | 代码 | 失败行为 |
|---|---|---|---|
| 1 | **报文 ≤64KB** | `RawNotify.withinSizeLimit()`（`MAX_BODY_BYTES = 64*1024`）、`RequestSizeLimitFilter` | 拒收，非 200 |
| 2 | **验签**：用 `Wechatpay-Serial` 匹配平台证书，验 `Wechatpay-Signature` | `WechatNotifyVerifier.parse` → `WechatPaySigner.verify` | 签名不符 → `401` + 写 `notify_log`（`signature_valid=0`）；**平台证书不可用 → `503`**（让微信退避重试） |
| 3 | **时间戳校验** ±5 分钟 | `requireFreshTimestamp` | 拒收 |
| 4 | **解密** `AEAD_AES_256_GCM`，校验 `associated_data`/`nonce`/tag | `AeadAesCipher`（SDK 实现，单测用 `javax.crypto` 交叉验证） | 拒收（错误码统一） |
| 5 | **幂等**：`event_type:业务单号:通知id` 唯一键 | `notify_log.uk_notify_dedup` + `insertIfAbsent` | 唯一键冲突 → 200「重复通知，已忽略」 |
| 6 | **落库**：密文报文 + 解密明文 + 验签结果 + 耗时 | `NotifyLogRepository` | 入库失败 → 非 200（让微信重试） |
| 7 | **返回 200 `{"code":"SUCCESS"}`**，业务异步处理 | `CallbackAck.ok()` + `EventQueue.publish` | 入队失败**不影响应答**：日志还在，pending 扫描任务会补投 |

**关键纪律**：接收链路**绝不查库、不改单、不发通知**。企划书 12.1 要求"回调落库返回 P99 ≤ 50ms"，
一旦在这里查业务库，回调风暴会顺着线程池把整个应用拖垮。

**注意**：不要依赖 IP 白名单作为唯一防线（微信出口 IP 会变、也可被代理）——**验签才是准绳**，IP 白名单只能作粗筛。
本项目的回调限流是"宽"的（200/s），因为把正常重试挡掉反而会导致丢单。

---

## 9. 前端安全

| 项 | 实现 | 位置 |
|---|---|---|
| 访问令牌存储 | 只存内存（Pinia + `api/http.ts` 模块作用域），**不写 localStorage** | `web/src/api/http.ts` |
| 刷新令牌存储 | 默认 `sessionStorage`（可用 `VITE_REFRESH_TOKEN_STORAGE=memory` 改为纯内存），**推荐后端改 HttpOnly Cookie** | `web/src/stores/auth.ts` |
| 401 处理 | 单飞刷新 + 等待队列，并发 401 只发一次 `/auth/refresh`；失败即清会话跳登录 | `web/src/api/http.ts` |
| CSP | 生产构建注入 `script-src 'self'`、`frame-ancestors 'none'`（开发模式不注入，避免挡 HMR） | `web/vite.config.ts` |
| 服务端安全头 | `X-Frame-Options: DENY`、HSTS、`Referrer-Policy: strict-origin-when-cross-origin`、CSP `default-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'` | `SecurityConfiguration` |
| XSS | 全站不用 `v-html`/`innerHTML`，后端文本走模板插值转义 | `web/src/views/**` |
| 前端不做安全判断 | 金额校验、权限校验只用于体验，权威判定在后端 | `web/README.md`「安全设计」 |
| 导出 | CSV 加 BOM + 单元格转义 + 公式注入防护 | `web/src/utils/download.ts`、后端 `escape()` |
| CORS | 默认**不开放任何跨域来源**（`allowedOrigins` 为空 → `setAllowedOrigins(List.of())`）；需要跨域时显式白名单，且 `allowCredentials=false` | `SecurityConfiguration` |

---

## 10. 业务风控（资金侧）

规则实现在 [`RiskControlService`](../server/pay-application/src/main/java/io/github/wxmc/application/support/RiskControlService.java)，
阈值是 `public static final` 常量（可审计：资金出事时第一件事就是回答"当时的阈值是多少"）。

| 规则码 | 规则 | 动作 | 代码常量 |
|---|---|---|---|
| `R_REFUND_FREQ` | 同一订单 24h 内退款 ≥ 3 次 | **拦截**（`40004 REFUND_NEEDS_APPROVAL`） | `MAX_REFUNDS_PER_ORDER_PER_DAY = 3` |
| `R_OPERATOR_HOURLY_LIMIT` | 同一操作人 1h 内退款总额 + 本次 > 5 万元 | **拦截** | `OPERATOR_HOURLY_LIMIT_CENTS = 5_000_000` |
| `R_LARGE_REFUND` | 单笔退款 ≥ 5000 元 | **转双人复核**（只落单不提交渠道） | `APPROVAL_THRESHOLD_CENTS = 500_000` |
| `R_AFTER_HOURS` | 22:00–08:00（`Asia/Shanghai`）且单笔 ≥ 1000 元 | **转双人复核** | `AFTER_HOURS_APPROVAL_CENTS = 100_000` |

- 复核接口：`POST /api/v1/refunds/{outRefundNo}/approve`（需 `refund:approve`）。
  `RefundOrder.approve()` 拒绝"复核人 == 发起人"（自审），返回 `false` 时接口幂等返回当前状态。
- 拦截与放行**都写审计**（`REFUND_CREATE`，附 `rule`/`reason`）；`IGNORE` 结案必须填理由（`40001` 参数不合法）。
- 「退款到与原支付不同账户」在微信侧不存在（原路退回），故不适用。
- 阈值目前**硬编码**；P1 会迁到 `risk_rule` 表（表已建，`action` 支持 `BLOCK/REVIEW/ALERT`）。

---

## 11. 供应链安全

| 项 | 要求 | 实现 | 状态 |
|---|---|---|---|
| 依赖锁版本 | 禁 `LATEST` | `pom.xml` 全部显式版本；web 有 `pnpm-lock.yaml` | ✅ |
| 密钥泄漏扫描 | 全历史 | CI `gitleaks/gitleaks-action@v2`（`fetch-depth: 0`） | ✅ |
| 密钥文件阻断 | `.pem/.p12/.pfx/.key/.jks/.keystore` 不得入库 | CI「Forbid plaintext key material」步骤 | ✅ |
| SCA（依赖漏洞） | 每次 PR + 每日 | CI Trivy FS（`CRITICAL,HIGH`，`exit-code: 1`）+ nightly 全量（含 MEDIUM，SARIF 上传） | ✅ |
| Dependabot | 每周一（maven/npm）、每月（actions） | `.github/dependabot.yml` | ✅ |
| 构建卫生 | 构建产物不入库、shell 无 CRLF、LICENSE/SECURITY/README 必须存在 | CI `hygiene` job | ✅ |
| 镜像加固 | 非 root + 只读根 + 最小权限 | ✅ `server/Dockerfile`：多阶段 → JRE17-alpine，**UID 10001**、`read_only: true`、`cap_drop: ALL`、`no-new-privileges`、`ExitOnOutOfMemoryError`、`exec java`（PID 1 能收到信号优雅停机）；`web/Dockerfile` 同款约束 |
| 镜像 tag | 禁 `latest` | ✅ `wxmc-server:${WXMC_VERSION}` / `wxmc-web:${WXMC_VERSION}`，基础镜像全部**固定小版本**（`mysql:8.4.3`、`redis:7.4.1-alpine`、`nginx:1.27.3-alpine`、`node:20.19.0-alpine3.20`、`prom/prometheus:v2.55.1`、`grafana/grafana:11.3.0`） |
| 应用账号权限 | 审计表不可写 | ✅ `deploy/mysql/grants/01-app-grants.sql`：库级只给 `SELECT/INSERT`（+Flyway DDL），**只有 26 张表白名单有 UPDATE/DELETE**；`audit_log`/`order_state_log`/`secret_audit` 仅 INSERT+SELECT。`db-grants` 一次性作业（等 Flyway 迁移完成后）执行，**残留写权限即部署失败** |
| 镜像扫描（CVE） | 镜像必须扫描 | ⬜ 基础镜像已固定 tag，但未见 Trivy 镜像扫描进 CI（当前只扫文件系统/依赖） |
| 非 root + 只读根文件系统 | 容器运行要求 | 同上 | ⬜ |
| SBOM（CycloneDX） | 随 Release 发布 | 无 `cyclonedx-maven-plugin` | ⬜ |
| 可复现构建 + SHA256 | 产物附校验和 | 未配置 | ⬜ |

---

## 11.5 依赖安全现状（2026-12-06 扫描）

`scripts/osv-scan.py`（OSV.dev 批量查询）对运行时依赖扫描结果：

| 状态 | 数量 | 说明 |
|---|---|---|
| CRITICAL/HIGH（修复前） | 19 | bcprov 1.78.1 / tomcat 10.1.55 / netty 4.1.135 / jackson 2.21.4 / spring-webmvc 6.2.19 |
| CRITICAL/HIGH（当前） | **2** | 均为 `spring-webmvc 6.2.19` |
| MEDIUM | 若干 | 主要为 jackson / log4j-api / okio 的低危项，随依赖升级消化 |

残余 2 条的处置说明（诚实记录）：

- `GHSA-j9f9-w8pj-32f8`（SSE 流在片段渲染时的数据错乱）与 `GHSA-pc63-qcmh-9cmg`（`XsltView` 路径限制缺陷）
  **Spring Framework 6.2.x 分支没有修复版本**，修复只存在于 7.0.9+（对应 Spring Boot 4）。
- 本项目不使用 WebFlux / SSE 片段渲染，也不配置 `XsltView`（无 XSLT 视图），两条路径均不可达；
  因此选择留在 Spring Boot 3 线（企划书技术选型），并在此显式记录风险与复评条件。
- 复评条件：Spring 6.2.x 发布包含该修复的补丁版本，或项目决定升级到 Boot 4/Spring 7。

## 12. 安全测试与漏洞响应 SLA

| 类型 | 频次 | 工具 | 状态 |
|---|---|---|---|
| SAST | 每次 PR | Checkstyle（`mvn verify` 已集成）+ SpotBugs（`mvn -Pdeep-audit verify`，nightly） | ✅ |
| 依赖扫描 | 每日 | Trivy + Dependabot | ✅ |
| DAST | 每版本 | ZAP | ⬜ 未接入 |
| 渗透测试 | 上线前 1 次，之后每年 | 人工 | ⬜ 未执行 |
| 越权专项 | 每版本 | 用例矩阵 | ⚠️ 单测覆盖了 `DataScope` 语义，**矩阵未整理成文档** |
| 密钥明文入库检查 | 每次 PR | CI 密钥扫描 + 人工审计 | ✅ |

**响应 SLA**（详见 [`SECURITY.md`](../SECURITY.md)）：

| 级别 | 判定 | 修复时限 |
|---|---|---|
| P0 | 可致资金损失 / 密钥泄露 / 全站不可用 | **24 小时** |
| P1 | 认证绕过、越权、回调伪造可行性 | **72 小时** |
| P2 | 信息泄露（有限范围）、DoS 可行性 | **7 天** |
| P3 | 低危、加固建议 | **30 天** |

---

## 13. 已知限制（诚实清单）

以下是**当前实现确实没有做到**的事。写在这里不是自贬，是让你在对外暴露之前知道风险边界。

### 13.1 会话与令牌

1. **刷新令牌在响应体里返回，而不是 HttpOnly + Secure + SameSite Cookie**。
   `TokenPair(accessToken, refreshToken, expiresInSeconds)` 走 JSON。缓解措施（已落地）：
   - 访问令牌**只在内存**（Pinia + `api/http.ts` 模块作用域），不写 localStorage；
   - 刷新令牌默认只进 `sessionStorage`（关闭标签页即失效；`VITE_REFRESH_TOKEN_STORAGE=memory` 可完全内存化）；
   - CSP 由**后端**（`SecurityConfiguration`：`default-src 'self'; script-src 'self'; object-src 'none'; frame-ancestors 'none'`）
     与**前端构建**（`vite.config.ts` 生产注入 `script-src 'self'`）双重注入；全站不用 `v-html`。
   **仍未消除的风险**：任何 XSS 都能读到刷新令牌。彻底修法是改 Cookie 承载 + CSRF 双校验——**尚未实施**。
2. **JWT 密钥无 `kid` 与轮换机制**：轮换 `WXMC_JWT_SECRET` 会让所有在线会话（含小程序 2h 令牌）立即失效。
3. **小程序令牌与管理端令牌共用同一把 HS256 密钥**：靠 `typ` 声明隔离。若某处漏掉 `typ` 校验，两类令牌就会互通
   ——评审时请把 `typ` 校验当成资金路径同等对待。
4. **无异地登录/新设备告警**：企划书 11.2 的"新 IP/新设备 → 邮件 + 企业微信告警"未实现（依赖通知中心 P1）。

### 13.2 平台证书仅内存缓存

`PlatformCertManager` 把 `serial_no → 证书` 存在进程内存，`platform_cert` 表**未被读写**（刻意的取舍：避免
"库里的证书与实际用于验签的证书不一致"）。三条刷新路径都已就位（每日 03:30 全量 / 未命中强刷含 30s 节流 / 手动强刷），
**代价仅是重启后第一波回调走一次惰性强刷**。若需要"重启即热"可以后续接上 `platform_cert` 表。

### 13.3 回调与出站

- **回调失败已按语义分级**：验签不符/时间戳超窗/解密失败/报文超限 → **401**；
  我方平台证书或商户证书/APIv3 密钥不可用 → **503**（让微信退避重试，而不是误判成"签名错"）。
  `CallbackAck` 带 `httpStatus` 字段，Controller 按它回写。
- **出站 SSRF 防护仍只覆盖"固定目标"**：当前唯一出站目标是硬编码微信域名（`WechatPaySettings` 强制 `https://`，
  `JdkWechatHttpClient` 不跟随重定向）；P1 上线通知中心（自定义 Webhook URL）时**必须**补内网/回环/元数据地址黑名单 + DNS 重绑定防护。

### 13.4 网络与部署

- **`X-Forwarded-For` 默认不信任**（`wxmc.security.trust-forwarded-headers=false` → 取 `remoteAddr`）。
  若你在 Nginx 后面部署，**要么**显式设该开关为 `true` 并确保 Nginx 用 `proxy_set_header X-Forwarded-For $remote_addr;`
  **覆盖**（而不是追加），**要么**保持 `false` 并接受"所有流量共用一个 IP 桶"（限流粒度变粗，但不可被伪造）。
  启动日志 `ProxyTrustInitializer` 会说明当前取值。
- CORS 默认关闭（同源部署）；非必要不要开。
- **部署物已交付**（`deploy/` 13 个文件：compose、nginx、MySQL 初始化与最小权限、Prometheus 告警、Grafana 看板、Redis 配置）：
  TLS 1.2+、HSTS、CSP、XFO、三档 `limit_req`、`/notify/` 独立 server 块（仅 POST + 64KB）、`/actuator` 公网 404 都已写进 `nginx.conf`。
  但**未经真机验证**（开发机无 Docker），验证清单见 [部署手册 1.7](deployment.md#17-部署验证清单当前状态待部署环境验证)。
- 首次部署的证书是**自签**（`deploy.sh` 生成），生产必须替换为正式证书。

### 13.5 数据与导出

- 「导出超 1000 行需审批 + 水印 + 2h 过期链接」未实现（当前是带 `data:export` 权限的同步 CSV 下载）。
- 「审计表按月归档到对象存储 + WORM」未实现。
- 「数据库账号无 `UPDATE`/`DELETE` 权限」需在 DB 初始化脚本里授予（`deploy/mysql-init.sql` **待补**）；
  代码侧只保证不写这类语句。
- `contact_phone_cipher` 有密文列，但**领域层没有对应字段**、Web 也未接入（当前不采集手机号）。

### 13.6 功能边界（不是缺陷但要知道）

- **支付方式只支持 JSAPI / NATIVE**：H5、APP、付款码、分账、微信支付公钥模式均未实现
  （传 `H5`/`APP` 会得到 `UNSUPPORTED_PAY_METHOD`）。
- ~~`/api/v1/public/stores` 按商户维度返回~~ —— 已修复（门店模块落地）。
- **数据范围为 STORE 的账号无法调用 `/api/v1/stores?merchantId=`**（`DataScope.allowsMerchant` 在 STORE 维度下比较的是 storeIds，属 fail-closed）；
  若产品上要支持"店长自助看本店"，需要新增"门店→商户"归属判定，当前按设计不支持。
- **契约瑕疵**：`DailyRow.merchantId` 是 `string`（其它视图是 number）；`GET /merchants` 返回数组且 `limit ≤ 100`（无分页/总数）；
  `GET /users` 只有 `limit/offset`（无 `keyword`/`status` 过滤）；角色只能新建、**无编辑接口**。
- **无 E2E / 真机 / 压测 / 渗透测试 / 演示环境**；README 三张图仍是占位图。

### 13.7 合规类

- 等保 2.0 二级基线自查表、个人信息保护影响评估（PIA）文档**未整理**。
- 渗透测试、DAST、真机支付联调**均未执行**。

## 14. 上线前安全自查（最少要过这些）

- [ ] `WXMC_JWT_SECRET`、`WXMC_KEK_BASE64`、`WXMC_ADMIN_INITIAL_PASSWORD` 均为随机生成且只存在环境变量里
- [ ] 管理员与财务已绑定 MFA（闸门已生效：未绑定时业务接口返回 403 + `10008`，属预期）
- [ ] 刷新令牌已迁移到 HttpOnly Cookie（**或**明确接受 XSS 风险，并保持"访问令牌只在内存"不变）
- [ ] 代理侧 `X-Forwarded-For` 用 `$remote_addr` **覆盖**，并把 `WXMC_TRUST_FORWARDED_HEADERS=true` 摆在正确的位置
      （没有代理就保持 `false`）；TLS 1.2+、HSTS、安全响应头由 Nginx 落实
- [ ] 数据库账号权限：业务账号无 `DROP`；审计表账号仅 `INSERT`/`SELECT`
- [ ] 回调域名独立、可封禁，且证书链完整（安卓真机验证）
- [ ] `git log` 与 `git ls-files` 中无任何密钥/证书文件（CI 已扫，再人工扫一遍历史）
- [ ] 备份加密 + 异地一份 + 恢复演练成功一次
- [ ] 日志抽检：无完整手机号、无密钥、无完整报文敏感字段
