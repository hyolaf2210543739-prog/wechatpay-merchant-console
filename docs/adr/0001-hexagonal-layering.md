# ADR-0001：采用六边形分层（domain / application / adapter）

- **状态**：已采纳（Accepted）
- **日期**：2026-12-06
- **决策者**：架构组
- **相关**：[架构与设计决策](../architecture.md)、[企划书 16.1](../proposal.md)

## 背景

这个项目要在**一台 4C8G** 上给中小企业私有部署，同时必须满足资金系统的可核对性要求。两条约束同时存在时，
麻烦的地方在于：钱的计算逻辑（金额、状态机、对账分类、手续费口径）必须**能被反复验证**，
而外部世界（MySQL、Redis、微信 APIv3、HTTP）**一直在变**。

早期常见的写法是把校验、状态变更、SQL 全塞在 `@Service` 里，导致的后果是可预见的：

- 金额与状态机的规则散落在多个方法里，改一处漏一处，最终靠"人肉对账"发现 bug；
- 单元测试必须启动 Spring 容器 + 连数据库，跑一遍要几十秒，于是没人写测试；
- 想加第二个支付渠道，得改业务代码，还只能靠复制粘贴微信的细节。

企划书 16.1 给的答案是六边形，但没有说明"为什么"和"边界具体在哪"。这份 ADR 记录当时的取舍。

## 决策

分六层 Maven 模块，依赖方向**单向**：

```
adapter-web ─┐
adapter-persistence ─┼─▶ application ─▶ domain
adapter-wechat ─┘
bootstrap ─▶ 三个 adapter（只做装配与调度）
```

具体约束：

1. **`pay-domain` 零第三方依赖**（连 Jackson 都不引）：聚合根、值对象、状态机、对账引擎、错误码、审计哈希链都在这里。
   代价是 300 行左右的样例代码，收益是"金额与状态规则可以在毫秒级纯单测"。
2. **`pay-application` 只依赖 domain + `spring-tx`/`spring-context` + `slf4j` + `jackson-databind`**（后者仅用于事件载荷与审计字段的编解码，
   不用于序列化领域模型）。
3. **应用层不用 `@Service` 注解**，由 `pay-bootstrap` 的 `CoreBeansConfiguration` 显式 `new` 出来装配。
   代价是多写一遍装配；收益是"想塞 Spring 注解进来必须先改 `pom.xml`"，架构边界在评审时一眼可见。
4. **端口（Port）定义在 application**，实现放在 adapter。业务层只认端口，不认 `JdbcTemplate`、不认 `wechatpay-java`。
5. **领域层不返回 `Optional` 以外的"空语义"**：重复事件返回 `Optional.empty()` 表示"没有变化"，
   冲突才抛异常——这让"幂等命中"与"状态非法"在调用方可以被区分。

## 后果

### 正面

- 金额、状态机、对账归并、报表口径四块最贵的逻辑，可以用纯 JUnit 覆盖（`pay-domain` 单测秒级跑完）。
- 换渠道（P2 支付宝/银联）只需实现 `PayChannel` + 一个 `ChannelRegistry` 组合器，订单/退款/对账/审计不动。
- 换框架（比如把 Spring MVC 换成别的 Web 框架）只影响 `adapter-web` 与 `bootstrap`。
- 依赖方向可以被 CI 上的 review 与 `pom.xml` 直接检查，不靠"团队约定"。

### 负面 / 代价

- 装配代码变多（`CoreBeansConfiguration` 200+ 行）。
- 简单 CRUD 也要走三层，样板代码比"一个 Service 打天下"多。
- 跨层调试时栈更深，新人上手需要先读 `docs/architecture.md`。

### 已知的边界渗透（诚实记录）

- `pay-application` 引了 `jackson-databind`：为了审计 before/after 与回调任务载荷的编解码。
  这是一处刻意的例外，若严格零依赖，需要自己写序列化——不值得。
- `pay-adapter-web` 里的 `ApiResponse` / `PageBody` 直接出现在 Controller 签名中（合理：它们就是 Web 契约）。
- `MiniProgramApplicationService` 用 `AuditContext.api(...)` 记录小程序来源，仍然只依赖 application 的 DTO——没有越界。

## 替代方案

| 方案 | 为什么不选 |
|---|---|
| 单体分层（controller/service/repository 三层包） | 领域逻辑会渗进 service，金额与状态规则无法纯单测；换渠道要改业务代码 |
| 纯 DDD 四层（含 domain service / 防腐层） | 对这个规模过重；接口数量会翻倍，而团队只有 1.5 个后端 |
| 微服务拆分（订单/对账/回调独立服务） | 违反"一台 4C8G 起跑"的硬约束；运维成本超过收益 |
| 直接上 Spring Modulith | 依赖较新、团队不熟；模块边界用 Maven 模块已经够表达 |

## 参考

- 代码：`server/pom.xml`（模块与依赖）、`CoreBeansConfiguration`（显式装配）
- 文档：[架构与设计决策](../architecture.md)
