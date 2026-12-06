# 服务端架构、容量与可靠性

> 这份文档回答什么问题：服务端由哪些组件构成、一台机器能扛多少笔、三档配置该怎么选、哪些地方是单点、挂了会怎样。

---

## 1. 服务端的三个前提

小程序/管理后台类支付系统的流量有三个绕不开的特征（对应企划书 9.1）：

| 特征 | 后果 | 本项目的应对 |
|---|---|---|
| 流量不均，活动/分享会瞬间拉高 | 平时 10 QPS，一次裂变 5 分钟冲到 2000 | IP 令牌桶限流兜底 + 回调异步化 + 有界任务批处理 |
| 请求高度集中 | 80% 流量打在列表/下单/回调 3 类接口 | 这三条链路单独优化（见第 4 节） |
| 移动网络不可靠 | 超时重试多、重复请求多 | 全链路幂等（`Idempotency-Key` + 唯一索引 + `dedup_key`） |

**容量口径**：日常 20 QPS、峰值系数 10、扛 5 分钟尖峰并留 3 倍余量 → **按 600 QPS 设计**，而不是按日常值。

---

## 2. 单进程内部结构

服务端是一个 Spring Boot 单体（`pay-bootstrap` 装配三个适配器），内部按职责分块：

```mermaid
flowchart LR
    subgraph Filters["Servlet 过滤链（顺序敏感）"]
        F1["TraceIdFilter<br/>HIGHEST_PRECEDENCE"] --> F2["RequestSizeLimitFilter<br/>+5<br/>API 256KB / 回调 64KB"]
        F2 --> F3["RateLimitFilter<br/>+10<br/>IP 令牌桶"]
        F3 --> F4["Spring Security<br/>JWT 无状态"]
        F4 --> F5["IdempotencyFilter<br/>Security order +10"]
    end

    subgraph MVC["Spring MVC"]
        M1["PermissionInterceptor<br/>@RequirePermission"]
        M2["Controller<br/>/api/v1/**"]
        M3["GlobalExceptionHandler"]
    end

    subgraph AppLayer["应用层用例（普通类，显式装配）"]
        A1["Auth / Merchant / Cert"]
        A2["Order / Refund"]
        A3["Callback / NotifyProcessing"]
        A4["Reconcile / Report / UserAdmin / Maintenance"]
    end

    subgraph Jobs["定时任务（@Scheduled，同一进程）"]
        J1["回调队列消费 1s"]
        J2["PAYING 查单补偿 60s"]
        J3["超时关单 5min"]
        J4["退款补偿 2min"]
        J5["回调补投 5min"]
        J6["证书退役 每小时 :15"]
        J7["日终对账 02:00"]
        J8["报表预聚合 07:30"]
        J9["审计链校验 03:00"]
    end

    F5 --> M1 --> M2 --> AppLayer
    Jobs --> AppLayer
```

### 2.1 线程与连接池（`application.yml` 实际值）

| 项 | 值 | 出处 |
|---|---|---|
| Tomcat 最大线程 | `${WXMC_TOMCAT_MAX_THREADS:200}` | `server.tomcat.threads.max` |
| Tomcat 连接超时 | 5s | `server.tomcat.connection-timeout` |
| 请求头上限 | 32KB | `server.max-http-request-header-size` |
| swallow 上限 | 2MB | `server.tomcat.max-swallow-size` |
| Hikari 池 | 24（`WXMC_DB_POOL_SIZE`，注释说明公式 CPU×2+磁盘数，中型档 20–30） | `spring.datasource.hikari.maximum-pool-size` |
| Hikari 最小空闲 | 4 | `minimum-idle` |
| 连接获取超时 | 3000ms | `connection-timeout` |
| 泄漏检测 | 20s | `leak-detection-threshold` |
| Redis 超时 / 池 | 1s / max-active 16 | `spring.data.redis.*` |
| 优雅停机 | `graceful` + 30s | `server.shutdown` / `spring.lifecycle.timeout-per-shutdown-phase` |

> 微信 API 的超时在**适配层**里，不在 `application.yml`：`WechatPaySettings.Builder` 默认
> 连接 5s、读 15s、响应体上限 32MB，可用 `WechatPaySettings.builder()` 覆盖（设计上刻意不用 `@Value`，便于单测构造极端组合）。

### 2.2 定时任务时间表

`ScheduledJobs` 里每个任务都做了**有界处理**（一次只处理 N 条）与**独立异常隔离**（`guard()`）。
默认值来自 `application.yml`，可在 `.env` 覆盖：

| 任务 | 触发 | 单次上限 | 时间表配置键 |
|---|---|---|---|
| 回调队列消费 | 固定延迟 1s | 200 | `wxmc.jobs.notify-consumer-delay-ms` |
| `PAYING` 主动查单 | 固定延迟 60s（**按单退避** 60s→3m→7m→15m→30m，之后 30min 网格） | 100 | `wxmc.jobs.query-compensation-delay-ms` |
| 超时关单 | 固定延迟 5min | 100 | `wxmc.jobs.expire-close-delay-ms` |
| 退款补偿（补提交 + 在途查询） | 固定延迟 2min | 50 | `wxmc.jobs.refund-retry-delay-ms` |
| 未处理回调补投 | 固定延迟 5min | 100 | `wxmc.jobs.notify-requeue-delay-ms` |
| 证书退役（并存期结束） | `0 15 * * * *` | 50 | `wxmc.jobs.certificate-cron` |
| 日终对账 | `0 0 2 * * *` | 全商户 × 三类账单 | `wxmc.jobs.reconcile-cron` |
| 报表预聚合 | `0 30 7 * * *` | 全商户 | `wxmc.jobs.report-cron` |
| 审计链校验 | `0 0 3 * * *` | 单日窗口 ≤ 10000 条 | `wxmc.jobs.audit-chain-cron` |
| 平台证书全量刷新 | `0 30 3 * * *` | 已缓存渠道的全部商户 | `wxmc.wechat.pay.platform-cert-refresh-cron` |

共 **10 个任务**（`ScheduledJobs`），其中 5 个是固定延迟、5 个是 cron。

**重要限制（如实说明）**：这些任务用 `@Scheduled` 实现，**没有分布式调度**。
- 单机部署：正确。
- 多实例部署：会重复触发。对账本身幂等（已成功/进行中的批次会跳过），但**账单下载接口有频率限制**，
  重复下载会触发渠道限流；审计链校验重复跑只浪费 CPU；补偿类任务重复跑无害但浪费。
  → 多实例必须加分布式锁或换 XXL-Job（`ScheduledJobs` 类注释已写明这一点）。
- `wxmc.jobs.enabled=false` **会**关掉全部任务（`ScheduledJobs` 上有 `@ConditionalOnProperty`，`matchIfMissing=true`）——`dev` 档就是这么关的。

---

## 3. 容量估算模型

### 3.1 峰值 QPS

\[
QPS_{peak} = \frac{D \times k}{T_{active}} \times S
\]

- \(D\) 日均交易笔数，\(k\) 峰值系数（3–5），\(T_{active}\) 有效交易秒数，\(S\) 安全余量（2–3）

示例：日均 10 万笔、峰值系数 4、集中在 4 小时、余量 3 倍

\[
QPS_{peak} = \frac{100000 \times 4}{4 \times 3600} \times 3 \approx 83 \Rightarrow \text{按 100 QPS 设计}
\]

### 3.2 存储

单笔订单含索引约 **2KB** → 10 万笔/天 ≈ **200MB/天 ≈ 73GB/年**（不含日志与账单）。
账单原文件另算：三类账单 × 商户数 × 日期，压缩后通常为订单量的 5%–10%，建议按 20GB/年/10 万笔/天 预留。

### 3.3 回调洪峰的口径要单独算

回调不是「按交易量线性」的：微信在失败时会**重试**（最多多次，间隔递增），
且 `parseNotify` 失败会返回非 200 触发重试。所以回调入口的容量要按 **交易笔数 × 2~3 倍** 估：

\[
QPS_{callback} \approx \frac{D \times k}{T_{active}} \times 3
\]

对应 10 万笔/天 → 约 250 QPS 的回调落库能力。本项目回调落库只做
「限大小 → 验签解密 → 幂等 INSERT → 入队 → 200」，目标 P99 ≤ 50ms（企划书 12.1）。

---

## 4. 关键路径优化

### 4.1 下单（目标 P99 ≤ 800ms，含微信往返）

`OrderApplicationService.createOrder` 严格三步，**绝不把外部 HTTP 放进事务里**：

```
① 本地事务建单（CREATED）→ 提交         ← 唯一索引 uk_out_trade_no 兜住重复
② 事务外调用渠道 prepay（微信 APIv3）
③ 迁移到 PAYING，返回 prepay_id / code_url
```

- 渠道**可重试失败**：本地单保留 `CREATED`，返回「支付通道暂时不可用，订单已创建，可稍后重新发起支付」
  （`PrepayView.status=CREATED`、`prepayId=null`）——这就是「钱扣了单丢了」的反面。
- 渠道**不可重试失败**：`markPayFailed` → 抛 `30006 ORDER_CHANNEL_ERROR`。
- 订单默认有效期 2 小时（与 `prepay_id` 生命周期一致），过期后 `reprepay` 会被 `30007 ORDER_CLOSED` 拒绝。
- 重复拉起走 `POST /{outTradeNo}/reprepay`，每次重新下单取新 `prepay_id`（**禁止复用旧凭证**）。

### 4.2 回调（落库 P99 ≤ 50ms，业务 P99 ≤ 3s）

`CallbackApplicationService.ingest` 只做四件事，**不查业务库、不改单、不发通知**：

```
限大小(64KB) → 验签+验时间戳窗口+解密 → 幂等 INSERT notify_log → 入队 → 200 {"code":"SUCCESS"}
```

- 幂等靠 `notify_log.uk_notify_dedup`（`dedup_key = eventType:业务单号:通知id`）；
  唯一键冲突直接回「重复通知，已忽略」并让微信停止重试。
- 异步侧由 `NotifyProcessingService` 消费：幂等命中 → `DUPLICATE`；订单不存在 → `FAIL` 且**不重试**（等次日对账 D01 补录）；
  临时异常 → 保持 `PENDING`，由补投任务处理。
- 失败一律非 200（`CallbackController` 统一 401），让微信重试——**重试在这里是好事**：可能只是我们的证书缓存没刷到。

### 4.3 看板（禁止实时聚合业务表）

- 历史（T-1 及更早）：查预聚合表 `report_daily`（`ReportApplicationService.dailyRange`）。
- 今天：`LiveMetricsCache` 累加器（`snapshot(merchantKey, storeId, today)`）——**该端口当前无实现**，
  因此今日指标目前是 0，页面仍可打开。
- 口径唯一实现：`ReportMetrics`，页面/导出/API 都从它取数（见 [对账与审计设计](audit.md#7-报表口径定义唯一实现-reportmetrics)）。

### 4.4 对账（100 万行 ≤ 30min，内存 < 2GB）

- 逐行流式读账单（`reconcile.streamStagingRows`）+ 本地侧 `streamLocalOrders`/`streamLocalRefunds`，
  两路按单号**归并比对**，差异每 1000 条批量落库（`DIFF_BATCH_SIZE = 1000`）。
- **永不 `load` 全表到内存**，见 [ADR-0005](adr/0005-streaming-reconcile.md)。
- 完整性校验先行：文件末尾汇总行与解析结果不一致 → 整批 `FAILED`，不拿半份账单去比。

### 4.5 分页（禁止大偏移）

- 全部游标分页：`ORDER BY id DESC` + `id < cursor`（`CursorCodec`，keyset）。
- 多取一条判断「有没有下一页」，不额外发 `COUNT(*)`。
- 单页上限 `MAX_PAGE_SIZE = 200`；接口层再夹紧（订单/退款 100、审计 200、商户 500）。
- 游标是 base64url 不透明串（`i:<id>`），同时兼容明文数字，格式非法 → `10001 参数不合法`（不静默忽略）。

---

## 5. 三档规模配置

| 档位 | 日均笔数 | 峰值 QPS | 配置 | 说明 |
|---|---|---|---|---|
| 小型 | 1 万 | 20 | 2C4G / MySQL 同机 | 单机 Docker Compose，MySQL 与 Redis 同机（可关 Redis，见 `wxmc.redis.enabled`） |
| 中型 | 10 万 | 100 | 4C8G / MySQL 独立 4C8G | 应用 2 实例 + Nginx；Hikari 20–30 |
| 大型 | 100 万 | 600 | 8C16G × 2 / MySQL 8C16G 主从 + Redis | 读写分离 + 归档 + OLAP，**需要额外开发**（见下） |

**诚实说明三档的落地程度**：

| 能力 | 小型 | 中型 | 大型 |
|---|---|---|---|
| 单机部署 | 代码支持（`docker-compose` 待补） | 代码支持（多实例 + Nginx） | 代码支持 |
| 关闭 Redis 降级 | ✅ `wxmc.redis.enabled=false` → `InMemoryInfraConfiguration`（单实例语义） | 可只用于幂等/锁 | 同左 |
| 读写分离 | 不需要 | 可选 | 需要：**未实现**（单一 `DataSource`，无 `AbstractRoutingDataSource`） |
| 分库分表 | — | 不需要 | 未实现（单表 > 5000 万行或 200GB 才需触发） |
| 归档到 `payment_order_history` | — | 可选 | **未实现**（无归档任务、无历史表） |
| OLAP（ClickHouse/Doris） | — | — | **未实现**（当前报表走预聚合表，够用到百万级/天） |
| Elasticsearch | — | — | **未实现**（订单检索走 MySQL 索引 + 游标分页） |

---

## 6. 单点清单与容灾分级

### 6.1 单点清单

每一行都要能回答：**它挂了会怎样？多久能切？切换会不会丢数据？**

| 单点 | 影响 | 现状 | 消除方式 |
|---|---|---|---|
| Nginx / 负载均衡 | 全站不可用 | 单实例（部署脚本待补） | 双实例 + 云 LB / Keepalived VIP |
| 应用实例 | 部分请求失败 | 可水平扩容（无状态） | ≥ 2 实例 + `/actuator/health/readiness` |
| MySQL 主库 | 全部写失败 | 单实例（默认） | 主从 + 半同步，或 MGR 自动选主；RPO ≤ 5min 靠 binlog |
| Redis | 缓存/锁/幂等失效 | **可选且已降级**：`wxmc.redis.enabled` 生效；Redis 挂掉自动退化到进程内实现（`RedisInfraConfiguration` 内部持有兜底实例） | Cluster 或哨兵 + 多副本；不可用时不丢功能，但**多实例的幂等/锁会退化为单实例语义** |
| 回调异步队列（`EventQueue`） | 回调「已落库但没处理」 | `RedisEventQueue` / `InMemoryEventQueue`（后者仅单实例） | Redis 三副本；兜底靠 `notify_log` pending 扫描补投 |
| 账单文件存储（`BillStorage`） | 对账无法留存/复核 | `LocalFileBillStorage`，默认 `./data/bills`（**必须挂持久卷**） | 换对象存储实现即可（端口隔离），并对目录做跨区备份 |
| 定时任务调度 | 对账/补偿不跑 | 单实例 `@Scheduled` | 多实例需分布式调度（XXL-Job）或分布式锁 |
| DNS | 全站不可达 | 由使用方负责 | 多线路解析 + TTL 合理 |
| TLS 证书 | 全站握手失败 | 由使用方负责 | 自动续期 + 30/7/1 天到期告警（`CertAlert.expiryAlertLevel`） |
| 微信 APIv3 | 支付不可用 | 外部依赖 | 熔断降级 + 只读可用（查单/列表/对账不受影响） |
| KEK（信封加密主密钥） | 历史密文永久不可解 | 环境变量单版本 | 多版本并存 `WXMC_KEK_ID_<版本>` + 轮换流程（见 [安全设计](security.md#32-信封加密与-kek-轮换)） |

### 6.2 容灾分级

| 级别 | 能力 | RTO | RPO | 适用档位 |
|---|---|---|---|---|
| L1 | 单机备份 | 4h | 24h | 小型 |
| L2 | 同 AZ 多实例 + 主从 | 30min | 5min | 中型 |
| L3 | 同城双活（跨 AZ） | < 1min | ≈ 0 | 大型 |
| L4 | 异地多活 | < 1min | ≈ 0 | 平台型 |

**本项目代码本身只保证「应用无状态 + 幂等 + 可重放」这三件事**，L2/L3 依赖你的基础设施选型。
备份/恢复演练的落地清单见 [部署手册 · 备份与恢复](deployment.md#5-备份与恢复)。

### 6.3 降级预案

| 故障 | 降级动作 | 用户感知 | 代码是否支持 |
|---|---|---|---|
| 微信支付不可用 | 下单快速失败并提示「支付暂不可用」；只读功能（查单/列表/对账/报表）保持 | 无法支付，可查单 | ✅ `PrepayView.status=CREATED` + `30006` |
| 对账服务异常 | 停止对账，保留原文件；次日补跑（`runOne` 只跳过 SUCCESS/RUNNING 的批次，FAILED 会重跑） | 无感知 | ✅ |
| 队列积压 | 扩容消费者；必要时丢弃通知类消息 | 通知延迟 | ✅ `EventQueue`（Redis）/ 单实例可换 `InMemoryEventQueue` |
| DB 主库故障 | 切从库，只读降级 15 分钟 | 短时无法下单 | ⚠️ 需基础设施能力 |
| Redis 全挂 | 自动退化：幂等/锁/队列/看板累加器走进程内实现；限流仍在应用层 | 页面略慢，**多实例幂等失效** | ✅ 已实现（`RedisInfraConfiguration`），但需注意多实例语义 |

---

## 7. 观测与值班

**指标名是对外契约**——`deploy/prometheus/rules/wxmc-alerts.yml` 按名字抓，改名等于让告警静默失效
（完整契约与"为什么 `wxmc_audit_chain_broken` 是快照"见 [部署手册 · 指标契约](deployment.md#65-指标契约prometheus-告警依赖这些名字)）。

| 指标（契约名） | 含义 | 告警阈值 | 数据来源 |
|---|---|---|---|
| `wxmc_pay_success_rate` | 近 15 分钟支付成功率（%） | < 95% 持续 5min → P1 | 业务打点（`/actuator/prometheus`，仅内网） |
| `wxmc_callback_fail_rate` | 近 15 分钟回调处理失败率（%） | > 1% → P1 | `notify_log.process_result` |
| `wxmc_callback_pending_count` | 已落库未处理成功的回调条数 | 积压 → P2 | `notify_log`（`PENDING`） |
| `wxmc_reconcile_diff_count` | 未处理对账差异笔数 | > 0 → P2；> 10 → P1 | `reconcile_detail.status='OPEN'` |
| `wxmc_order_stuck_count` | `PAYING` 超 30 分钟 | > 10 → P2 | `findStuckPaying` |
| `wxmc_cert_expiring_count` | 30 天内到期证书数 | > 0 → P2 | `merchant_cert` |
| `wxmc_refund_pending_submit` | 待提交/待复核退款单数 | > 0 → P2 | `findPendingSubmit` |
| `wxmc_audit_chain_broken` | 1 = 断链（P0） | = 1 → P0 | 每日校验任务写 `AuditChainHealth` 快照 |

管理后台里也能直接看到这四个数：`GET /api/v1/system/health` 返回 `openDiffs`、`stuckOrders`、
`certAlerts`、`auditChain`——**让值班不必先打开 Grafana 才知道今天有没有资损风险**。

HTTP 指标已配好 SLO 直方图桶（`50ms,200ms,800ms,3s`），对应 [性能文档](performance.md) 的 SLO 表。

过滤后的访问日志、审计、响应体都带同一个 `trace_id`（`X-Trace-Id` 可透传），报障时能把
「用户的一次点击」与「后台的一条 SQL」对上。

---

## 8. 已知缺口（本文档范围内）

1. **无分布式调度**：多实例会重复触发定时任务（对账幂等，但会触发账单接口限流）；`wxmc.jobs.enabled` 只能整体开关。
2. **单 DataSource**：无读写分离、无分区、无归档、无 OLAP/ES（大型档需额外开发，见第 5 节）。
3. **无熔断**：微信 API 抖动时靠"快速失败 + 限流"兜，没有自动熔断/半开探活（见 [性能文档](performance.md#5-稳定性防护实现了哪些没实现哪些)）。
4. **压测未执行**：本文档所有 SLO 都是**设计目标**而非实测值，见 [性能文档](performance.md#6-已知未完成的压测诚实清单)。

## 9. 质量基线（CI 实测，非估算）

| 项 | 数值 |
|---|---|
| 服务端测试 | **587 个全通过**（最新 CI，`mvn -B verify`）；按模块 `@Test` 标注：domain 70 / application 207 / persistence 127 / wechat 130 / web 20 / bootstrap 11（参数化展开后合计更大） |
| 行覆盖率 | domain **77.3%**、application **96.2%**、persistence **85.6%**、wechat **85.4%**（最近一次 CI 报告值） |
| 门禁 | Checkstyle（warning 即失败）+ JaCoCo（domain/application ≥70%，domain 分支 ≥60%）+ `-Pdeep-audit` 启 SpotBugs |
| 冒烟 | `ApplicationSmokeTest` 起完整 Spring 上下文，断言未绑 MFA 的管理员被 403 + `10008` 挡住 |

> 这些数字来自 CI 运行；本文档编写环境无 JDK/Maven，未在本机复跑。
