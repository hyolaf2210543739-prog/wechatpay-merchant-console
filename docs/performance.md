# 性能与容量

> 这份文档回答什么问题：性能目标是多少、按什么公式估算容量、怎么压测、以及**哪些指标到现在还没实测过**。

---

## 0. 一句话现状

**本项目的所有性能数字都是「设计目标」，不是实测值。**
功能测试是齐的（`mvn -B verify` **587 个测试**全绿、前端 10 个测试文件全绿），
压测脚本也已就绪（`scripts/loadtest/`，k6 四场景 + 长稳），
但**没有一条性能数据**：脚本**从未在具备部署环境的机器上执行过**，`docs/perf/` 只有归档规范与占位说明。
详见第 6 节「已知未完成的压测」。

### 0.1 功能测试基线（已实测，CI）

| 模块 | 测试数 | 行覆盖率 |
|---|---|---|
| `pay-domain` | 77 | **77.3%** |
| `pay-application` | 207 | **96.2%** |
| `pay-adapter-persistence` | 127 | **85.6%** |
| `pay-adapter-wechat` | 146 | **85.4%** |
| `pay-adapter-web` / `pay-bootstrap` | 20 / 7 | — |
| 合计 | **587**（最新 CI；参数化用例会展开，故与 `@Test` 标注数不同） | 门禁：domain/application ≥70% |

前端：10 个测试文件全绿（金额/时间/错误码/权限指令/HTTP 单飞刷新/路由守卫/契约 Mock/集成冒烟）。
**功能测试的密度不代表性能**——下面 SLO 表里没有任何一项有实测数据。

---

## 1. SLO 表

| 指标 | 目标 | 口径 / 验证方式 | 当前状态 |
|---|---|---|---|
| 本地接口 P99 | ≤ 200ms | 订单查询、列表、看板；Prometheus `http.server.requests` 直方图桶 | ⬜ 未实测 |
| 下单接口 P99 | ≤ 800ms | 含微信 APIv3 往返（连接 5s / 读 15s 超时上限） | ⬜ 未实测 |
| 回调落库返回 P99 | ≤ 50ms | 只做验签 + 解密 + 单条 INSERT + 入队 | ⬜ 未实测 |
| 回调业务处理 P99 | ≤ 3s | 异步，不影响微信侧 | ⬜ 未实测 |
| 账单查询 P99（100 万行库） | ≤ 500ms | 游标分页（keyset） | ⬜ 未实测 |
| 对账任务（100 万行） | ≤ 30min | T+1 08:00 前完成；内存 < 2GB | ⬜ 未实测 |
| 页面首屏 | ≤ 2s（4G / 25 万行表） | 前端虚拟滚动 + 路由懒加载 | ⬜ 未实测（`web/` 已有虚拟滚动实现） |
| 核心链路可用性 | 99.9%（年停机 ≤ 8.76h） | 月度统计 | ⬜ 无生产数据 |
| RPO / RTO | 5min / 30min | 恢复演练（季度） | ⬜ 未演练 |
| 回调不丢失率 | 100%（落库即应答） | 对账差异数为 0 | ⬜ 未验证 |

SLO 直方图桶已配好（`application.yml`）：

```yaml
management.metrics.distribution.slo.http.server.requests: 50ms,200ms,800ms,3s
```

四个桶正好对应上表的 50ms（回调落库）、200ms（本地接口）、800ms（下单）、3s（异步业务）——
**指标采集是就绪的，缺的是压测数据**。

---

## 2. 容量估算

### 2.1 峰值 QPS 公式

\[
QPS_{peak} = \frac{D \times k}{T_{active}} \times S
\]

- \(D\) 日均交易笔数 ｜ \(k\) 峰值系数（3–5）｜ \(T_{active}\) 有效交易秒数 ｜ \(S\) 安全余量（2–3）

| 档位 | D（日均笔数） | k | T_active | S | QPS_peak | 设计值 |
|---|---|---|---|---|---|---|
| 小型 | 1 万 | 3 | 4h | 2 | ≈ 4.2 | **20** |
| 中型 | 10 万 | 4 | 4h | 3 | ≈ 83 | **100** |
| 大型 | 100 万 | 4 | 4h | 3 | ≈ 833（工程上按 600 收敛） | **600** |

示例（中型，企划书 12.2 原例）：

\[
\frac{100000 \times 4}{4 \times 3600} \times 3 \approx 83 \Rightarrow \text{按 100 QPS 设计}
\]

### 2.2 存储

| 项 | 估算 |
|---|---|
| 单笔订单含索引 | ≈ 2KB |
| 10 万笔/天 | ≈ 200MB/天 ≈ **73GB/年**（不含日志与账单） |
| 账单原文件（三类 × 商户数 × 天数） | 约订单量的 5%–10%，建议按 20GB/年 预留（10 万笔/天口径） |
| 审计日志 | 每条约 0.5–1KB；按人均 500 次操作/天 × 20 人 ≈ 10MB/天 ≈ 3.6GB/年 |

### 2.3 回调侧要单独算

回调不是线性放大的：微信失败会重试，且我们失败时返回非 200 会触发重试。
回调入口容量按 **交易 QPS × 2~3** 估（10 万笔/天 → 约 250 QPS 落库能力）。

### 2.4 并发与连接

- Tomcat 线程 200（`WXMC_TOMCAT_MAX_THREADS`）
- Hikari 连接池 24（`WXMC_DB_POOL_SIZE`，`CPU×2+磁盘数`）
- **DB 连接是真实瓶颈**：若平均单请求占用连接 5ms，24 连接理论上限约 4800 QPS；
  但下单/退款路径在事务内做 `SELECT ... FOR UPDATE`，**热点订单会把连接串行化**，
  所以按 100–600 QPS 设计时连接池够用，压力测试要专门观测 `hikaricp_connections_pending`。

---


### 已实测：对账引擎 100 万行归并

`pay-domain` 的 `ReconcileEngineScaleTest` 用**惰性迭代器**生成两侧各 100 万行，
在 CI 上实测：

| 项 | 结果 |
|---|---|
| 100 万行流式归并耗时 | **约 0.6 s**（本机 macOS arm64 / JDK 17） |
| 内存 | 与行数无关（迭代器逐行推进，不构造 List） |
| 差异定位 | 注入 D01（长款）/D02（短款）/D03（金额不符）各 1 条，全部被精确分类 |

**这条证据只覆盖"比对算法"**：账单下载、编码解析、数据库读取与 staging 落库都未包含，
因此企划书 12.1 的"对账 100 万行 ≤ 30min"仍属设计目标（端到端需 fixture 通道 + 真实 MySQL，见
`scripts/loadtest/README.md`）。

## 3. 压测方案

### 3.1 场景与通过标准

| 场景 | 负载 | 通过标准 | 关注点 |
|---|---|---|---|
| 下单 | 100 QPS × 10min | P99 ≤ 800ms，错误率 < 0.1% | 微信 API 往返（压测时应 Mock 渠道） |
| 订单查询 | 200 QPS × 10min | P99 ≤ 200ms | 游标分页 + 索引命中 |
| 回调突发 | 500 QPS × 2min | 零丢失，落库 P99 ≤ 50ms | `notify_log` 唯一键冲突率、入队失败率 |
| 对账 | 100 万行单批 | ≤ 30min，内存 < 2GB | 流式归并是否真流式（不要 `-Xmx` 骗自己） |
| 长稳 | 50 QPS × 24h | 无内存泄漏，GC 正常 | 堆增长、连接泄漏（`leak-detection-threshold: 20s` 会打日志） |

工具：**k6**（推荐，脚本可进仓库）或 JMeter。**每次大版本发布前必跑**，结果归档到 `docs/perf/`（目录待创建）。

### 3.2 脚本位置（当前为空，待补）

| 文件 | 用途 | 状态 |
|---|---|---|
| [`scripts/loadtest/README.md`](../scripts/loadtest/README.md) | 使用说明、前置（只读令牌/k6 安装）、指标口径 | ✅ 已就绪 |
| `scripts/loadtest/order-query.js` | k6：订单查询 200 QPS × 10min | ✅ 已就绪，⬜ 未执行 |
| `scripts/loadtest/order-create.js` | k6：下单 100 QPS × 10min（需真实/沙箱商户） | ✅ 已就绪，⬜ 未执行 |
| `scripts/loadtest/callback-flood.js` | k6：回调 500 QPS × 2min | ✅ 已就绪，⬜ 未执行 |
| `scripts/loadtest/soak.js` | k6：长稳 50 QPS × 24h | ✅ 已就绪，⬜ 未执行 |
| `scripts/loadtest/reconcile-1m.js` | 对账 100 万行（≤30min、内存 <2GB） | ⬜ **README 提到但文件缺失**（见第 6 节） |
| `scripts/loadtest/seed-data.sql` | 造数（订单/退款/账单 staging） | ⬜ 待建 |
| [`docs/perf/`](perf/README.md) | 压测报告归档（`YYYY-MM-DD/` + 五份 JSON + 结论） | ✅ 目录与规范已建，⬜ 无实测报告 |

> **诚实提示**：脚本已就绪但**一次都没跑过**。`deploy/docker-compose.yml` 起栈后即可作为压测目标环境
> （`--profile monitoring` 带 Prometheus，压测时盯 `http_server_requests_*` 与 `hikaricp_connections_pending`），
> 结果按 `docs/perf/README.md` 的规范归档。压测**不要用超级管理员令牌**（避免审计被压测噪音淹没）。

### 3.3 压测环境要求

1. **不要压生产**，也不要用真商户号（会被微信限流、且产生真实资金流）。
2. 渠道必须 **Mock**：`PayChannel` 是接口，写一个 `MockPayChannel` 注入 `ChannelRegistry` 即可；
   否则 800ms 的 P99 目标测的是微信而不是我们。
3. 数据库规模要接近目标：至少 100 万条 `payment_order`、100 万行 staging，否则索引用不上、结论不成立。
4. 观测项：`http.server.requests`（P50/P95/P99）、`hikaricp_connections_*`、`jvm_gc_*`、
   `process_resident_memory_bytes`、慢查询日志（阈值 200ms）。
5. **对账必须单独跑**并盯内存：`-Xmx2g` 下跑 100 万行，若 OOM 说明"流式"没做到。

---

## 4. 关键路径优化清单（代码已实现的部分）

| 路径 | 措施 | 代码 |
|---|---|---|
| 下单 | 本地事务建单 → **事务外**调微信 → 更新 `PAYING`，避免长事务持有连接等 HTTP | `OrderApplicationService.createOrder` |
| 回调 | 只「限大小 → 验签解密 → 单条 INSERT → 入队 → 200」，**不查业务库** | `CallbackApplicationService.ingest` |
| 看板 | 历史查预聚合 `report_daily`，今日查累加器；绝不 `SELECT SUM() FROM payment_order` | `ReportApplicationService` |
| 对账 | 逐行流式 + 每 1000 条批量写差异；完整性校验先行 | `ReconcileApplicationService`、`ReconcileEngine` |
| 列表 | 游标分页（`id < cursor`，keyset），多取一条判断下一页，不发 `COUNT(*)` | `CursorCodec`、`JdbcPaymentOrderRepository` |
| 渠道客户端 | 按商户缓存 `PayChannel`（TTL 10 分钟），避免每笔支付重新解析私钥 PEM（密码学运算） | `WechatChannelRegistry` |
| 凭据 | 分布式锁 + 双重检查刷新 `access_token`，提前 5 分钟刷新 | `AccessTokenManager` |
| 定时任务 | 全部有界批处理（200/100/50 条）+ 独立异常隔离，避免一个任务拖死调度线程 | `ScheduledJobs`、`MaintenanceApplicationService` |
| 响应压缩 | gzip（JSON/HTML/CSS/JS/CSV，≥1KB） | `server.compression.*` |
| 前端 | 路由懒加载、ECharts 按需引入、`manualChunks` 拆包、>200 行虚拟滚动、游标分页触底加载 | `web/src`、`web/vite.config.ts` |

### 4.1 索引（决定 P99 的地方）

关键索引（`V1__init_schema.sql`，与企划书附录 B 对应）：

| 表 | 索引 | 用途 |
|---|---|---|
| `payment_order` | `uk_out_trade_no` | 幂等与单号查询 |
| `payment_order` | `idx_order_merchant_time(merchant_id, created_at)` | 商户维度列表 |
| `payment_order` | `idx_order_status_time(status, created_at)` | 查单补偿扫描（`PAYING`） |
| `payment_order` | `idx_order_store_time(store_id, created_at)` | 门店维度 |
| `payment_order` | `idx_order_paid_at(paid_at)` | 报表聚合 |
| `payment_order` | `uk_transaction_id` | 渠道单号反查 |
| `refund_order` | `uk_out_refund_no` / `idx_refund_order(payment_order_id)` / `idx_refund_status_time` | 幂等 / 关联 / 待提交扫描 |
| `notify_log` | `uk_notify_dedup` / `idx_notify_pending(process_result, received_at)` | 幂等 / 补投扫描 |
| `reconcile_detail` | `idx_diff_batch_code` / `idx_diff_status(status, asset_loss_risk)` | 差异列表 / 未处理统计 |
| `audit_log` | `idx_actor_time` / `idx_resource` / `idx_audit_time` / `idx_audit_hash` | 审计检索 / 链校验 |
| `report_daily` | `uk_report_dim(merchant_id, store_id, stat_date)` | 看板 |
| `mp_user` | `uk_appid_openid` | 用户唯一性 |

> 慢查询阈值：**200ms**。上线后请把 MySQL `long_query_time=0.2` 打开，
> 并把 `idx_*` 的命中率纳入周报——这是最便宜的 P99 优化。

---

## 5. 稳定性防护（实现了哪些、没实现哪些）

| 机制 | 要求 | 实现 | 状态 |
|---|---|---|---|
| 超时 | 微信连接 5s / 读 15s；DB 连接 3s；Redis 1s | `WechatPaySettings`、Hikari `connection-timeout`、`spring.data.redis.timeout` | ✅ |
| 重试 | 仅幂等操作；退避 + 抖动；最大 3 次 | 仅任务级重试（回调补投、退款补提交、查单补偿），**无统一重试框架** | ⚠️ 部分 |
| **熔断** | 窗口 20 次且失败率 > 50% → 熔断 30s → 半开 5 探针 | **未实现**（无 resilience4j 依赖）；当前靠"快速失败 + 限流"兜，见下方说明 | ⬜ |
| 降级 | 微信不可用时只读可用、下单快速失败、回调照常入队 | 下单快速失败 ✅（`30006`）；回调照常落库 ✅；**只读降级需 DB 能力** | ⚠️ 部分 |
| 限流 | 网关 IP 级 + 应用接口级 | 应用层 IP 令牌桶 ✅（三层阈值）；网关层 ✅ `deploy/nginx.conf` 三档 `limit_req`（未真机验证） | ✅ |
| 隔离 | 回调网关独立部署 | ✅ compose 里 `/notify/` 走**独立 server 块 + 独立域名**（`WXMC_NOTIFY_DOMAIN`）+ 独立限流（未真机验证） | ✅ |
| 有界处理 | 所有批量任务有上限 | ✅ `ScheduledJobs` 全部带 limit | ✅ |
| 优雅停机 | 摘流量 → 排空 → 退出 | `server.shutdown: graceful` + 30s | ✅ |

> **熔断未实现这件事会影响"微信 API 抖动"时的表现**：当前的做法是让请求直接失败
> （`ChannelException.retryable=true` → 本地单保留 `CREATED`），
> 单片故障时能靠限流兜住，但**无法自动"快速失败 + 定时探活"**。
> 建议 M2 内测前补一个轻量熔断（可以是手写的 20 行状态机，不必引框架）。

---

## 6. 已知未完成的压测（诚实清单）

| 项 | 状态 | 影响 |
|---|---|---|
| 任何形式的压测执行 | ⬜ **未跑过** | 本文档所有 SLO 数字都未经实测，不能作为容量承诺 |
| 压测脚本（k6） | ✅ 已编写 4 个场景 + 长稳（`scripts/loadtest/`）；⬜ **从未执行** | 脚本可用，但没有结果；`reconcile-1m.js` 文件缺失（README 已列） |
| 造数脚本（100 万订单/100 万行账单） | ⬜ 未编写 | 无法验证索引与流式对账 |
| 对账 100 万行内存峰值 | ⬜ 未测 | "流式"是否真流式未经验证 |
| 回调 500 QPS 突发 | ⬜ 未测 | 唯一键冲突率、入队失败率未知 |
| 24h 长稳 | ⬜ 未测 | 内存泄漏、连接泄漏未验证 |
| 前端首屏 P99（4G / 25 万行） | ⬜ 未测（有 Lighthouse 手工基线可补） | 首屏目标 ≤2s 未验证 |
| 数据库慢查询基线 | ⬜ 未采集 | 索引是否够用未验证 |
| 压测报告目录 `docs/perf/` | ✅ 目录 + 归档规范 + 占位说明已建；⬜ 无任何实测报告 | 无归档数据 |

**为什么必须补**：企划书 22.3 把"压测达到 NFR 指标"列为 MVP 发版硬门槛之一。
现在的状态是「设计合理、代码就位、未经验证」——请不要把本页的 SLO 表当成承诺向外发布。

---

## 7. 下一步（建议顺序）

1. 补 `deploy/docker-compose.yml`，让压测环境可一键起（否则每次都手工搭）。
2. 写 `MockPayChannel` + `scripts/loadtest/order-create.js`，先跑通 100 QPS 下单，
   确认 P99 是否真的在 800ms 内（这一步通常会发现连接池或索引问题）。
3. 造 100 万行数据跑对账，盯 `-Xmx2g` 下的内存曲线。
4. 回调突发 500 QPS：重点看 `notify_log` 插入延迟与唯一键冲突。
5. 结果写进 `docs/perf/YYYY-MM-DD-<机器规格>.md`，并把本页状态列改成 ✅ + 实测值。
