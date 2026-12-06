# 变更日志

本文件格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

> 0.x 阶段说明：`0.1.0` 是首个可评审的版本，接口与表结构仍可能破坏性变更（会在此记录）。

---

## [Unreleased]

### 计划中

- **在真实机器上跑完 [13 项部署验证](docs/deployment.md#17-部署验证清单当前状态待部署环境验证)**（开发机无 Docker，`deploy/` 与 `scripts/` 均未实测）
- 在真实环境执行压测并归档到 `docs/perf/`（脚本已就绪；`scripts/loadtest/reconcile-1m.js` 尚缺）
- 刷新令牌改由 HttpOnly + Secure + SameSite Cookie 承载（含 CSRF 双校验）
- 资金账单手续费**逐笔**归集（当前是「当日合计」口径的 D06）
- 小程序门店粒度列表（补 `StoreRepository`）
- `H5`/`APP`/付款码/分账/微信支付公钥模式
- P1：分账、通知中心、开放 API

---

## [Unreleased]（2026-12-06 第二轮）

### Added（门店、工具链与质量门禁）

- **门店（store）模块**：`Store` 聚合 / `StoreRepository` / `JdbcStoreRepository` / `StoreApplicationService` /
  `StoreController`（`GET|POST /api/v1/stores`、`PATCH /api/v1/stores/{id}`）；
  小程序端 `/api/v1/public/stores` 改为按门店维度返回（商户未建门店时退回商户级一行，兼容存量）。
  `storeCode` 6~32 位、同商户内唯一；门店只可停用不可删除（历史订单引用 `store_id`）。
- **对账引擎规模测试**：`ReconcileEngineScaleTest` 用惰性迭代器跑 100 万行流式归并，
  实测约 0.6s，同时证明内存占用与行数无关（`docs/performance.md` 已记录）。
- **依赖漏洞扫描**：`scripts/osv-scan.py`（OSV.dev 批量查询），CI 可在无 Docker/Trivy 环境运行。
- **SQL 语法校验**：`scripts/validate-sql.py`（sqlglot MySQL 方言）+ CI `sql-validate` job，
  覆盖 V1–V5 迁移与 `deploy/mysql/**` 共 8 个文件。
- **安全测试**：安全响应头（CSP/XFO/nosniff/Referrer-Policy/HSTS 条件）、错误信封不泄露内部信息、
  限流过滤器确定性单测（登录/普通/回调三档独立桶）。

### Fixed

- **依赖漏洞**：`bcprov-jdk18on` 1.78.1 → 1.87（CRITICAL/HIGH 共 4 条）、`tomcat-embed-core` 10.1.62、
  `netty` 4.1.141、`jackson` 2.23.0；CRITICAL/HIGH 从 **19 条降到 2 条**。
  残余 2 条均为 `spring-webmvc 6.2.19`（Spring 6.2.x 无修复版本，受影响面为 SSE 片段渲染与 XsltView，
  本项目不引入这两条路径；升级到 Spring 7 / Boot 4 会偏离企划书技术选型，已在 `docs/security.md` 记录）。
- **SpotBugs（`-Pdeep-audit`）全模块清零**：`ChannelBillFile`/`RawNotify` 防御性拷贝、
  `BillSummary` 构造期校验、`TransactionTemplate` 可空返回值、`CachedBodyRequest` 内部流静态化、
  `WechatConfiguration` 匿名类静态化、`PasswordPolicy`/`TraceIdFilter` 大小写转换 locale 无关。
- **重复导入同一证书**：原先唯一索引异常穿透为 500/10007 → 现在提前查重返回 400/10001（明确文案）。
- **缺必填参数 / 参数类型错误**：原先走兜底 500 → 现在统一 400/10001；
  `DuplicateKeyException` 统一映射 409/10005（不透 SQL 与索引名）。
- **限流阈值可配置**：新增 `wxmc.security.auth-rate-*` 与 `callback-rate-*`（默认 5/s 与 200/s），
  避免自动化测试与压测被固定阈值误伤。

## [0.1.0] - 2026-12-06

首个可评审版本。**六边形分层的服务端 + 管理端前端 + 完整文档**，四个资金一致性闸门已实现。

### Added

**领域层（`pay-domain`，零第三方依赖）**
- 金额值对象 `Money`（`long` 分，禁浮点）、费率 `Rate`（基点）、百分比 `Percent`
- 支付单聚合 `PaymentOrder`（不变式：`0 ≤ refunded ≤ paid ≤ amount`）与状态机 `OrderStateMachine`
  （8 个状态 / 7 个事件，非法迁移抛 `30003`）
- 退款单 `RefundOrder`（含"复核人不得为发起人"约束）、商户聚合 `Merchant`（启用前强制校验证书与 `sub_appid`）
- 对账引擎 `ReconcileEngine`（排序归并 + 完整性校验 + D01~D07 分类）
- 审计哈希链 `AuditHasher`（自实现 canonical JSON）与 29 项必审动作 `AuditAction`
- 报表口径唯一实现 `ReportMetrics`
- 支付渠道抽象 `PayChannel` 与标准化状态 `TradeState` / `RefundState`
- 错误码分段 `ErrorCodes`（1xxxx~7xxxx）

**应用层（`pay-application`）**
- 用例：认证/MFA、商户与证书、订单（下单/重拉/查单/关单）、退款（含双人复核）、回调接收与异步处理、
  对账（三个账单类型）、报表与看板、用户与角色、维护任务
- 资金风控 `RiskControlService`：单笔 ≥5000 元转复核、同单 24h ≥3 次退款拦截、操作人 1h >5 万拦截、
  非工作时间（22:00–08:00）≥1000 元转复核
- 幂等 `IdempotencyService`、单号生成 `TradeNoGenerator`（`WXMC...` / `WXRF...`）、口令策略 `PasswordPolicy`
- 端口：29 个（仓储、加密、队列、锁、指标、渠道、令牌、小程序会话等），全部有实现

**适配器**
- `pay-adapter-persistence`：JDBC 仓储 12 个、Flyway 迁移 V1–V5、信封加密 `EnvelopeCipher`
  （AES-256-GCM + KEK 多版本）、游标编解码 `CursorCodec`、Redis/进程内双实现的基础设施
  （幂等、锁、队列、看板累加器、登录计数）、账单本地文件存储 `LocalFileBillStorage`
- `pay-adapter-wechat`：APIv3 签名/验签、普通模式与服务商模式双路径、平台证书缓存
  （新旧并存 + 未命中强刷 + 30s 节流）、回调验签解密、账单下载与 CSV 解析、`access_token` 单点刷新
- `pay-adapter-web`：REST API（认证、商户、证书密钥、订单、退款、对账、报表、审计、用户角色、系统）、
  小程序端 `/api/v1/public/**`（6 个能力）、回调网关、JWT + RBAC + 数据范围、限流（三层令牌桶）、
  幂等过滤器、请求体大小限制、统一异常映射、`trace_id` 贯穿
- `pay-bootstrap`：装配、10 个定时任务（查单补偿<带退避>/超时关单/退款补偿/回调消费与补投/证书退役/对账/报表/审计链校验/平台证书刷新）、
  Prometheus 指标、首次启动管理员初始化（口令缺失则拒绝启动）

**前端（`web/`）**
- Vue 3.5 + TypeScript + Vite 7 + Element Plus，15 个路由页面，全中文
- 按钮级权限 `v-permission`、路由守卫、403/404
- 游标分页 + 200 行以上虚拟滚动、CSV 导出（BOM + 公式注入防护）
- 内存访问令牌 + 单飞刷新；生产构建注入 CSP
- 内置 Mock（`VITE_USE_MOCK=true`，无需后端即可浏览全部页面），10 个测试文件

**文档**
- `README.md`（含差异化、安全声明、二清红线免责）
- `docs/`：`architecture` / `server` / `miniprogram` / `security` / `performance` / `audit` /
  `deployment` / `api` / `openapi.yaml`（OpenAPI 3.0.3）/ `proposal`（需求权威）
- `docs/adr/`：6 篇 ADR（六边形分层、金额用 long 分、先建本地单、审计哈希链 canonical JSON、
  对账流式归并、服务商模式而非二清）
- `CONTRIBUTING.md`、`SECURITY.md`、`CODE_OF_CONDUCT.md`、`CHANGELOG.md`

### Security

- 密钥零明文：商户私钥、APIv3 密钥、AppSecret、MFA 密钥全部信封加密；KEK 只来自环境变量
- 审计表哈希链 + 每日 03:00 校验，断链 P0；应用侧只写 `INSERT`/`SELECT`
- 默认拒绝的鉴权、数据范围由会话推导、越权统一 `70002`
- 回调 7 步：限大小 → 验签 → 时间戳 ±5 分钟 → AEAD 解密 → 幂等 → 落库 → 立即 200
- 口令 Argon2id（m=64MiB/t=3/p=4）+ 12 位三类字符策略；登录锁定 5 次/15 分钟
- CI：gitleaks 全历史、Trivy（CRITICAL,HIGH）、禁止密钥类文件入库

### Added（部署与运维交付物）

- `deploy/`（13 个文件）：`docker-compose.yml` 7 服务（mysql 8.4.3 / redis 7.4.1 / server / web-nginx /
  一次性 `db-grants` + `--profile monitoring` 的 prometheus、grafana），全部 healthcheck +
  `depends_on: service_healthy`；只发布 web 的 80/443；`wxmc-back` 网络 `internal: true` 无外网出口
- `deploy/.env.example`（48 项，逐项标【必填/可选/生成方式/默认值】）、`deploy/nginx.conf`
  （TLS1.2+ / HSTS / CSP / XFO、三档 `limit_req`、`/notify/` 独立 server 块仅 POST + 64KB、`/actuator` 公网 404、静态预压缩）、
  `deploy/mysql/init/*`（只读报表账号 / 备份账号 / 匿名账号清理 / utf8mb4 / 严格模式 / 慢查询 200ms）、
  `deploy/mysql/grants/*`（**两阶段最小权限**：迁移完成后收紧，26 张表白名单才有 UPDATE/DELETE，
  `audit_log`/`order_state_log`/`secret_audit` 仅 INSERT+SELECT，残留写权限即部署失败）、
  `deploy/prometheus/**`（10 条告警规则）、`deploy/grafana/**`（资损看板 6 panel）、`deploy/redis/redis.conf`
- `scripts/`（6 个）：`deploy.sh`（前置检查→`.env` 深度校验→自签证书→`compose config -q`→up→等健康→等 db-grants→冒烟）、
  `backup.sh`（`--single-transaction` + 账单卷 tar + AES-256/PBKDF2 30 万次 + SHA256 清单 + 保留 30 天）、
  `restore.sh`（**默认演练模式**：临时库 + 行数/金额/审计链头核对）、`smoke-test.sh`、`secret-scan.sh`、`gen-keys.sh`
- 镜像：`server/Dockerfile`（多阶段 → JRE17-alpine、UID 10001、只读根、`cap_drop: ALL`、
  `ExitOnOutOfMemoryError`、`exec java` 保证优雅停机）、`web/Dockerfile`（node+pnpm → nginx，构建期 gzip 预压缩）
- 压测脚本 `scripts/loadtest/`（k6：订单查询 200 QPS / 下单 100 QPS / 回调突发 500 QPS / 长稳 50 QPS×24h）
  + `docs/perf/README.md`（归档规范，含「为什么现在还是空的」）——**脚本未执行**
- 指标契约：`wxmc_pay_success_rate`、`wxmc_callback_fail_rate`、`wxmc_callback_pending_count`、
  `wxmc_reconcile_diff_count`、`wxmc_order_stuck_count`、`wxmc_cert_expiring_count`、
  `wxmc_audit_chain_broken`、`wxmc_refund_pending_submit`；新增 `AuditChainHealth` 快照持有者
  （避免每次抓取都整链校验把库打挂）

### Changed

- 报表聚合改按 **`paid_at`** 取数（`streamPaidOrdersOfDay`），当日支付当日退款的订单不再漏计
- 审计 `before_json`/`after_json` 改为 `LONGTEXT`（**V5**）；`AuditHasher` 时间截断到毫秒
- `application.yml` 配置键对齐真实读取点：`wxmc.bill.dir`、`wxmc.wechat.pay.*`、`wxmc.miniprogram.app-secrets/templates`；
  KEK 明确只走环境变量（`WXMC_KEK_BASE64` / `WXMC_KEK_VERSION` / `WXMC_KEK_ID_<ver>`）
- `dev` 档可启动：H2 schema 移入 `src/main/resources/db/test/`，并 `management.health.redis.enabled=false`
- 错误码 → HTTP 映射改为查表（认证 401、权限 403、限流 429、冲突 409、`*_NOT_FOUND` 404、`10007` 500）

### Fixed

- **强制 MFA 真正生效**：`MfaGateFilter` 注册进 Security 链（`JwtAuthenticationFilter` 之后）；
  未绑 MFA 的 `SUPER_ADMIN`/`FINANCE` 访问业务接口 → 403 + `10008`；冒烟测试 `adminWithoutMfaIsGated` 守护
- **`X-Forwarded-For` 默认不信任**：新增 `wxmc.security.trust-forwarded-headers`（默认 `false`）+ `ProxyTrustInitializer` 启动提示
- **回调状态语义分级**：验签失败/超限 401，我方证书不可用 **503**（让微信退避重试）；`CallbackAck` 带 `httpStatus`
- **报表口径偏差**（当日支付当日退款漏计、退款率可能 >100%）已消除
- **资金账单参与比对**：`compareFundFees` 产出 **D06**；新增 `verifyAggregateTotals` 汇总层校验（干净日不再误报 D03）
- **差异处理动作补齐**：新增 `CLOSE_ORDER`（D02 关单标 PHANTOM）、`RESEND_REFUND`（D05 同 `out_refund_no` 重发）；
  白名单与企划书 13.3 一致
- **主动查单加指数退避**：`CompensationBackoff`（60s→3m→7m→15m→30m，之后 30min 网格，±10s 容差）
- **`wxmc.jobs.enabled` 生效**：`ScheduledJobs` 加 `@ConditionalOnProperty`；新增平台证书每日全量刷新任务
- **配置键错位三处全部修正**（`wxmc.crypto.kek-*` / `wxmc.wechat.api-base-url` / `wxmc.storage.bill-dir`）
- **审计链自校验失败**（MySQL JSON 列规范化文本）由 **V5 迁移**修复；冒烟测试暴露的真实缺陷
- **错误码 → HTTP 映射**统一（`10007→500`、`70005→401`、`20001/30001/40001/50004/50005→404`）
- `MfaGateFilter`、`dev` 档脚本缺失、`JobsProperties` 死代码等**曾经的缺口全部关闭**（见下方 Known Issues 说明）

### Known Issues

如实记录，详见 [部署手册的「已知缺口」](docs/deployment.md#8-已知缺口必须知道才能跑起来) 与
[安全文档的「已知限制」](docs/security.md#13-已知限制诚实清单)：

- **部署链路未经真机验证**：`deploy/`（13 文件）与 `scripts/`（6 脚本）已交付，但开发机没有 Docker，
  13 项验证（compose 语法、镜像可拉取、`nginx -t`、MySQL 8.4 上 init+grants、备份恢复演练、Grafana 加载、
  双域名 SNI 等）**全部待做**
- **TLS 证书为自签**：`deploy.sh` 生成的自签证书仅联调可用，生产必须换正式证书
- **刷新令牌在响应体**（非 HttpOnly Cookie）；前端已把访问令牌限制在内存、刷新令牌限制在 `sessionStorage`，
  CSP 由后端与构建期双注入，但 XSS 仍可读到刷新令牌
- **平台证书仅进程内缓存**（`platform_cert` 表未使用），重启后首次验签走惰性强刷慢路径
- **压测脚本已就绪但从未执行**（`docs/perf/` 只有规范与占位说明）；`scripts/loadtest/reconcile-1m.js` 文件缺失
- **无真机支付联调 / 无渗透测试 / 无 E2E / 无演示环境 / 真实截图未补**
- **备份异地复制需手工**（脚本刻意不把云凭据写进 `.env`）；`binlog` 未默认开启；`docs/dr-drill.md` 待建、未演练
- **多实例部署**：容器名固定（`wxmc-mysql`/`wxmc-server`/`wxmc-web`/`wxmc-db-grants`），不能用 `--scale`；
  定时任务无分布式调度；单机 4C8G 档够用
- **支付方式只支持 JSAPI / NATIVE**：H5 / APP / 付款码 / 分账 / 微信支付公钥模式未实现
- **小程序门店粒度未实现**：`/api/v1/public/stores` 按商户维度返回（缺 `StoreRepository`）
- **契约瑕疵**：`DailyRow.merchantId` 是 string；`GET /merchants` 数组无分页/总数；`GET /users` 无 keyword/status；
  角色只能 upsert、无独立编辑接口
- **审计表归档（对象存储 + WORM）与「导出审批/水印/2h 过期链接」未实现**
- 文档编写环境无 JDK/Maven，构建与覆盖率数字取自 CI（未在本机复跑）

> 已关闭的历史缺口（不要再当问题）：`deploy/` 空目录、强制 MFA 未注册、`wxmc.jobs.enabled` 无效、
> `dev` 档缺 H2 脚本、配置键错位、`X-Forwarded-For` 默认信任、报表口径偏差、资金账单 D06、
> 汇总层校验、D02/D05 动作、主动查单退避、错误码→HTTP 映射、前端权限码与后端不统一。
