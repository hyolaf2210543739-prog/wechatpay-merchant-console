# 架构与设计决策

> 这份文档回答什么问题：代码为什么这样分层、依赖方向为什么是单向的、新增一个支付渠道要动哪里、以及为什么坚决不用 K8s。

---

## 1. 一句话架构

**六边形（端口-适配器）分层 + 单进程可部署**：领域层零外部依赖、应用层只声明端口、
适配器负责与 MySQL / Redis / 微信 / HTTP 打交道、`pay-bootstrap` 只做装配与调度。

```
                    ┌──────────────────────────────────────┐
   外部世界  ──────▶ │  adapter-web      REST /api/v1/**    │
   (HTTP)           │                   /notify/wechat/** │
                    └───────────────┬──────────────────────┘
                                    │ 依赖 application 的用例
                    ┌───────────────▼──────────────────────┐
                    │  application      用例编排 + 端口定义  │
                    │  service/  port/  support/  dto/      │
                    └───────────────┬──────────────────────┘
                                    │ 只依赖 domain
                    ┌───────────────▼──────────────────────┐
                    │  domain  聚合根 / 值对象 / 状态机 /    │
                    │          对账引擎 / 审计哈希链         │
                    │  （零第三方依赖，纯 Java）             │
                    └──────────────────────────────────────┘
                                    ▲
       ┌────────────────────────────┴───────────────────────────┐
       │  adapter-persistence (JDBC)   adapter-wechat (APIv3)   │
       │  实现 application 声明的端口                            │
       └────────────────────────────────────────────────────────┘
                                    ▲
                    ┌───────────────┴──────────────────────┐
                    │  bootstrap  装配 / 定时任务 / 指标 /   │
                    │             健康检查 / 优雅停机        │
                    └──────────────────────────────────────┘
```

依赖方向**只有一条**：`adapter → application → domain`。反向依赖在评审时应直接拒绝（PR 检查清单有这一项）。

---

## 2. 模块与职责

Maven 六模块，见 [`server/pom.xml`](../server/pom.xml)：

| 模块 | 职责 | 关键约束 | 依赖 |
|---|---|---|---|
| `pay-domain` | 聚合根、值对象、状态机、对账引擎、错误码、审计哈希链 | **不引入任何第三方依赖**（连 Jackson 都没有）；金额、状态迁移、对账分类可毫秒级纯单测 | 无 |
| `pay-application` | 用例编排（下单/退款/对账/报表/认证）、端口定义、风控与单号生成 | 只依赖 `pay-domain` + `spring-tx`/`spring-context` + `slf4j` + `jackson-databind`（仅用于事件载荷/审计字段编解码，不序列化领域模型） | `pay-domain` |
| `pay-adapter-persistence` | JDBC 仓储实现、Flyway 迁移、信封加密、游标编解码 | 所有 SQL 参数化；审计表仅 `INSERT`/`SELECT` | `pay-application` |
| `pay-adapter-wechat` | APIv3 签名/验签、平台证书缓存、回调解密、账单解析、access_token 中控 | 只通过 `PayChannel`/`ChannelRegistry` 等端口对外；错误必须带 `retryable` | `pay-application` |
| `pay-adapter-web` | REST API、回调网关、JWT/MFA、RBAC 拦截、限流、幂等、异常映射 | 统一响应体 `{code,message,data,trace_id}`；错误不泄露堆栈 | `pay-application` |
| `pay-bootstrap` | 可执行装配、定时任务、Actuator/Prometheus、首次启动初始化 | 唯一有 `main` 的模块（`WxmcApplication`） | 三个 adapter |

### 2.1 为什么应用层不用 `@Service` 注解

`pay-application` 里的 `AuthApplicationService`、`OrderApplicationService` 等**都是普通类**，
由 [`CoreBeansConfiguration`](../server/pay-bootstrap/src/main/java/io/github/wxmc/bootstrap/config/CoreBeansConfiguration.java) 显式 `new` 出来装配。

代价是要多写一遍装配代码；收益有两条：
1. 应用层不被迫依赖 `spring-context` 的注解语义，用例可以在单测里直接 `new` 出来跑；
2. **架构边界看得见**——想塞一个 Spring 注解进来，就得先改 `pom.xml`，评审时一眼能发现。

---

## 3. 六边形边界：端口清单

端口定义在 [`server/pay-application/src/main/java/io/github/wxmc/application/port/`](../server/pay-application/src/main/java/io/github/wxmc/application/port/)，
实现分布在各适配器。基础设施类端口都做了 **Redis / 进程内双实现**（`wxmc.redis.enabled` 切换）：
Redis 版内部持有进程内兜底实例，Redis 不可用时**自动退化**而不是让功能不可用
（见 `RedisInfraConfiguration` 的注释：开关打开 ≠ 强依赖 Redis）。

| 端口 | 用途 | 实现 | 状态 |
|---|---|---|---|
| `PaymentOrderRepository` | 支付单仓储 | `JdbcPaymentOrderRepository` | ✅ |
| `RefundOrderRepository` | 退款单仓储 | `JdbcRefundOrderRepository` | ✅ |
| `MerchantRepository` | 商户仓储 | `JdbcMerchantRepository` | ✅ |
| `MerchantCertRepository` | 商户证书仓储 | `JdbcMerchantCertRepository` | ✅ |
| `MerchantSecretRepository` | APIv3 密钥 / AppSecret 仓储（信封加密） | `JdbcMerchantSecretRepository` | ✅ |
| `UserRepository` | 用户/角色仓储 | `JdbcUserRepository` | ✅ |
| `SessionRepository` | 刷新令牌家族 | `JdbcSessionRepository` | ✅ |
| `MpUserRepository` | 小程序用户（`(appid, openid)` 联合唯一） | `JdbcMpUserRepository` | ✅ |
| `AuditLogRepository` | 审计（含哈希链追加） | `JdbcAuditLogRepository` | ✅ |
| `NotifyLogRepository` | 回调留痕 | `JdbcNotifyLogRepository` | ✅ |
| `ReconcileRepository` | 对账批次/差异/staging | `JdbcReconcileRepository` | ✅ |
| `ReportDailyRepository` | 日报预聚合 | `JdbcReportDailyRepository` | ✅ |
| `SecretCipher` | 信封加密 | `EnvelopeCipher`（由 `CryptoConfiguration` 装配） | ✅ |
| `ChannelRegistry` / `PayChannel` | 支付渠道 | `WechatChannelRegistry` / `WechatPayChannel`（`WechatConfiguration` 装配） | ✅ |
| `PlatformCertPort` | 平台证书只读视图 / 强刷 | `WechatConfiguration` 内的匿名实现（数据源=进程内缓存） | ✅ |
| `MerchantCredentialProvider` | 商户凭据解封 | `WechatConfiguration` 中的 lambda（私钥 + APIv3 密钥 + AppSecret 组合） | ✅ |
| `EventQueue` | 回调异步队列 | `RedisEventQueue` / `InMemoryEventQueue` | ✅ |
| `IdempotencyStore` | 幂等记录 | `RedisIdempotencyStore` / `InMemoryIdempotencyStore` | ✅ |
| `LiveMetricsCache` | 当日指标累加器 | `RedisLiveMetricsCache` / `InMemoryLiveMetricsCache` | ✅ |
| `LoginAttemptStore` | 登录失败计数/锁定 | `RedisLoginAttemptStore` / `InMemoryLoginAttemptStore` | ✅ |
| `LockRegistry` | 分布式锁（access_token 中控） | `RedisLockRegistry` / `InMemoryLockRegistry` | ✅ |
| `BillStorage` | 账单原文件留存 | `LocalFileBillStorage`（`wxmc.bill.dir`，默认 `./data/bills`） | ✅ |
| `TokenIssuer` | 管理端访问令牌 | `JwtTokenIssuer` | ✅ |
| `MpSessionTokenPort` | 小程序登录态令牌（2h） | `MpTokenIssuer` | ✅ |
| `MiniProgramSessionPort` | `code2session` 换取 openid/unionid | `WechatMiniProgramSessionClient` | ✅ |
| `JsapiPayParamsPort` | JSAPI 支付参数签名（`paySign`） | `WechatJsapiPayParamsAdapter` | ✅ |
| `NotifyUrlProvider` | 回调地址只由服务端配置决定 | `CoreBeansConfiguration` 中的 bean（`wxmc.wechat.notify-url-template`） | ✅ |
| `PasswordHasher` / `TotpVerifier` | 口令哈希 / TOTP | `PasswordHashers`（Argon2id）/ `Rfc6238TotpVerifier` | ✅ |
| `CursorPage` | 游标分页值对象 | 应用层记录类型 | ✅ |

> 端口层已全部有实现，且 `mvn -B verify` 全绿（587 个测试）。当前真正的缺口在**验证与材料**：
> `deploy/` 与 `scripts/` 已交付但**未经真机验证**，且无压测/真机/演练 —— 见第 8 节与 [部署手册](deployment.md#8-已知缺口必须知道才能跑起来)。

---

## 4. 渠道抽象

业务层只认 [`PayChannel`](../server/pay-domain/src/main/java/io/github/wxmc/domain/channel/PayChannel.java)：

```java
interface PayChannel {
    ChannelType type();
    PrepayResult prepay(PrepayCommand command);                     // 下单
    ChannelOrderQuery query(String outTradeNo, ChannelContext ctx); // 主动查单（第三道闸）
    void close(CloseCommand command);                              // 关单
    ChannelRefundResult refund(RefundCommand command);             // 申请退款
    ChannelRefundResult queryRefund(String outRefundNo, ChannelContext ctx);
    NotifyEvent parseNotify(RawNotify raw);                        // 验签+解密+标准化
    ChannelBillFile downloadBill(BillQuery query);                 // T+1 账单
}
```

设计要点（都是踩过的坑）：

1. **状态归一**：微信的 `SUCCESS/REFUND/NOTPAY/CLOSED/REVOKED/USERPAYING/PAYERROR` 在适配层归一成
   `TradeState`，业务层只认这一套。P2 接支付宝时业务层不用动。
2. **失败必须分类**：所有失败抛 `ChannelException` 并带 `retryable`，调用方据此决定「重试 / 查单 / 转人工」。
   **禁止字符串匹配错误信息**。
3. **查询不得返回 null**：渠道无此单时返回 `TradeState.NOTPAY`（见 `WechatPayChannel.query` 的 `ORDER_NOT_EXIST` 分支）。
4. **一个实例只服务一个商户**：私钥、APIv3 密钥、平台证书缓存都是商户维度的；
   `WechatChannelRegistry` 按商户装配并缓存（TTL 默认 10 分钟），业务层拿到的是不可变、可共享的 `PayChannel`。
5. **谁决定走哪个接口**：由 `ChannelContext.partnerMode()` 决定，**不是配置开关**。
   「配置写成普通模式、服务商商户全线报错」是同类项目最常见的事故。
6. **鉴权失败自愈**：渠道返回 401/403 时清掉该商户的凭据与渠道缓存，下次请求重读新证书——商户轮换证书后不用重启。

新增渠道（P2）要做的事：实现 `PayChannel` + 写一个 `ChannelRegistry` 组合器 + 在 `ChannelType` 加枚举值。
订单、退款、对账、审计逻辑都不动——这是把 `PayChannel` 从第一天就定下来的唯一理由。

---

## 5. 为什么不用 K8s

企划书 5.1 的原话是「任何需要 K8s 的方案直接否决」。理由是目标用户与运维能力：

| 维度 | 本项目的要求 | K8s 的代价 |
|---|---|---|
| 目标用户 | 3–50 家门店的连锁、平台型小企业、软件集成商 | 通常没有专职 SRE |
| 机器规模 | **一台 4C8G 云服务器**起步 | 控制面自身就要 2C4G 起，还要 3 节点 |
| 交付形态 | `docker compose up -d` 一条命令 | 需要集群、Ingress、CNI、存储类、镜像仓库 |
| 运维技能 | 会看日志、会备份 MySQL | 要会 CRD、探针、滚动发布、HPA 调参 |
| 故障排查 | `docker logs` 一把梭 | `kubectl describe` + 事件 + 各种 YAML |

**取舍**：放弃 K8s 换来的是「中小企业能自己部署」。代价是我们在代码里必须自己承担那些
K8s 本会提供的能力，具体落点：

| K8s 提供的能力 | 本项目的替代实现 |
|---|---|
| 优雅停机 | `server.shutdown: graceful` + `spring.lifecycle.timeout-per-shutdown-phase: 30s` |
| 健康检查与探针 | `management.endpoint.health.probes.enabled: true`（`/actuator/health/liveness`、`/readiness`） |
| 资源限制 | Docker Compose 的 `deploy.resources` + `deploy/nginx.conf` 三档 `limit_req` + 应用层令牌桶 |
| 滚动发布 | Nginx 反向代理 + 双实例交替重启（手工，见 [部署手册](../docs/deployment.md)） |
| 定时任务单例 | 单机用 `@Scheduled`；多实例需加分布式锁或换 XXL-Job（`ScheduledJobs` 类注释已写明） |
| 指标采集 | `micrometer-registry-prometheus` + `/actuator/prometheus` |
| 日志聚合 | 文件滚动（200MB/文件、保留 30 天、总 5GB）+ `trace_id` 贯穿 |

> 一句实话：**如果客户的规模真到了需要 K8s 的程度，它更应该直接用微信支付的服务商平台 + 自建数据仓库**，
> 而不是这个项目。我们不为超出目标用户规模的场景做设计。

---

## 6. 关键横切设计

| 关注点 | 实现位置 | 说明 |
|---|---|---|
| 统一响应体 | `ApiResponse`（`code`/`message`/`data`/`trace_id`） | 成功 `code="0"`、`message="ok"` |
| 链路追踪 | `TraceIdFilter`（`HIGHEST_PRECEDENCE`，MDC `trace_id`） | 响应头 `X-Trace-Id`；非法传入值一律重新生成 |
| 异常映射 | `GlobalExceptionHandler` | 领域码 → HTTP 状态；未知异常 500 + trace_id，堆栈只进日志 |
| 过滤器顺序 | `WebFilterConfiguration` | TraceId → 体积限制 → 限流 → Spring Security → 幂等 |
| 权限 | `@RequirePermission` + `PermissionInterceptor` | 注解式，路由注册处就能看到「这个接口要什么权限」 |
| 数据范围 | `DataScope`（ALL / MERCHANT / STORE） | **空集合 ≠ ALL**；越权统一 70002，不泄露对象归属 |
| 幂等 | `IdempotencyFilter`（`Idempotency-Key`） | 同 key 同指纹重放首次结果；处理中 409；不同指纹 409 |
| 时钟 | `Clock` Bean（`Clock.systemUTC()`） | 所有用例注入时钟，测试可固定时间 |
| 金额 | `Money`（`long` 分） | 见 [ADR-0002](adr/0002-long-cents-for-money.md) |

---

## 7. ADR 索引

| 编号 | 决策 | 一句话理由 |
|---|---|---|
| [0001](adr/0001-hexagonal-layering.md) | 六边形分层（domain/application/adapter） | 领域可纯单测、换框架/换渠道不伤业务 |
| [0002](adr/0002-long-cents-for-money.md) | 金额一律 `long` 存「分」，禁浮点 | 最小单位就是分；`double` 累加 10 万笔必然对不上 |
| [0003](adr/0003-local-order-before-channel.md) | 先建本地单，再请求渠道 | 网络超时那天不会出现「钱扣了单丢了」 |
| [0004](adr/0004-audit-hash-chain-canonical-json.md) | 审计哈希链 + 自实现 canonical JSON | 依赖升级改序列化 = 历史链全废 |
| [0005](adr/0005-streaming-reconcile.md) | 对账用流式归并，不全量加载 | 100 万行账单进内存等于定时 OOM |
| [0006](adr/0006-service-provider-mode-not-second-clearing.md) | 服务商模式，而非二清 | 二清是这类项目的法律死因 |

新增决策请按 `docs/adr/NNNN-短横线标题.md` 追加，并在本表登记。

---

## 8. 已知缺口（架构层面）

1. **部署链路未经真机验证**：`deploy/`（7 服务 compose / nginx / MySQL 两阶段最小权限 / Prometheus+Grafana）与
   `scripts/`（部署/备份/恢复演练/冒烟/密钥）已交付，但开发机没有 Docker，13 项验证待做。
2. **多实例部署缺分布式调度**：定时任务用 `@Scheduled`，多实例会重复触发（对账幂等，但会触发账单接口限流）；
   `wxmc.jobs.enabled` 只能整体开关，不能按实例选主。
3. **单 DataSource**：无读写分离、无分表、无归档（大型档需额外开发，见 [服务端文档第 5 节](server.md#5-三档规模配置)）。
4. **无熔断**：微信 API 抖动时靠"快速失败 + 限流"兜，没有自动熔断/半开探活（见 [性能文档第 5 节](performance.md#5-稳定性防护实现了哪些没实现哪些)）。
5. **P1 通知中心未落地**：出站 Webhook 的 SSRF 防护因此尚未实现（当前唯一出站目标是固定微信域名）。

### 8.1 曾经列在这里、但已经修好的（不要再当缺口）

| 历史缺口 | 现状 |
|---|---|
| `MfaGateFilter` 未注册 | ✅ 已注册进 Security 链（`JwtAuthenticationFilter` 之后），403 + `10008` |
| `wxmc.jobs.enabled` 无效（`JobsProperties` 死代码） | ✅ `ScheduledJobs` 加 `@ConditionalOnProperty`，`false` 真的不注册 |
| `wxmc.crypto.*` / `wxmc.wechat.api-base-url` / `wxmc.storage.bill-dir` 键名错位 | ✅ yml 已重写为真实键（`wxmc.bill.dir`、`wxmc.wechat.pay.*`）；KEK 明确只走环境变量 |
| `dev` 档缺 H2 脚本 | ✅ `db/test/h2-schema.sql` 已随 `src/main/resources` 发布，`dev` 档可启动 |
| 微信适配层未做 Spring 装配 / 端口无实现 | ✅ 29 个端口全部有实现与 Bean |
