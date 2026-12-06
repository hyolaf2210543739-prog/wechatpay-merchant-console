# ADR-0005：对账用流式归并，而不是全量加载

- **状态**：已采纳（Accepted）
- **日期**：2026-12-06
- **决策者**：架构组 / 对账模块负责人
- **相关**：[对账与审计设计 · 九步流程](../audit.md)、[企划书 12.4 / 13.2](../proposal.md)

## 背景

T+1 对账要把渠道账单（100 万行量级）与本地单据逐笔比对。最直觉的实现是：

```java
List<BillRow> bill = parseAll(billFile);           // 100 万行
Map<String, PaymentOrder> local = loadAllOrders(); // 100 万行
for (BillRow row : bill) { ... local.get(...) ... }
```

这条路的问题不在"慢"，而在**内存与可控性**：

- 100 万行账单解析成对象约 1–2GB，叠加本地订单 Map 后必然 OOM；
- 一旦 OOM，批次状态可能停在 `RUNNING`，第二天的任务会把它当成"正在跑"而跳过（我们确实按这个语义跳过）；
- 全量加载意味着"要么全成功，要么全失败"，无法在失败后断点续跑；
- 用 `-Xmx` 硬扛不是方案：对账任务与在线接口在同一个 JVM 里，堆被吃掉会拖垮在线支付。

企划书 12.4 明确要求："流式读取（逐行），每 1000 条批量比对 + 批量写差异，**永不 load 全表到内存**。"

## 决策

1. **两侧都按单号升序**，做**排序归并（sort-merge join）**：
   - 本地侧：走索引游标（`idx_out_trade_no`）流式读；
   - 渠道侧：先写 `reconcile_staging`（原文件行号也留），再 `ORDER BY out_trade_no` 流式读回。
2. `ReconcileEngine` 的实现契约是**两个 `Iterator`**，而不是两个 `List`：
   ```java
   CompareResult comparePayments(Iterator<LocalOrderSnapshot> local,
                                 Iterator<BillRow> channel, DiffSink sink)
   ```
   内存只保留"当前同号分组"的渠道行，**占用与总行数无关**。
3. 差异通过 `DiffSink` 回调输出，调用方**每 1000 条批量落库**（`DIFF_BATCH_SIZE = 1000`）。
4. 比对只产出差异、**绝不改单**：修正动作由应用层按差异码白名单执行并逐条留痕。
5. 完整性校验先行：先核对"文件末尾汇总行"与解析结果，不一致整批 `FAILED`
   ——否则拿半份账单去比，会把几十笔订单误判成短款，财务当天就得加班。

## 后果

### 正面

- 内存占用与账单行数无关：100 万行与 10 万行用的堆差不多。
- 批次可以"部分成功"：单商户单类型账单独立成一个批次，一个失败不影响其它。
- 归并算法本身可纯单测（`ReconcileEngineTest` 直接喂两个 `Iterator`），不需要数据库。

### 负面 / 代价

- **强制要求两侧有序**。本地侧靠索引，渠道侧靠 staging 表 + `ORDER BY`；
  如果 staging 写入的列顺序/编码与本地不一致（比如单号大小写、前后空格），归并会退化成"全是 D01/D02"。
  这是运维时最常见的误判来源（已写进[故障排查](../deployment.md#73-对账相关)）。
- 多一轮落库：账单要先入 staging（多一次写放大）。换来的是"可复查、可重跑"。
- 归并是**单线程顺序**的，不能靠"多线程分片"加速；要加速只能按商户/账期拆批次（当前就是这么做的）。

## 替代方案

| 方案 | 为什么不选 |
|---|---|
| 全量 `List` + `HashMap` 对齐 | OOM 风险 + 无法断点续跑（见背景） |
| 把比对放到 SQL 里做（`LEFT JOIN`） | 账单在文件里、本地在库里，必须先进 staging；一旦进 staging，用 SQL 做全量 `JOIN` 仍是全表扫描，且差异分类逻辑会散进 SQL |
| 引入 OLAP（ClickHouse/Doris） | 对 100 万行/天是杀鸡用牛刀；且给私有部署加一个必选中间件，违背"一台 4C8G" |
| 流式但用哈希分片 + 多线程 | 复杂度高，收益只有单次任务的墙钟时间；对账本身有 6 小时窗口（02:00–08:00），不需要 |

## 参考

- 代码：`ReconcileEngine`、`ReconcileApplicationService.compare`（含 `DIFF_BATCH_SIZE`）、
  `JdbcReconcileRepository.streamStagingRows` / `streamLocalOrders` / `streamLocalRefunds`
- 单测：`ReconcileEngineTest`
- 文档：[对账九步](../audit.md#2-对账流程九步逐步对应代码)
