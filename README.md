# 微信支付多商户管理后台 · WeChat Pay Multi-Merchant Console

> 这份文档回答什么问题：这个项目是什么、能干什么、现在做到哪一步、怎么在五分钟内跑起来看。

**一句话定位**：开源、可私有部署的微信支付多商户管理后台。（20 字）

> 不是又一个收银台，而是一个让中小企业财务能自己回答「这笔钱对不对」的系统。

---

## 截图

> ⚠️ **以下三张是占位图，待补真实截图。** 图内数字均为示意数据，不代表真实交易。
> 换图规范与原因见 [`docs/images/README.md`](docs/images/README.md)。

| 仪表盘 | 订单中心 |
|---|---|
| ![仪表盘](docs/images/dashboard.png) | ![订单中心](docs/images/orders.png) |

| 对账差异工作台 |
|---|
| ![对账工作台](docs/images/reconcile.png) |

---

## 3 行启动

```bash
git clone https://github.com/hyolaf2210543739-prog/wechatpay-merchant-console.git && cd wechatpay-merchant-console
cd web && pnpm install && VITE_USE_MOCK=true pnpm dev        # 前端：纯 Mock，无需后端 → http://127.0.0.1:5173
cd server && export WXMC_JWT_SECRET="$(openssl rand -base64 48)" WXMC_KEK_BASE64="$(openssl rand -base64 32)" WXMC_ADMIN_INITIAL_PASSWORD='Demo#Passw0rd!' && mvn -pl pay-bootstrap spring-boot:run -Dspring-boot.run.profiles=dev
```

演示账号（Mock 模式）：`admin` / `demo123456`（需动态码 `123456`）、`finance01`、`demo`。
细节见 [`web/README.md`](web/README.md)（前端）与 [`docs/deployment.md`](docs/deployment.md)（部署）。

> - 第 3 行前端：Mock 模式无需后端。
> - 第 3 行后端：`dev` 档用 H2 内存库（schema 随 jar 发布，无需 MySQL/Redis），表结构由 Flyway **V1–V5** 自动建。
> - **生产部署请用 `bash scripts/deploy.sh`**（不要直接 `docker compose up`）：它会做 `.env` 深度校验、
>   缺失时生成自签证书、起栈后等 `db-grants` 把 DB 权限收紧为最小集、最后跑冒烟。
>   细节见 [部署手册](docs/deployment.md#1-一键部署推荐scriptsdeploysh)。
>
> **仍未完成的是"验证性材料"**：`deploy/` 13 个文件与 `scripts/` 6 个脚本已交付，但开发机没有 Docker，
> [13 项部署验证](docs/deployment.md#17-部署验证清单当前状态待部署环境验证)**待做**；
> 全链路压测、真机支付联调、备份恢复演练、真实截图都还没做。
> 逐条列在 [CHANGELOG 的 Known Issues](CHANGELOG.md)。

---

## 功能勾选

勾选状态与仓库当前代码一致。图例：✅ 已实现 ｜ ⚠️ 已实现但有已知缺口 ｜ ⬜ 未实现（规划中）

### P0 · MVP

| 模块 | 能力 | 状态 | 说明 |
|---|---|---|---|
| 商户接入 | 多商户号/子商户/服务商建档、启停用、费率、`sub_appid` 绑定校验 | ✅ | `MerchantController` + 领域聚合 `Merchant` |
| 商户接入 | 证书与私钥信封加密托管（AES-256-GCM + KEK 多版本） | ✅ | `EnvelopeCipher`、`CertApplicationService` |
| 商户接入 | APIv3 密钥 / 小程序 AppSecret 独立托管（与证书生命周期解耦） | ✅ | `V4__merchant_secrets.sql`、`MerchantSecretApplicationService` |
| 商户接入 | 平台证书新旧并存验签 + 未命中强刷（含 30s 退避）+ 只读/强刷接口 | ✅ | `PlatformCertManager`、`PlatformCertPort`（`GET /api/v1/platform-certs`） |
| 订单中心 | 下单（先本地后渠道）、重拉支付、主动查单、关单、查询 | ✅ | `OrderApplicationService` |
| 订单中心 | 退款（部分/多次）、在途扣减、可退余额、行锁 | ✅ | `RefundApplicationService` |
| 订单中心 | 大额/非工作时间双人复核（发起与复核拆成两个权限点） | ✅ | `RiskControlService`、`refund:create` / `refund:approve` |
| 回调网关 | 验签 → 时间戳窗口 → 解密 → 幂等落库 → 立即 200 → 异步处理 | ✅ | `CallbackController`、`WechatNotifyVerifier`、`EventQueue`（Redis / 内存双实现）；失败分级：验签/超限 **401**、我方证书不可用 **503**（让微信退避重试） |
| 对账中心 | T+1 下载交易/退款/资金三类账单、完整性校验、原文件 SHA256 留存 | ✅ | 三类账单均下载与留存（`LocalFileBillStorage`）；资金账单比对**当日手续费合计**并产出 **D06** |
| 对账中心 | 三方比对 + 汇总层校验 + D01~D07 差异分类 + 人工处理留痕 + CSV 报告 | ✅ | `ReconcileEngine`、`verifyAggregateTotals`、`ReconcileDiffAction`（含 `CLOSE_ORDER` / `RESEND_REFUND`） |
| 数据看板 | 今日指标、趋势、商户 Top5、待办告警（非零即展示）；历史按 `paid_at` 聚合（当日退款的订单仍计入当日交易额） | ✅ | `ReportApplicationService.aggregateDaily`、`LiveMetricsCache` |
| 权限审计 | RBAC 15 个权限点 + 数据范围（ALL/MERCHANT/STORE）+ 全量审计 | ✅ | `Permission`、`DataScope`、`AuditService` |
| 权限审计 | **管理员/财务强制 MFA**：未绑定者只能访问 `/api/v1/auth/**`，其它业务接口 403 + `10008` | ✅ | `MfaGateFilter`（已注册进 Security 链，`JwtAuthenticationFilter` 之后）；冒烟测试 `adminWithoutMfaIsGated` 守护 |
| 权限审计 | 审计哈希链（自实现 canonical JSON，时间截断到毫秒）+ 每日校验 + 断链 P0 | ✅ | `AuditHasher`、`audit_chain_head` 单行锁、`V5` 把 `before/after_json` 改为 LONGTEXT（MySQL JSON 列会规范化文本导致自校验失败） |
| 一致性四道闸 | 唯一索引 / 回调幂等 / 主动查单（**指数退避** 60s→3m→7m→15m→30m）/ 日终对账 | ✅ | 见 [对账与审计设计](docs/audit.md#5-一致性四道闸实现位置)、`CompensationBackoff` |
| 管理端前端 | 15 个路由页面、按钮级权限、游标分页、虚拟滚动、CSV 导出防公式注入 | ✅ | `web/`（Vue 3 + TS + Element Plus） |
| 小程序端 | 后台为小程序提供的 6 个能力（登录、预检、统一下单、结果查询、门店列表、订阅模板） | ✅ | `MiniProgramController`（`/api/v1/public/**`，独立 2h 令牌，与管理端权限完全隔离） |
| 密钥运维 | APIv3 密钥 / AppSecret 写入与状态查询（只写不读，审计只记 `kekId`/版本） | ✅ | `MerchantSecretApplicationService`、`V4__merchant_secrets.sql`（8 列） |
| 部署 | 一键部署（`deploy/` 7 服务 compose + nginx + MySQL 最小权限 + 监控；`scripts/deploy.sh` 前置检查→起栈→等健康→冒烟） | ✅ | 首次部署走 `bash scripts/deploy.sh`（会生成自签证书）；**未在真实环境验证**，验证清单见 [部署手册 1.7](docs/deployment.md#17-部署验证清单当前状态待部署环境验证) |
| 压测 | 达到 [性能与容量](docs/performance.md) 中的 SLO | ⬜ | 脚本已就绪（k6 四场景 + 长稳），**未在真实环境执行**；见性能文档「已知未完成」 |

### P1 · 二期（规划）

- ⬜ 分账（服务商 + 分账接收方；表 `profit_sharing_receiver` 已预留，仅有建表脚本）
- ⬜ 通知中心（企业微信 / 邮件 / Webhook）
- ⬜ 开放 API + 客户端 SDK（`AppID + AppSecret` HMAC，`AuditContext.api(...)` 已预留）
- ⬜ 风控规则引擎（表 `risk_rule` / `risk_hit` 已预留，当前风控阈值硬编码在 `RiskControlService`）

### P2 · 三期（规划）

- ⬜ 多支付渠道（支付宝/银联）：`PayChannel` 接口与 `ChannelType` 已留扩展点
- ⬜ 电子发票、移动端审批与看板、SaaS 多租户视图（表内已带 `tenant_id`，默认 `'0'`）

---

## 架构

六边形分层：`domain` 零外部依赖，`application` 编排用例，`adapter-*` 面向外部世界，`bootstrap` 只做装配。

```mermaid
flowchart TD
    subgraph Client["接入层"]
        NG["Nginx<br/>TLS 终结 / 静态资源 / 限流"]
        WEB["管理端前端<br/>web/ Vue3 + TS"]
        MP["小程序端<br/>/api/v1/public/**（2h 独立令牌）"]
    end

    subgraph App["应用（无状态，可水平扩容）"]
        API["pay-adapter-web<br/>REST /api/v1/**<br/>JWT + RBAC + 数据范围"]
        CB["回调网关 /notify/wechat/{merchantId}<br/>验签→解密→落库→200"]
        JOB["pay-bootstrap 定时任务<br/>查单补偿 / 超时关单 / 对账 / 报表 / 审计链校验"]
    end

    subgraph Core["核心（纯 Java，可纯单测）"]
        APP["pay-application<br/>用例 + 端口"]
        DOM["pay-domain<br/>聚合 / 状态机 / 金额 / 对账引擎 / 哈希链"]
    end

    subgraph Adapter["适配器"]
        PER["pay-adapter-persistence<br/>JDBC 仓储 / Flyway / 信封加密"]
        WX["pay-adapter-wechat<br/>APIv3 签名 / 验签 / 账单解析"]
    end

    subgraph Infra["基础设施"]
        DB[("MySQL 8")]
        RD[("Redis 7<br/>可选")]
        OBJ[("账单文件存储")]
        WXP["微信支付 APIv3"]
    end

    WEB --> NG --> API
    MP -.-> API
    API --> APP
    CB --> APP
    JOB --> APP
    APP --> DOM
    APP --> PER
    APP --> WX
    PER --> DB
    PER --> RD
    PER --> OBJ
    WX --> WXP
```

依赖方向只有一条：`adapter → application → domain`，反过来不存在。
为什么这样切、以及为什么**不用 K8s**，见 [架构与设计决策](docs/architecture.md)。

---

## 为什么不用 SaaS 聚合支付

| 维度 | SaaS 聚合支付 | 本项目 |
|---|---|---|
| 成本 | 按笔抽成，长期看是持续支出 | Apache-2.0，免费；成本只有自己的服务器 |
| 数据 | 交易与商户数据在第三方服务器，出库即失控 | 数据留在你自己的库，备份与留存策略你说了算 |
| 私有部署 | 基本不支持 | 唯一形态就是私有部署 |
| 二次开发 | 只能提需求排队 | 代码透明，随便改（Apache-2.0 允许商用与闭源集成） |
| 资金流 | 部分产品存在「代收再结算」的二清风险 | **只做管理，不碰资金**：不代收、不清算、不分账到平台账户 |
| 停服风险 | 服务商停服/涨价，你只能迁 | 你拿着代码与数据库，最坏情况自己维护 |

差异化的本质不是「功能更多」，而是**把支付管理这件事的所有权和解释权交还给你**。
代价也要说清楚：你需要一台服务器、一个懂 Java/MySQL 的人、以及一次正规的合规评估（见下）。

---

## 安全声明

- **本项目不处理、不存储、不转发任何资金**。它调用微信支付 APIv3 完成下单/退款，资金由微信直接清算给对应商户号。
- **密钥零明文**：商户 API 私钥、MFA 密钥等以信封加密（AES-256-GCM，DEK 由 KEK 包裹）落库；
  KEK 只来自环境变量或你的 KMS，代码与配置文件里没有任何密钥（CI 有 gitleaks 全历史扫描 + 私钥文件阻断）。
- **审计不可静默改写**：审计表用哈希链串起来，应用账号只授 `INSERT`/`SELECT`，每日 03:00 自动校验，断链即 P0。
- **默认拒绝**：除登录/刷新/健康检查/回调外，所有接口都需要令牌；数据范围由服务端会话推导，永不信任前端传入的 `merchantId`。
- **单机可用不等于安全**：请务必先读 [安全设计](docs/security.md)，特别是「已知限制」一节（刷新令牌当前在响应体传输、
  平台证书目前是内存缓存等），再决定是否对外暴露。

漏洞上报请走私密渠道，不要开公开 Issue：见 [`SECURITY.md`](SECURITY.md)。

---

## ⚠️ 合规与免责（二清红线，最高优先级）

**二次清算（二清）是这类项目最高频的法律死因。** 如果你的平台先把用户的钱收到自己账户，再结算给商户，
那属于无证从事支付结算业务，涉嫌非法经营。

- **唯一正确做法**：使用微信支付官方的**服务商 + 分账**能力，资金由微信直接清算到特约商户，
  平台只收技术服务费，**资金全程不落地平台账户**。本项目的服务商模式实现见
  [`WechatPayChannel`](server/pay-adapter-wechat/src/main/java/io/github/wxmc/adapter/wechat/channel/WechatPayChannel.java)（普通模式走 `/v3/pay/transactions/*`，服务商模式走 `/v3/pay/partner/transactions/*`）。
- **本项目只做管理，不做资金池**：不代收、不清算、不向商户打款。若你改造它去承接资金，风险与责任由改造者承担。
- **上线前请做一次正式合规评估**（支付业务律师或合规顾问），并核对：小程序类目资质、iOS 虚拟支付禁令、
  个人信息保护、等保（面向企业客户可参照二级基线自查）、会计档案留存 ≥ 5 年。
- **软件按 Apache-2.0「按现状」提供**，不附带任何明示或暗示担保；使用本项目造成的资金损失、合规处罚、
  数据泄露由使用者自行承担。详见 [`LICENSE`](LICENSE) 第 7、8 条。

---

## 文档地图

| 想知道什么 | 读哪份 |
|---|---|
| 需求与验收标准（权威） | [`docs/proposal.md`](docs/proposal.md) — 企划书终版，本仓库所有设计的来源 |
| 为什么这样分层、为什么不用 K8s | [`docs/architecture.md`](docs/architecture.md) |
| 服务端怎么设计、能扛多少量、三档配置怎么选 | [`docs/server.md`](docs/server.md) |
| 小程序怎么接（普通模式 vs 服务商模式的差异在第一页） | [`docs/miniprogram.md`](docs/miniprogram.md) |
| 威胁建模、密钥分级、回调安全、已知限制 | [`docs/security.md`](docs/security.md) |
| SLO、容量估算、压测方案与未完成项 | [`docs/performance.md`](docs/performance.md) |
| 对账九步、差异码矩阵、审计哈希链、报表口径 | [`docs/audit.md`](docs/audit.md) |
| 怎么部署、环境变量全表、升级回滚、故障排查 | [`docs/deployment.md`](docs/deployment.md) |
| 接口路径/字段/错误码/幂等/分页 | [`docs/api.md`](docs/api.md) ＋ [`docs/openapi.yaml`](docs/openapi.yaml) |
| 关键取舍的来龙去脉 | [`docs/adr/`](docs/adr/)（6 篇 ADR） |

---

## 路线图

| 阶段 | 内容 | 状态 |
|---|---|---|
| M0 立项 | 企划书、原型、技术验证（1 分钱支付→回调→对账） | ✅ 企划书与代码骨架完成 |
| M1 MVP | P0 六模块 + 四道闸 + 部署 | 🚧 代码与测试已完成（`mvn -B verify` 全绿）；部署物已交付；**部署验证、压测、真机联调未完成** |
| M2 内测 | 3–5 家真实企业试用，连续 7 天对账零未处理差异 | ⬜ |
| M3 开源 | 文档齐备、演示环境、安全策略 | 🚧 文档已齐备；演示环境待部署 |
| M4 P1 | 分账、通知中心、开放 API | ⬜ |
| M5 P2 | 多渠道、电子发票、移动端、SaaS 多租户 | ⬜ |

尚未完成、且必须在发版前补上的硬项：一键部署脚本、全链路压测、真机（iOS/Android）支付联调、备份恢复演练。
逐条列在 [性能文档](docs/performance.md#6-已知未完成的压测诚实清单) 与 [部署文档](docs/deployment.md#8-已知缺口必须知道才能跑起来)。

### 质量基线（当前 CI 实测）

| 项 | 数值 |
|---|---|
| 服务端测试 | **625 个全部通过**（`mvn -B verify`）：domain 87 / application 218 / persistence 134 / wechat 146 / web 23 / bootstrap 17 |
| 覆盖率（行） | domain **77.3%**、application **96.2%**、persistence **85.6%**、wechat **85.4%**（门槛：domain/application ≥ 70%） |
| 静态检查 | Checkstyle 7 模块 0 违规；**SpotBugs（`-Pdeep-audit`）0 缺陷** |
| 依赖漏洞 | OSV 扫描 CRITICAL/HIGH **19 → 2**（残余 2 条为 `spring-webmvc 6.2.19`，Spring 6.2.x 无修复版本，受影响面本项目不使用；见 `docs/security.md §11.5`） |
| 前端体积 | 首屏 gzip **≈98KB**（Element Plus 按需导入后，原 428KB） |
| SQL 校验 | `scripts/validate-sql.py`（MySQL 方言）覆盖 V1–V5 + 部署 SQL，CI 已内置 |
| 前端测试 | **113 个用例 / 12 个文件全绿**（认证、契约 Mock 60 接口、虚拟表格、金额/时间/错误码、权限指令、路由守卫、门店 UI、按需导入） |
| 压测 | 脚本已就绪（`scripts/loadtest/`：k6 四场景 + 长稳）；**尚未执行**，`docs/perf/` 无实测报告 |
| 端到端冒烟 | `ApplicationSmokeTest`（17 例）起完整 Spring 上下文：登录→强制 MFA 闸门→绑定动态码→建商户（幂等）→门店生命周期→越权矩阵→回调状态语义/畸形报文→审计链校验→安全响应头 |

---

## 参与贡献

先读 [`CONTRIBUTING.md`](CONTRIBUTING.md)（开发环境、构建命令、Conventional Commits、分支策略、PR 检查清单），
再读 [`SECURITY.md`](SECURITY.md)（私密上报与响应 SLA）。
所有参与者需遵守 [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md)（Contributor Covenant 中文版）。

资金相关路径（金额计算、退款、对账、审计）的改动**需要至少两人 review**，且必须补测试。

## 变更日志

[`CHANGELOG.md`](CHANGELOG.md)（Keep a Changelog 格式，当前 `0.1.0`）。

## License

[Apache License 2.0](LICENSE) © 2026 WXMC contributors

选择 Apache-2.0 而不是 AGPL：企业合规部门通常直接禁 AGPL，而本项目的目标用户正是「自己部署、自己维护」的中小企业与集成商。
如果你希望强制衍生作品开源，可以自行 fork 后改为 AGPL-3.0，但要做好企业采用率下降的准备。
