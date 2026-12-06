# 对账与审计设计

> 这份文档回答什么问题：怎么保证"任何一分钱都能解释清楚它从哪来、到哪去、谁动过"——三层核对、对账九步、差异码矩阵、四道闸、审计哈希链、报表口径。

资金系统区别于普通后台的根本：普通系统"数据不对就改"，资金系统必须做到**每一分钱可解释**。
本章所有内容都能在代码里找到落点，找不到的会明确标注「未实现」。

---

## 1. 三层核对模型

| 层 | 时机 | 手段 | 解决的问题 | 代码落点 | 状态 |
|---|---|---|---|---|---|
| 实时核对 | 秒级～分钟级 | 主动查单 + **指数退避**（60s→3m→7m→15m→30m，之后 30 分钟网格，±10s 容差） | 回调丢失、网络抖动 | `MaintenanceApplicationService.queryStuckOrders` + `CompensationBackoff` | ✅ |
| 准实时核对 | 分钟级 | 回调结果与查单结果比对 | 状态不一致 | `NotifyProcessingService` 与 `applyQueryResult` **共用同一状态机**，靠 `PaymentOrder.markPaid` 的幂等（重复事件返回 `Optional.empty()`）收敛 | ⚠️ **共用状态机 = 收敛**，但没有"独立的双向比对任务" |
| 日终核对 | T+1 | 三类账单全量三方比对 + 汇总层校验 | 全部历史差异、资损 | `ReconcileApplicationService` + `ReconcileEngine` + `compareFundFees` | ✅ |

**任一层发现不一致 → 自动生成差异工单，不允许"静默修正"。**
代码纪律：`ReconcileEngine` 只产出差异、**绝不改单**；修正动作由应用层按差异码白名单执行并逐条留痕。

> **退避已按企划书实现**：`CompensationBackoff.due(elapsed)` 决定「这一轮该不该查这一单」，
> 时间表 60s / 3m / 7m / 15m / 30m，之后 30 分钟一次，1 小时后由超时关单兜底。
> 调度器仍是 60 秒一轮（单次最多 100 笔），退避在**订单维度**生效，避免每分钟重复查同一批悬挂单。

---

## 2. 对账流程（九步，逐步对应代码）

| # | 步骤 | 代码 | 说明 |
|---|---|---|---|
| 1 | **02:00 下载 T-1 三类账单** | `ScheduledJobs.reconcileDaily`（cron `0 0 2 * * *`）→ `ReconcileApplicationService.runDaily` → `PayChannel.downloadBill` | `BillType`：`TRADE`(`/v3/bill/tradebill`)、`REFUND`(`/v3/bill/refundbill`)、`FUND`(`/v3/bill/fundflowbill`) |
| 2 | **完整性校验**：文件末尾汇总行 ↔ 解析结果 | `ReconcileEngine.verifyBillCompleteness` | 不一致 → 批次 `FAILED` + 抛 `50003 BILL_SUMMARY_MISMATCH`，**不生成差异工单** |
| 3 | **原文件留存** + SHA256 | `reconcile_batch.file_hash`、`reconcile_bill_file`（`sha256`/`storage_path`/`size_bytes`）、`LocalFileBillStorage` | ✅ 落在 `wxmc.bill.dir`（默认 `./data/bills`），**目录必须挂持久卷** |
| 4 | **解析入 staging 表**，不做业务判断 | `reconcile_staging`（`line_no`/`out_trade_no`/`amount`/`refund_amount`/`trade_state`…） | 原文件行号保留，便于事后定位 |
| 5 | **三方比对 + 汇总层校验** | `ReconcileEngine.comparePayments` / `compareRefunds`、`compareFundFees`、`verifyAggregateTotals` | 逐笔按单号流式归并；资金账单比「当日手续费合计」（D06）；再比「本地当日合计 ↔ 账单汇总合计」 |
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
| **D02** | 短款 | 本地有、渠道无 | `true` | `false` | **`CLOSE_ORDER`** / `FREEZE` / `IGNORE` | `CLOSE_ORDER`：先主动查单确认渠道未支付，再关单并标记 `PHANTOM`（`closePhantomOrder`），全程留痕 |
| **D03** | 金额不符 | 两边金额不一致 | `true` | `false` | `FREEZE` / `IGNORE` | **禁止自动修正**（金额不符也可能是账单汇总行与解析结果不一致，此时批次直接 `FAILED`） |
| **D04** | 状态不符 | 本地状态与渠道不一致 | `false` | `true` | `SYNC_STATUS` / `IGNORE` | 以渠道为准 `markPaid(channelAmount, channelTxnId, RECONCILE)`；本地已是"已付类"状态则直接返回 |
| **D05** | 退款差异 | 本地退款单在渠道账单中不存在（或反向） | `true` | `false` | **`RESEND_REFUND`** / `FREEZE` / `IGNORE` | `RESEND_REFUND`：用**同一 `out_refund_no`** 重发（渠道侧天然幂等，不会重复退钱） |
| **D06** | 手续费不符 | 当日手续费合计与费率表不一致 | `true` | `false` | `FREEZE` / `IGNORE` | 由 `compareFundFees` 产出（总额口径）；**禁止自动改费率**——先人工核对费率配置，再决定是否追溯历史 |
| **D07** | 重复记录 | 同一单号多条 | `false` | `true` | `MARK_DUPLICATE` / `IGNORE` | 标记重复（保留最早） |

**两条铁律**：

1. **所有修正都以"新增冲正/补录记录"实现，绝不 `UPDATE` 原始记录。**
   所以 `ReconcileDiffAction` 里**刻意没有**"直接改本地金额"这种动作——否则对账会从"找钱"退化成"改账"。
2. `IGNORE`（结案）**必须填理由**，否则 `10001` 参数不合法。
3. 已处理（非 `OPEN`）的差异不能重复处理 → `50006 RECONCILE_ALREADY_CLOSED`。

> **动作白名单与实际代码一一对应**（`ReconcileApplicationService.allowedActions`）：
> `D01 → REBUILD_ORDER|FREEZE|IGNORE`、`D02 → CLOSE_ORDER|FREEZE|IGNORE`、`D03 → FREEZE|IGNORE`、
> `D04 → SYNC_STATUS|IGNORE`、`D05 → RESEND_REFUND|FREEZE|IGNORE`、`D06 → FREEZE|IGNORE`、`D07 → MARK_DUPLICATE|IGNORE`。
>
> **仍然刻意的保守**：`DiffCode.autoFixable` 只是**展示字段**，没有「定时任务自动处置」——
> 所有修正都必须由人点一次并留 `handled_by`/`handled_note`。动钱的系统里，「自动改账」比「手工慢一天」危险得多。

---

## 4. 资金账单（FUND）：已参与比对（产出 D06）

`ReconcileApplicationService.compare` 按账单类型分派，三类都有实质处理：

| 账单类型 | 比对内容 | 差异码 | 方式 |
|---|---|---|---|
| `TRADE` | 逐笔支付单（金额/状态/重复） | D01/D02/D03/D04/D07 | 按 `out_trade_no` 流式归并 |
| `REFUND` | 逐笔退款单（存在性/金额） | D05/D03 | 按 `out_refund_no` 流式归并 |
| `FUND` | **当日手续费合计**（本地逐笔求和 vs 账单手续费合计） | **D06** | `compareFundFees`：总额口径 |

**为什么手续费先用「总额口径」**：逐笔比对需要把账单手续费明细挂到具体订单上（账单里手续费是资金流水行，
与交易行的对应关系需要额外规则）。当前先做「当日合计不一致」——这已经能抓住 D06 最常见、也最影响对账的成因：
**费率配置错**（例如实际 0.38% 却配成 0.6%，一天下来合计必然差出来）。逐笔手续费归集列在后续工作项（见第 10 节）。

**汇总层校验 `verifyAggregateTotals`**：在逐笔比对之外再比一次「本地当日合计 ↔ 账单汇总合计」，差额非零即产出差异。
它的价值是兜住逐笔比对漏掉的系统性偏差（账单少了几行、本地多了几笔），也让「干净日」不再因单笔零头误报 D03。

## 5. 一致性四道闸（实现位置）

| 闸 | 防什么 | 实现位置（具体到类/表） | 状态 |
|---|---|---|---|
| **1. 唯一索引** | 重复建单 | `payment_order.uk_out_trade_no`、`refund_order.uk_out_refund_no`、`merchant_cert.uk_cert_serial`、`platform_cert.uk_platform_cert_serial`、`reconcile_batch.uk_batch_dim`、`report_daily.uk_report_dim`、`mp_user.uk_appid_openid` | ✅ |
| **2. 回调幂等** | 重复回调导致重复处理 | `notify_log.uk_notify_dedup`（`dedup_key = eventType:业务单号:通知id`）+ `JdbcNotifyLogRepository.insertIfAbsent` 返回空即"重复" → 直接 200；状态机侧二次幂等（`markPaid` 返回 `empty`） | ✅（Redis SETNX 双保险**未实现**，见 [安全文档](security.md#13-已知限制诚实清单)） |
| **3. 主动查单** | 回调丢失 | `MaintenanceApplicationService.queryStuckOrders`（60s 一轮，100 笔/次，**按单退避** `CompensationBackoff`）→ `OrderApplicationService.applyQueryResult`；人工入口 `POST /api/v1/orders/{outTradeNo}/query` | ✅ |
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
before_json LONGTEXT, after_json LONGTEXT,  -- 只存业务差异字段；V5 起为 TEXT（JSON 列会规范化文本，破坏哈希链）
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
- 时间统一 `Instant.toString()`（UTC）且**截断到毫秒**（`truncatedTo(MILLIS)`）——`created_at` 是 `DATETIME(3)`
  只能存毫秒；不截断会出现「写入带纳秒、回读只有毫秒」，链自己验不过自己（冒烟测试抓到的真实缺陷）；
- `before_json`/`after_json` 作为**字符串**嵌入，避免其内部格式影响链；
- 因此这两列在 DB 里是 **`LONGTEXT`**（`V5__audit_json_to_text.sql`）：MySQL 的 `JSON` 类型会规范化文本
  （去空白、统一转义、数值格式），回读文本与参与哈希的文本不一致，**审计链必然校验失败**。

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

### 7.1 口径与实现的对应关系（按 `paid_at` 取数）

`ReportApplicationService.aggregateDaily` 现在的实现是：

```java
for (Merchant merchant : merchants.findAllActive()) {
    for (PaymentOrder order : orders.streamPaidOrdersOfDay(merchant.id(), dayStart, dayEnd)) {  // 按 paid_at
        accumulate(..., order.paidAmount(), order.feeAmount(), 1L);
    }
    for (RefundOrderRepository.RefundAggregateRow row : refunds.aggregateSuccessByMerchant(...)) {
        accumulateRefund(..., row.amountSum(), row.refundCount());                            // 按退款成功时间
    }
}
```

三条关键语义：

1. **交易额按 `paid_at` 落在当天取数**，**不依赖订单当前状态** —— 当日支付、当日已全额退款的订单**仍计入当日交易额**，
   退款另计入当日退款额。这消除了旧实现「退款率可能 > 100%」的口径偏差。
2. **交易金额不扣退款**；实收 = 交易 − 退款由 `ReportMetrics.netReceivedAmount()` 派生（页面/CSV/API 同源）。
3. **手续费逐笔求和**（订单落库时已写 `fee_amount` 快照），不是总额乘费率。

`dashboard` 的「今日」指标来自 `LiveMetricsCache`（Redis / 进程内双实现），历史趋势与排行来自 `report_daily`。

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
| 存微信响应原始报文（密文 + 解密后） | 回调：`notify_log` 双份 ✅；**主动查单/下单的响应原文仍未落库** ⬜ | ⚠️ 部分 |
| 对账单原文件留存 + SHA256 | `reconcile_bill_file` + `reconcile_batch.file_hash` + `LocalFileBillStorage` | ✅ |
| 修正一律走冲正/补录，不改原记录 | `ReconcileDiffAction` 无"改金额"动作；D01 补录新单 + `order_state_log` | ✅ |
| 报表口径唯一实现，有单元测试覆盖 | `ReportMetrics` + `ReportMetricsTest`；聚合按 `paid_at` 取数（`streamPaidOrdersOfDay`） | ✅ |
| 每日对账差异数纳入监控大盘，非零即告警 | `openDiffs` 出现在 `/system/health`、看板告警区，并作为 Micrometer 业务指标暴露（`MetricsConfiguration.businessMetrics`） | ✅ |

---

## 10. 已知缺口（本文档范围内，按优先级）

1. **资金账单只到「当日合计」粒度**：D06 用总额口径发现费率配置错，尚未把账单手续费**逐笔**归集到订单
   （账单里手续费是资金流水行，与交易行对应关系还需一条规则）。下一步：把手续费明细挂到 `reconcile_staging` 的订单行。
2. **主动查单 / 下单的渠道响应原文未落库**：溯源第 3 问目前只能完整回答回调的部分（`notify_log` 双份报文）。
3. **`platform_cert` 表未被读写**：平台证书只有内存缓存；重启后第一波回调走惰性强刷（每日 03:30 有全量刷新兜底）。
4. **差异自动处置未启用**：`DiffCode.autoFixable` 只是展示字段，所有修正都需人工点一次（刻意保守）。
5. **批次归档 / 未处理差异次日升级告警 / 差异工单通知**未实现。
6. **审计表 `UPDATE`/`DELETE` 权限收窄要靠 DB 初始化脚本**（`deploy/mysql-init.sql` 待补）；代码侧只保证不写这类语句。
7. **审计表按月归档到对象存储 + WORM** 未实现。
8. **对账 100 万行未压测**：流式归并的实现是流式的，但"内存 < 2GB、≤30min"没有实测数据（见 [性能文档](performance.md#6-已知未完成的压测诚实清单)）。
