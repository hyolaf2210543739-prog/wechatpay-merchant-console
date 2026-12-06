# 变更日志

本文件格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

> 0.x 阶段说明：`0.1.0` 是首个可评审的版本，接口与表结构仍可能破坏性变更（会在此记录）。

---

## [Unreleased]

### 计划中

- 补齐 `deploy/`：`docker-compose.yml`、`.env.example`、`nginx.conf`、`mysql-init.sql`（审计表账号权限收窄）
- 把 H2 测试脚本移到 `src/main/resources`，让 `dev` 档可启动
- 注册 `MfaGateFilter`，让"管理员/财务强制 MFA"真正生效
- 刷新令牌改由 HttpOnly + Secure + SameSite Cookie 承载（含 CSRF 双校验）
- 资金账单逐笔手续费比对（产出 D06）
- 压测脚本（k6）与压测报告归档 `docs/perf/`
- P1：分账、通知中心、开放 API

---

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
- `pay-adapter-persistence`：JDBC 仓储 12 个、Flyway 迁移 V1–V4、信封加密 `EnvelopeCipher`
  （AES-256-GCM + KEK 多版本）、游标编解码 `CursorCodec`、Redis/进程内双实现的基础设施
  （幂等、锁、队列、看板累加器、登录计数）、账单本地文件存储 `LocalFileBillStorage`
- `pay-adapter-wechat`：APIv3 签名/验签、普通模式与服务商模式双路径、平台证书缓存
  （新旧并存 + 未命中强刷 + 30s 节流）、回调验签解密、账单下载与 CSV 解析、`access_token` 单点刷新
- `pay-adapter-web`：REST API（认证、商户、证书密钥、订单、退款、对账、报表、审计、用户角色、系统）、
  小程序端 `/api/v1/public/**`（6 个能力）、回调网关、JWT + RBAC + 数据范围、限流（三层令牌桶）、
  幂等过滤器、请求体大小限制、统一异常映射、`trace_id` 贯穿
- `pay-bootstrap`：装配、9 个定时任务（查单补偿/超时关单/退款补偿/回调消费与补投/证书退役/对账/报表/审计链校验）、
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

### Known Issues

如实记录，详见 [部署手册的「已知缺口」](docs/deployment.md#8-已知缺口必须知道才能跑起来) 与
[安全文档的「已知限制」](docs/security.md#13-已知限制诚实清单)：

- `deploy/` 为空：一键部署、Nginx 配置、审计表账号权限脚本均未提交
- `dev` 档（H2）跑不起来：引用的 SQL 脚本只在 `src/test/resources`，其中 `h2-demo-data.sql` 不存在
- `MfaGateFilter` 已实现但**未注册**，强制 MFA 当前未生效
- `wxmc.jobs.enabled` 无效；`wxmc.crypto.kek-*`、`wxmc.wechat.api-base-url`、`wxmc.storage.bill-dir` 键名与实际消费者不一致
- 刷新令牌在响应体（非 HttpOnly Cookie）
- 平台证书仅进程内缓存（`platform_cert` 表未读写；"每日定时刷新"无消费者）
- 资金账单只做完整性校验与留存，逐笔手续费比对（D06）未实现
- 报表"交易金额"按当日终态 `PAID` 聚合，当日支付当日退款的订单会漏计（可能导致退款率 > 100%）
- 无人值守压测、无真机支付联调、无备份恢复演练、无渗透测试
- 多实例部署缺分布式调度（`@Scheduled` 会重复触发）
- 前端 Mock 的权限码（35 个，如 `order:view`）与后端 `Permission`（15 个，如 `order:read`）尚未统一

---

## 版本命名约定

- `MAJOR`：破坏性变更（API 版本、表结构不向前兼容、配置项重命名且无默认值）
- `MINOR`：向后兼容的功能新增
- `PATCH`：向后兼容的修复与文档

[Unreleased]: https://github.com/wxmc/wechatpay-merchant-console/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/wxmc/wechatpay-merchant-console/releases/tag/v0.1.0
