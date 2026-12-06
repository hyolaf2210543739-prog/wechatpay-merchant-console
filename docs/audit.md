# 对账与审计设计

> 这份文档回答什么问题：怎么保证"任何一分钱都能解释清楚它从哪来、到哪去、谁动过"——三层核对、对账九步、差异码矩阵、四道闸、审计哈希链、报表口径。

资金系统区别于普通后台的根本：普通系统"数据不对就改"，资金系统必须做到**每一分钱可解释**。
本章所有内容都能在代码里找到落点，找不到的会明确标注「未实现」。

---

## 1. 三层核对模型

| 层 | 时机 | 手段 | 解决的问题 | 代码落点 | 状态 |
|---|---|---|---|---|---|
| 实时核对 | 秒级 | 主动查单：`PAYING` 超 **60 秒**未终态即查 | 回调丢失、网络抖动 | `MaintenanceApplicationService.queryStuckOrders`（`STUCK_THRESHOLD = 60s`，每 60 秒一轮，单次 100 笔） | ✅ |
| 准实时核对 | 分钟级 | 回调结果与查单结果比对 | 状态不一致 | `NotifyProcessingService` 与 `applyQueryResult` **共用同一状态机**，靠 `PaymentOrder.markPaid` 的幂等（重复事件返回 `Optional.empty()`）收敛 | ⚠️ **共用状态机 = 收敛**，但没有"独立的双向比对任务" |
| 日终核对 | T+1 | 三类账单全量三方比对 | 全部历史差异、资损 | `ReconcileApplicationService` + `ReconcileEngine` | ✅（资金账单只做完整性校验，见第 4 节） |

**任一层发现不一致 → 自动生成差异工单，不允许"静默修正"。**
代码纪律：`ReconcileEngine` 只产出差异、**绝不改单**；修正动作由应用层按差异码白名单执行并逐条留痕。

> **与企划书的差异（需 lead 决策）**：企划书 13.1 写的是"`PAYING` 超 60s 查一次，**指数退避至 10min**"，
> 而代码是**固定 60 秒扫描 + 单次 100 笔上限**（没有按订单维度退避）。
> 后果：长期悬挂的订单会被反复查（每 60s 一次），微信查单接口压力偏大。
> 建议补：按 `payment_order.version` 或新增 `query_attempts` 字段实现退避。

---

## 2. 对账流程（九步，逐步对应代码）

| # | 步骤 | 代码 | 说明 |
|---|---|---|---|
| 1 | **02:00 下载 T-1 三类账单** | `ScheduledJobs.reconcileDaily`（cron `0 0 2 * * *`）→ `ReconcileApplicationService.runDaily` → `PayChannel.downloadBill` | `BillType`：`TRADE`(`/v3/bill/tradebill`)、`REFUND`(`/v3/bill/refundbill`)、`FUND`(`/v3/bill/fundflowbill`) |
| 2 | **完整性校验**：文件末尾汇总行 ↔ 解析结果 | `ReconcileEngine.verifyBillCompleteness` | 不一致 → 批次 `FAILED` + 抛 `50003 BILL_SUMMARY_MISMATCH`，**不生成差异工单** |
| 3 | **原文件留存** + SHA256 | `reconcile_batch.file_hash`、`reconcile_bill_file`（`sha256`/`storage_path`/`size_bytes`）、`BillStorage.store` | ⚠️ `BillStorage` 端口**尚无实现**（设计中读 `wxmc.storage.bill-dir`） |
| 4 | **解析入 staging 表**，不做业务判断 | `reconcile_staging`（`line_no`/`out_trade_no`/`amount`/`refund_amount`/`trade_state`…） | 原文件行号保留，便于事后定位 |
| 5 | **三方比对** | `ReconcileEngine.comparePayments` / `compareRefunds` | 渠道账单 ↔ 本地单，按 `out_trade_no` / `out_refund_no` **升序流式归并** |
| 6 | **差异分类写入 `reconcile_detail`** | `ReconcileApplicationService.compare`（每 1000 条批量写，`DIFF_BATCH_SIZE = 1000`） | 差异码 D01~D07，`asset_loss_risk` 标记 |
| 7 | **生成对账报告** | `GET /api/v1/reconcile/batches/{id}/report`（CSV，含 BOM + 公式注入防护） | 批次汇总行 + 差异明细两部分；PDF/Excel 未实现（仅 CSV） |
| 8 | **人工处理 + 留痕** | `POST /api/v1/reconcile/batches/{batchId}/diffs/{diffId}/handle` → `handleDiff` | 写 `handling_action`/`handled_by`/`handled_note`/`handled_at` + 审计 `RECONCILE_HANDLE` |
| 9 | **关闭并归档**，未处理次日挂起并升级告警 | 差异状态 `OPEN` → `HANDLED`/`IGNORED` | ⚠️ **"批次归档到冷存储 / 未处理差异次日自动升级告警"未实现**（当前靠 `reconcile_detail.idx_diff_status` 查询 + 看板 `openDiffs` 展示） |

### 2.1 第 5 步的比对算法（为什么不是 HashMap 对齐）

`ReconcileEngine` 是**排序归并（sort-merge join）**：

- 两侧都要求按单号升序：本地侧走索引游标，渠道侧先落 staging 再 `ORDER BY out_trade_no` 读回；
- 内存只保留"当前同号分组"的渠道行 → **内存占用与账单行数无关**；
- 同号分组内独立产出三类差异：渠道重复行（D07）、金额不符（D03）、状态不符（D04）。

详见 [ADR-0005](adr/0005-streaming-reconcile.md)。

---

## 3. 差异码处理矩阵（D01~D07，与代码白名单严格一致）

差异码定义在 [`DiffCode`](../server/pay-domain/src/main/java/io/github/wxmc/domain/reconcile/DiffCode.java)，
处理动作定义在 [`ReconcileDiffAction`](../server/pay-application/src/main/java/io/github/wxmc/application/support/ReconcileDiffAction.java)，
**每个差异码允许哪些动作由 `ReconcileApplicationService.allowedActions()` 白名单强制**（后端校验，不靠前端隐藏按钮）。

| 差异码 | 类型 | 含义 | `assetLossRisk` | `autoFixable` | **允许动作（代码白名单）** | 动作效果 |
|---|---|---|---|---|---|---|
| **D01** | 长款 | 渠道有、本地无 | `false` | `true` | `REBUILD_ORDER` / `FREEZE` / `IGNORE` | `REBUILD_ORDER` 按渠道金额补录订单：`status=PAID`、`paidAmount=channelAmount`、`feeRateBp=0`、来源 `RECONCILE`，并写 `order_state_log`（`CREATED→PAID`, `PAY_SUCCEEDED`）；单号已存在则 `30002 ORDER_DUPLICATED` |
| **D02** | 短款 | 本地有、渠道无 | `true` | `false` | `FREEZE` / `IGNORE` | 仅冻结待人工核查（**代码未实现"主动查单后关单并标 PHANTOM"**） |
| **D03** | 金额不符 | 两边金额不一致 | `true` | `false` | `FREEZE` / `IGNORE` | **禁止自动修正**（金额不符也可能是账单汇总行与解析结果不一致，此时批次直接 `FAILED`） |
| **D04** | 状态不符 | 本地状态与渠道不一致 | `false` | `true` | `SYNC_STATUS` / `IGNORE` | 以渠道为准 `markPaid(channelAmount, channelTxnId, RECONCILE)`；本地已是"已付类"状态则直接返回 |
| **D05** | 退款差异 | 本地退款单在渠道账单中不存在（或反向） | `true` | `false` | `FREEZE` / `IGNORE` | 仅冻结（**代码未实现"主动查退款单，必要时重发"**） |
| **D06** | 手续费不符 | 手续费与费率表不一致 | `true` | `false` | `FREEZE` / `IGNORE` | ⚠️ **当前没有任何代码产出 D06**：资金账单分支直接返回空结果（见第 4 节） |
| **D07** | 重复记录 | 同一单号多条 | `false` | `true` | `MARK_DUPLICATE` / `IGNORE` | 标记重复（保留最早） |

**两条铁律**：

1. **所有修正都以"新增冲正/补录记录"实现，绝不 `UPDATE` 原始记录。**
   所以 `ReconcileDiffAction` 里**刻意没有**"直接改本地金额"这种动作——否则对账会从"找钱"退化成"改账"。
2. `IGNORE`（结案）**必须填理由**，否则 `10001` 参数不合法。
3. 已处理（非 `OPEN`）的差异不能重复处理 → `50006 RECONCILE_ALREADY_CLOSED`。

> **与企划书的差异（需 lead 决策）**：
> ① 企划书 D02 要求"主动查单确认；确无则关单并标 `PHANTOM`"，代码只给 `FREEZE`/`IGNORE`；
> ② 企划书 D05 要求"主动查退款单，必要时重发"，代码只给 `FREEZE`/`IGNORE`；
> ③ `DiffCode.autoFixable` 对 D01/D04/D07 为 `true`，但**没有任何自动处置任务**在跑（`autoFixable` 目前只是展示字段）。
> 这些是"安全侧保守"的取舍（不自动动钱），但会让财务的手工工作量比企划书预期高。

---

## 4. 资金账单（FUND）的现状

`ReconcileApplicationService.compare` 里：

```java
if (billType == BillType.REFUND)      → engine.compareRefunds(...)
else if (billType == BillType.TRADE)  → engine.comparePayments(...)
else /* FUND */                       → new CompareResult(0,0,0,0,0,0);   // 只做完整性校验与留存
```

**结果**：资金账单会下载、校验完整性、留存原文件、记 SHA256，但**不做逐笔手续费/结算比对**，
因此 **D06（手续费不符）永远不会被产出**，报表里的 `fee_amount` 用的是"本地按费率逐笔计算"的值
（`Rate.feeFor`，见第 7 节），没有与渠道实际扣费核对。

这是 P0 范围内**已知未完成项**（企划书 22.3 要求"对账支持交易/退款/资金三类账单"——
现状是"三类都下载并留存，两类做逐笔比对"）。补法建议：解析资金账单的手续费列到 staging，
再与 `payment_order.fee_amount` 逐笔比对，产出 D06。

---

## 5. 一致性四道闸（实现位置）

| 闸 | 防什么 | 实现位置（具体到类/表） | 状态 |
|---|---|---|---|
| **1. 唯一索引** | 重复建单 | `payment_order.uk_out_trade_no`、`refund_order.uk_out_refund_no`、`merchant_cert.uk_cert_serial`、`platform_cert.uk_platform_cert_serial`、`reconcile_batch.uk_batch_dim`、`report_daily.uk_report_dim`、`mp_user.uk_appid_openid` | ✅ |
| **2. 回调幂等** | 重复回调导致重复处理 | `notify_log.uk_notify_dedup`（`dedup_key = eventType:业务单号:通知id`）+ `JdbcNotifyLogRepository.insertIfAbsent` 返回空即"重复" → 直接 200；状态机侧二次幂等（`markPaid` 返回 `empty`） | ✅（Redis SETNX 双保险**未实现**，见 [安全文档](security.md#13-已知限制诚实清单)） |
| **3. 主动查单** | 回调丢失 | `MaintenanceApplicationService.queryStuckOrders`（60s 一轮，100 笔/次）→ `OrderApplicationService.applyQueryResult`；人工入口 `POST /api/v1/orders/{outTradeNo}/query` | ✅ |
| **4. 日终对账** | 以上全部漏网 | `ReconcileApplicationService.runDaily`（02:00）+ 差异工单 + `openDiffs` 监控 | ✅（资金账单比对未完成，见第 4 节） |

> **缺任何一道都会出现资损。** 这四条是 MVP 硬性验收项（企划书 13.4）。

---

## 6. 审计日志设计

### 6.1 表结构（`audit_log`，V1 迁移）

```sql
id BIGINT PK AUTO_INCREMENT,
trace_id CHAR(32) NOT NULL,           -- 与响应体、日志同一个 trace_id
actor_type VARCHAR(16),               -- USER / SYSTEM / API
actor_id VARCHAR(64),
action VARCHAR(64),                   -- AuditAction 枚举名（29 项）
resource_type VARCHAR(32),
resource_id VARCHAR(64),
before_json JSON, after_json JSON,    -- 只存业务差异字段
ip VARCHAR(45), user_agent VARCHAR(255),
result VARCHAR(16),                   -- SUCCESS / FAIL / DENIED
created_at DATETIME(3),
prev_hash CHAR(64),
hash CHAR(64) NOT NULL,
KEY idx_actor_time(actor_id, created_at), idx_resource, idx_audit_time, idx_audit_hash
```

**必审事件**：`AuditAction` 枚举共 29 项，包含登录/登出/登录失败、MFA 绑定解绑、改密、
角色与数据范围变更、商户新增/修改/启停用、证书导入/轮换/销毁、密钥解密、创建/关闭订单、人工改单、
退款发起/复核、账单下载、对账差异处理/批次关闭、数据导出、配置变更、审计链校验、限流触发、风控拦截。
**为什么用枚举**：否则"要不要审计"会变成每个开发者自由心证，最后一定漏。

`before_json`/`after_json` 只放业务差异字段，**禁止写完整密钥、完整手机号**（审计表长期留存且 WORM）。

### 6.2 哈希链算法

```
hash_n = SHA256( prev_hash_{n-1} + canonical_json(第 n 条除 id/prev_hash/hash 外的全部字段) )
链首：prev_hash = GENESIS_HASH = "0" × 64
```

规范化的 JSON（[`AuditHasher.canonicalJson`](../server/pay-domain/src/main/java/io/github/wxmc/domain/audit/AuditHasher.java)）只取 12 个字段、**固定顺序**（按表结构顺序，不是字典序）：

```
trace_id, actor_type, actor_id, action, resource_type, resource_id,
before_json, after_json, ip, user_agent, result, created_at
```

规则：
- 字符串按 RFC 8259 转义，控制字符一律 `\u00XX`；
- `null` 序列化为字面量 `null`；
- 时间统一 `Instant.toString()`（UTC）；
- `before_json`/`after_json` 作为**字符串**嵌入，避免其内部格式影响链。

**为什么要自实现 canonical JSON**：链的可用性取决于"同样的数据永远序列化成同样的字节"。
用 Jackson 默认序列化，字段顺序/空值/日期格式可能随版本变化，**一次依赖升级就能让历史链全部校验失败**——
那等于把审计表废掉。详见 [ADR-0004](adr/0004-audit-hash-chain-canonical-json.md)。

### 6.3 并发下链不会分叉（`audit_chain_head` 单行锁）

`JdbcAuditLogRepository.append` 在一个事务里：

```sql
SELECT last_hash FROM audit_chain_head WHERE id = 1 FOR UPDATE;   -- 串行化点
-- 算 hash → INSERT audit_log → UPDATE audit_chain_head
```

为什么不用"锁 `audit_log` 最后一行"：空表时锁不到任何行（等价无锁），
且 `ORDER BY id DESC LIMIT 1 FOR UPDATE` 在间隙锁语义下会与插入互相阻塞。详见 V3 迁移的注释。

### 6.4 校验方式

三种入口，都调用同一个 `AuditHasher.verify`：

| 入口 | 窗口 | 行为 |
|---|---|---|
| 每日任务 | 前一天 `00:00–24:00`（`Asia/Shanghai`） | 03:00 跑；断链打 `【P0】审计链校验失败` 日志 |
| 手工 | `GET /api/v1/audit/verify?from=&to=`（需 `audit:read`） | 返回 `{valid, checkedCount, brokenIndex, reason}` |
| 健康看板 | `GET /api/v1/system/health` 的 `auditChain` | 校验最近 1 天，非零即异常 |

校验逻辑（`AuditHasher.verify`）：
1. `prev_hash` 连续性：第 `i` 条的 `prev_hash` 必须等于第 `i-1` 条的 `hash`（首条必须等于 `GENESIS_HASH`）；
2. 每条自身哈希可复算：`computeHash(prev_hash, record) == hash`；
3. 窗口首条还必须与"链上前一条"衔接（`JdbcAuditLogRepository.verifyChain` 会额外查窗口前最后一条的 hash），
   否则说明中间记录被删除。

**单次窗口上限 10 000 条**（`MAX_VERIFY_ROWS`），超过会抛 `10001` 提示按天/更小窗口分批校验——这是防止校验任务自己把库拖垮。

---

## 7. 报表口径定义（唯一实现 `ReportMetrics`）

| 指标 | 严格定义 | 代码 | CSV 列名 |
|---|---|---|---|
| 交易金额 | 统计周期内状态进入 `PAID` 的订单金额合计，**不扣退款** | `DailyAggregate.transactionAmount` | `交易金额(分)` |
| 退款金额 | 统计周期内退款**成功**的金额合计 | `DailyAggregate.refundAmount` | `退款金额(分)` |
| 实收金额 | 交易金额 − 退款金额 | `ReportMetrics.netReceivedAmount()` | `实收金额(分)` |
| 手续费 | **逐笔**按商户费率计算后求和（**不是**总额 × 费率） | `Rate.feeFor` → `DailyAggregate.feeAmount` | `手续费(分)` |
| 净入账 | 实收金额 − 手续费 | `ReportMetrics.netSettlementAmount()` | `净入账(分)` |
| 退款率 | 退款金额 ÷ 交易金额（`Percent`，零交易额时返回 0） | `ReportMetrics.refundRate()` | `退款率` |
| 客单价 | 交易金额 ÷ 订单数（四舍五入到分，零笔数返回 0） | `ReportMetrics.averageOrderAmount()` | 未出现在 CSV |
| 门店业绩 | 按订单归属门店统计，跨店订单按预设规则唯一归属 | `report_daily.store_id`（`NULL` = 商户维度汇总行） | `门店ID` |
| 统计时区 | 统一 `Asia/Shanghai` | `ReportApplicationService.BUSINESS_ZONE` | — |

**为什么必须唯一实现**：口径不统一，财务永远对不上账。所以页面、CSV 导出、API 全部从
`ReportMetrics.of(aggregate)` 取数，**禁止在 Spring 服务里再算一遍**。

**手续费口径的细节**：费率以「基点」整数存储（1bp = 0.01%），单笔手续费
`fee = (cents × bp + 5000) / 10000`（HALF_UP 整数运算）。
订单落库时就写入 `fee_amount` 与 `fee_rate_bp` **快照**，事后不走"总额乘费率"重算。

### 7.1 ⚠️ 口径与实现的已知偏差（需 lead 决策）

代码里 `ReportApplicationService.aggregateDaily` 的实际行为是：

```java
for (row : orders.aggregateByMerchant(dayStart, dayEnd, merchantIds)) {
    if (row.status() != OrderStatus.PAID) continue;   // ← 只统计"当日状态为 PAID"的行
    accumulate(...);
}
```

这与"统计周期内进入 `PAID` 的订单金额"**不完全等价**，会产生两类偏差：

1. **当日支付、当日全额退款**的订单，日终聚合时状态已是 `REFUNDED` → 不计入交易金额，但退款金额计入
   → 该日可能出现 **退款金额 > 交易金额**（实收为负），退款率 > 100%。
2. **当日支付、次日退款**的订单：支付日计入交易额（正确），退款日计入退款额（正确）——这一条没问题。
3. `REFUNDING` / `PARTIAL_REFUNDED` 的订单在支付当日若已进入退款流程，同样会被过滤掉。

**建议修法**（两种，需产品定口径）：
- 按 `paid_at` 是否落在当天统计交易额（不依赖当前状态），退款按退款成功时间统计；
- 或保留现口径但在报表页显式说明"交易额 = 当日终态为 PAID 的订单"，并接受退款率可能 > 100%。

同理，`ReportApplicationService.dashboard` 的今日指标来自 `LiveMetricsCache`（**无实现**），
所以页面上的"今日"数据目前是 0；历史趋势/排行来自 `report_daily`，可用。

---

## 8. 数据溯源：任一订单要能回答这五个问题

| 问题 | 数据来源 | 状态 |
|---|---|---|
| 谁在何时创建 | `payment_order.created_at` + 审计 `ORDER_CREATE`（`actor_id`） | ✅ |
| 每次状态变更由什么触发 | `order_state_log`：`from_status`/`to_status`/`event`/`source`（`CALLBACK`/`QUERY`/`MANUAL`/`RECONCILE`）/`operator_id`/`trace_id` | ✅ |
| 微信返回的原始报文 | `notify_log.raw_body_cipher`（密文）+ `decrypted_body`（脱敏明文）+ `WechatApiCaller` 响应原文 | ✅（响应原文目前**未落库**，只在 `ChannelOrderQuery.rawResponse` 内存中转，见缺口） |
| 关联的退款、分账、对账单行 | `refund_order`（按 `payment_order_id`）、`reconcile_staging`/`reconcile_detail`（按单号） | ✅（分账 P1 未实现） |
| 所有人工操作的 before/after | `audit_log.before_json`/`after_json` + `reconcile_detail.handled_note` | ✅ |

---

## 9. 可核对性的技术保障清单（逐条核对代码）

| 要求 | 实现 | 状态 |
|---|---|---|
| 金额 `bigint` 存"分"，全链路无浮点 | `Money(long cents)`；DDL 全部 `BIGINT`，全库无 `DECIMAL/FLOAT/DROUBLE` | ✅ |
| 手续费单独字段存储，不事后推算 | `payment_order.fee_amount` + `fee_rate_bp` 快照 | ✅ |
| 每笔订单存微信 `transaction_id` | `payment_order.transaction_id`（唯一索引） | ✅ |
| 存微信响应原始报文（密文 + 解密后） | 回调：`notify_log` 双份 ✅；**主动查单/下单的响应原文未落库** ⬜ | ⚠️ 部分 |
| 对账单原文件留存 + SHA256 | `reconcile_bill_file` + `reconcile_batch.file_hash` | ⚠️ `BillStorage` 无实现 |
| 修正一律走冲正/补录，不改原记录 | `ReconcileDiffAction` 无"改金额"动作；D01 补录新单 + `order_state_log` | ✅ |
| 报表口径唯一实现，有单元测试覆盖 | `ReportMetrics` + `ReportMetricsTest` | ✅ |
| 每日对账差异数纳入监控大盘，非零即告警 | `openDiffs` 出现在 `/system/health` 与看板告警区；Prometheus 指标**未定义** | ⚠️ 部分 |

---

## 10. 已知缺口（本文档范围内，按优先级）

1. **资金账单不做逐笔比对** → D06 永远不会产出，手续费口径未与渠道核对（第 4 节）。
2. **无"本地汇总 = 账单汇总"这一层校验**：企划书 13.2 第 5 步要求"差额 > 0.01 元即告警"，
   代码只做"文件汇总 ↔ 解析结果"校验（防截断），没有"本地当日总交易额 ↔ 账单汇总交易额"的比对。
3. **报表口径与聚合实现存在偏差**（第 7.1 节），可能算出退款率 > 100%。
4. **`BillStorage` / `EventQueue` / `LiveMetricsCache` 无实现**：账单原文件留存、回调异步处理、今日指标都跑不起来。
5. **实时核对无退避**：固定 60 秒重复查同一批悬挂订单。
6. **差异自动处置未启用**：`DiffCode.autoFixable` 只是展示字段。
7. **批次归档 / 未处理差异次日升级告警 / 差异工单通知**未实现。
8. **审计表 `UPDATE`/`DELETE` 权限收窄要靠 DB 初始化脚本**（`deploy/mysql-init.sql` 待补），代码侧只保证不写这类语句。
9. **审计表按月归档到对象存储 + WORM** 未实现。
10. 主动查单/下单的渠道响应原文未落库（溯源第 3 问只能回答回调的部分）。
