# ADR-0004：审计哈希链自实现 canonical JSON

- **状态**：已采纳（Accepted）
- **日期**：2026-12-06
- **决策者**：架构组 / 安全负责人
- **相关**：[对账与审计设计 · 审计日志](../audit.md)、[企划书 13.5](../proposal.md)

## 背景

审计日志要能证明"没人改过"。常见两种做法：

1. **只靠 DB 权限**（应用账号无 `UPDATE`/`DELETE`）：挡不住 DBA、挡不住备份恢复、也挡不住"用另一个账号改"。
2. **哈希链**：每条记录带 `prev_hash` 与 `hash`，`hash_n = SHA256(prev_hash_{n-1} + canonical_json(第 n 条))`。
   改任何一条，后续全部对不上；删一条，`prev_hash` 断链。

哈希链的**全部可用性**取决于一件事：**同样的数据，永远序列化成同样的字节**。
如果序列化方式随依赖版本变化（字段顺序、空值处理、日期精度、数字格式），那么一次依赖升级就会让**历史链全部校验失败**——
审计表从此报废，而且是在"真的出事需要取证"的那一刻才发现。

## 决策

1. 自己实现 `canonicalJson(AuditRecord)`，**不使用 Jackson 序列化审计记录**。
   规则固定为：
   - 只取 12 个字段，**按表结构顺序**（不是字典序）：`trace_id, actor_type, actor_id, action, resource_type,
     resource_id, before_json, after_json, ip, user_agent, result, created_at`；
   - 字符串按 RFC 8259 转义，控制字符一律 `\u00XX`；
   - `null` 序列化为字面量 `null`；
   - 时间统一 `Instant.toString()`（UTC，毫秒/纳秒精度由 `Instant` 自身决定）；
   - `before_json` / `after_json` 作为**字符串**嵌入（不让其内部格式影响链）。
2. `id` / `prev_hash` / `hash` **不参与** canonical JSON（`prev_hash` 单独参与哈希输入，`id` 不参与）。
3. 链首常量 `GENESIS_HASH = "0" × 64`，与 `audit_chain_head.last_hash` 的初始值必须完全一致
   （`V3__audit_chain_head.sql` 用 `REPEAT('0', 64)`，并在注释里写明这个强耦合）。
4. 并发追加用**单行链尾指针**串行化：`SELECT last_hash FROM audit_chain_head WHERE id = 1 FOR UPDATE`，
   然后"算 hash → INSERT → UPDATE 链尾"在同一事务内完成。
5. 校验只有一份实现（`AuditHasher.verify`），每日任务、手工接口、健康看板都调用它。

## 后果

### 正面

- 依赖升级不影响历史链的可校验性——这是选它的唯一理由，也是最重要的理由。
- 断链定位到"第几条"与原因（`prev_hash 不连续` / `哈希不可复算`），排查成本低。
- 单行锁避免了"两个事务读到同一个链尾、各自算出一条记录、链分叉"的致命问题。
  分叉的链在事后校验里等价于"被篡改"。

### 负面 / 代价

- **规范一旦上线就不能改**。要加字段（比如 `tenant_id`），只能升 v2 链：新表 + 新规约 + 从某一时间点切换。
- 自实现意味着自己承担转义/边界 bug 的风险。缓解：`AuditHasherTest` + 固定向量测试。
- 校验窗口有上限（单次 ≤ `MAX_VERIFY_ROWS = 10000` 条），大表必须按天分批校验。
- `before_json`/`after_json` 以字符串嵌入，导致"审计内容的 JSON 格式"本身不参与校验——这是刻意的：
  否则改一次审计字段的序列化风格（哪怕业务上等价）也会让链失效。

## 替代方案

| 方案 | 为什么不选 |
|---|---|
| Jackson 默认序列化 + 固定 `ObjectMapper` 配置 | 仍受版本影响（`WRITE_DATES_AS_TIMESTAMPS`、字段排序、`null` 策略）；升级时靠人记住"不能改配置"不可靠 |
| Jackson 的 `SORT_PROPERTIES_ALPHABETICALLY` | 能解决顺序，但解决不了日期精度与数字表示；且把可用性绑在一个第三方开关上 |
| 用现成账本/区块链（如 Hyperledger） | 运维成本远超收益；本项目要在一台 4C8G 上跑 |
| 只做"每日 SHA256 快照 + 上链存证" | 快照之间无法定位被改的是哪一条；且引入外部依赖 |
| 签名（HMAC/RSA）而不是哈希链 | 能防篡改，但无法证明"没有删记录"；哈希链的 `prev_hash` 连续性正好补这一点（两者可以叠加，见下） |

## 后续可能演进

- 在哈希链之上**再叠加 HMAC 签名**（用 KEK 派生密钥），让"能改库的人"也无法伪造整条链。
- 审计表按月归档到对象存储并开 WORM（企划书要求，**当前未实现**）。

## 参考

- 代码：`AuditHasher`、`JdbcAuditLogRepository.append`、`V3__audit_chain_head.sql`
- 单测：`AuditHasherTest`（含固定向量与断链用例）
