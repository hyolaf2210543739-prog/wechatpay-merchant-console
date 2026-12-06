# 贡献指南

> 这份文档回答什么问题：怎么把代码跑起来、怎么提 PR、资金相关改动有什么额外要求、提交信息怎么写。

感谢你愿意花时间。这个项目是**资金相关**系统，所以对"改动可追溯、可验证"的要求比普通后台高一些；
下面的规则都是为了让 review 能在 10 分钟内判断"这次改动会不会动到钱"。

---

## 1. 环境准备

| 工具 | 版本 | 说明 |
|---|---|---|
| JDK | **17** | `server/` 用 Java 17（`maven.compiler.release=17`） |
| Maven | 3.9+ | 构建后端 |
| Node.js | **≥ 20.19** | `web/package.json` 的 `engines` 要求 |
| pnpm | 10 | 前端包管理器（仓库用 `pnpm-lock.yaml`，**不要用 npm/yarn 生成新的锁文件**） |
| MySQL | 8.0 | 本地起服务需要（H2 `dev` 档当前有缺口，见 [部署手册](docs/deployment.md#8-已知缺口必须知道才能跑起来)） |
| Docker（可选） | 最新 | 生产/联调用 `deploy/`（7 服务 compose）与 `scripts/deploy.sh`；**注意开发机若无 Docker，走 `dev` 档或手工 MySQL** |

### 1.1 最小可跑路径（推荐新人先走这条）

不需要后端、不需要数据库，**纯前端 Mock 就能看到全部页面**：

```bash
cd web
pnpm install
VITE_USE_MOCK=true pnpm dev        # http://127.0.0.1:5173
```

演示账号：`admin / demo123456`（需动态码 `123456`）、`finance01`、`demo`。

### 1.2 后端本地运行

```bash
cd server
export WXMC_JWT_SECRET="$(openssl rand -base64 48)"
export WXMC_KEK_BASE64="$(openssl rand -base64 32)"
export WXMC_ADMIN_INITIAL_PASSWORD='Demo#Passw0rd!'
export WXMC_DB_URL='jdbc:mysql://127.0.0.1:3306/wxmc?...'
export WXMC_DB_USER=wxmc
export WXMC_DB_PASSWORD='<你的口令>'
mvn -pl pay-bootstrap spring-boot:run     # 表结构由 Flyway 自动创建
```

> 环境变量逐项说明见 [部署手册 · 环境变量全表](docs/deployment.md#3-环境变量全表)。
> `dev` 档（H2 内存库，无需 MySQL/Redis）现在**可以跑**：`mvn -pl pay-bootstrap spring-boot:run -Dspring-boot.run.profiles=dev`。
> 生产/联调环境请用 `bash scripts/deploy.sh`（首次部署必须用它，见 [部署手册](docs/deployment.md#1-一键部署推荐scriptsdeploysh)）。

---

## 2. 构建与测试

### 2.1 后端

```bash
cd server
mvn -B -ntp verify              # 编译 + 单测 + Checkstyle + JaCoCo 覆盖率门禁
mvn -B -ntp -Pdeep-audit verify  # 发版前：额外跑 SpotBugs（effort=Max, threshold=Low）
mvn -pl pay-domain test          # 只跑领域层单测（秒级，改金额/状态机时最常用）
```

`verify` 会强制两件事（不达标直接失败）：

- **Checkstyle**：`violationSeverity=warning` 即失败（禁止 `System.out`、未使用 import 等）；
- **JaCoCo**：`pay-domain` 与 `pay-application` 的行覆盖率 **≥ 70%**（`coverage.minimum`），
  `pay-domain` 另外要求分支覆盖率 ≥ 60%。

### 2.2 前端

```bash
cd web
pnpm run typecheck     # vue-tsc --noEmit
pnpm run build         # 类型检查 + vite build
pnpm run test          # Vitest：10 个测试文件
```

### 2.3 CI 会跑什么

`.github/workflows/ci.yml` 五个 job，任一失败则 `ci-gate` 失败：

| job | 内容 |
|---|---|
| `server` | `mvn -B -ntp verify`（含单测、Checkstyle、覆盖率门禁） |
| `web` | `pnpm install --frozen-lockfile` + `pnpm run build` + `pnpm run test` |
| `secret-scan` | gitleaks（全历史）+ 禁止 `.pem/.p12/.pfx/.key/.jks/.keystore` 入库 |
| `dependency-scan` | Trivy FS（`CRITICAL,HIGH`，`exit-code=1`） |
| `hygiene` | 构建产物不入库、shell 无 CRLF、`LICENSE`/`SECURITY.md`/`README.md` 必须存在 |

另有 `nightly.yml`：每天 02:00（Asia/Shanghai）跑 `mvn -Pdeep-audit verify` + Trivy 全量（SARIF）。

---

## 3. 代码规范

| 项 | 规则 |
|---|---|
| 缩进 / 换行 | `.editorconfig`：UTF-8、LF、末尾换行；Java 4 空格，yml/json/ts/vue/md 2 空格 |
| 分层 | `adapter → application → domain` **单向**；不许反向依赖（详见 [架构文档](docs/architecture.md)） |
| 领域层 | `pay-domain` **不许引第三方依赖**（连 Jackson 都不行） |
| 应用层 | 不用 `@Service` 注解，由 `CoreBeansConfiguration` 显式装配（新增用例要在这里登记 Bean） |
| 金额 | 一律 `Money`（`long` 分），**禁止** `double`/`float`/`BigDecimal` 参与金额计算 |
| 状态变更 | 只能经 `OrderStateMachine` / 聚合方法，**禁止**任何地方直接 `UPDATE status` |
| SQL | 全参数化；动态条件用 `SqlWhere`；排序/筛选字段走白名单，**禁止**把请求字符串拼进列名 |
| 日志 | 用 slf4j（`System.out` 会被 Checkstyle 拦）；敏感字段（手机号、openid、密钥、完整报文）**不得进日志** |
| 注释 | 解释"为什么这么做"，不要复述代码；踩过的坑写清楚（这类注释是本仓库最有价值的部分） |

---

## 4. 提交规范（Conventional Commits）

格式：

```
<type>(<scope>): <subject>

<body 可选：说清"为什么"，而不是"改了什么">

<footer 可选：BREAKING CHANGE / Closes #123>
```

| type | 用途 |
|---|---|
| `feat` | 新功能 |
| `fix` | 修 bug |
| `refactor` | 重构（不改外部行为） |
| `perf` | 性能优化 |
| `test` | 补测试 |
| `docs` | 文档 |
| `build` / `ci` | 构建、CI、依赖升级 |
| `chore` | 杂项 |

`scope` 建议用模块名：`domain`、`application`、`adapter-web`、`adapter-wechat`、`adapter-persistence`、
`bootstrap`、`web`、`deploy`、`docs`。

示例：

```
feat(adapter-wechat): 平台证书未命中时强制刷新一次

不加这一步，微信换证后的头 4 小时（到每日刷新之前）所有回调都会验签失败。
强刷带 30s 节流，避免伪造序列号把证书接口变成放大器。

Closes #42
```

```
fix(application): 可退余额扣除在途退款

两笔并发退款各退一半时，原实现各自看到"全额可退"，
导致累计退款超过已付金额（40002 拦不住，因为校验发生在扣减之前）。
```

**BREAKING CHANGE** 必须在 footer 写明，并同步升 API 版本（`/api/v2`）或给出迁移说明。

---

## 5. 分支策略

采用 **trunk-based + 短生命周期分支**：

- `main` 始终可发布；**不要**在 `main` 上直接提交（除文档 typo 等极小改动）；
- 分支命名：`feat/<短横线描述>`、`fix/<短横线描述>`、`docs/<...>`、`chore/<...>`；
- 生命周期建议 **≤ 3 天**，超过就拆；长期分支会与 `main` 漂移出大量冲突；
- 合并方式：**Squash merge**（保持 `main` 线性、一条提交对应一个逻辑变更）；
- 发布用 tag：`v0.1.0`（见 [CHANGELOG.md](CHANGELOG.md)）。

---

## 6. PR 检查清单

提交 PR 时请照抄 `.github/pull_request_template.md` 的勾选项，并确认下面全部为"是"。

### 6.1 通用

- [ ] 标题符合 Conventional Commits
- [ ] 描述说清"解决了什么问题"与"为什么这样解"，而不只是"改了哪些文件"
- [ ] 关联了 Issue（`Closes #N`）
- [ ] 本地跑过 `mvn -B -ntp verify`（后端）或 `pnpm run build && pnpm run test`（前端）
- [ ] 新增/修改的行为**有测试**（正常 + 异常 + 边界）
- [ ] 没有提交构建产物（`target/`、`node_modules/`、`dist/`）
- [ ] 没有顺手格式化无关文件（制造 review 噪音）

### 6.2 资金路径专项（涉及金额/退款/对账/审计时必须勾）

- [ ] 金额只用 `long` 分参与计算，**没有引入浮点**
- [ ] 状态变更只经过状态机/聚合方法，**没有直接 `UPDATE status`**
- [ ] 新增写接口支持 `Idempotency-Key`，并有唯一索引兜底
- [ ] 数据范围由服务端会话推导，**没有信任前端传入的 `merchantId`**
- [ ] 敏感字段加密存储 + 展示脱敏（openid / 手机号 / 密钥）
- [ ] 关键操作已写审计（`AuditAction` 枚举 + before/after，**且不含密钥与完整手机号**）
- [ ] 修正逻辑走"补录/冲正"，**没有改原始记录**
- [ ] 报表口径改动只改 `ReportMetrics` 一处

### 6.3 安全检查清单（照抄 [企划书附录 A](docs/proposal.md)）

**密钥与证书**

- [ ] 无任何密钥、证书、密码硬编码在代码或配置仓库
- [ ] `.gitignore` 覆盖 `*.pem` `*.p12` `*.key` `.env`（已覆盖）
- [ ] Git 历史中无密钥泄漏（CI 已跑 gitleaks，全历史）
- [ ] 平台证书支持新旧并存验签 + 未命中强刷
- [ ] 密钥解密有审计与限流

**认证授权**

- [ ] 所有接口默认拒绝，白名单放行（`SecurityConfiguration` 的 `anyRequest().authenticated()`）
- [ ] 数据范围由服务端会话推导，不信任前端传入
- [ ] 管理员与财务强制 MFA
- [ ] 会话过期与刷新令牌轮换正确
- [ ] 越权用例覆盖横向 + 纵向
- [ ] `access_token` 为全局单点刷新，无多实例竞争

**输入输出**

- [ ] 所有 SQL 参数化，无字符串拼接
- [ ] 排序/筛选字段白名单枚举
- [ ] 输出转义，富文本白名单过滤
- [ ] 请求体大小限制生效（256KB / 回调 64KB）
- [ ] 错误响应不泄露堆栈与内部路径

**回调与外部请求**

- [ ] 回调验签 + 时间戳窗口 + 幂等 + 大小限制
- [ ] 出站请求校验证书链，无 `trustAll`（`JdkWechatHttpClient` 刻意不提供关闭开关）
- [ ] Webhook 出站地址防 SSRF（P1 通知中心落地时必须加）

**数据**

- [ ] 敏感字段加密存储，展示脱敏
- [ ] 导出有审批 + 水印 + 过期 + 审计（**未实现的项**请在 PR 里标注，不要假装做了）
- [ ] 日志中无完整手机号、密钥、报文敏感字段

**审计**

- [ ] 关键操作 100% 留痕
- [ ] 审计表应用账号无 `UPDATE`/`DELETE` 权限（部署侧：`deploy/mysql/grants/01-app-grants.sql` 已实现并在 `db-grants` 阶段硬校验）
- [ ] 哈希链校验任务运行正常

---

## 7. 文档改动

- 文档与代码必须**同一次 PR** 提交：改了接口/配置键/表结构，就要改 `docs/` 对应文件。
- **不许编造**：类名、接口路径、配置键、错误码必须能在仓库里搜到；不确定的写"待实现"并加进对应文档的
  「已知缺口」章节。
- 所有相对链接必须真实存在（提交前 `ls` 一眼）。
- 新增架构级取舍请写 ADR：`docs/adr/NNNN-短横线标题.md`，并在 [架构文档的 ADR 索引](docs/architecture.md#7-adr-索引) 登记。

---

## 8. Review 的期望

| 改动类型 | 需要几人 review | 说明 |
|---|---|---|
| 文档 / 注释 / 前端样式 | 1 | — |
| 一般功能 | 1 | — |
| **资金相关**（金额计算、退款、对账、审计、密钥、认证授权） | **2** | 其中至少 1 人 review 过"资金路径专项"清单 |
| 数据库迁移 | 2 | 必须确认"向前兼容、回滚不需要回滚 DB" |
| 安全相关（认证/授权/加密/回调） | 2 | 建议附威胁场景说明 |

Review 时优先回答三个问题：**会不会动到钱？会不会绕过审计？回滚时会不会留下脏数据？**

---

## 9. 行为准则

参与本项目即表示同意遵守 [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)（Contributor Covenant 中文版）。
安全问题请勿开公开 Issue，走 [SECURITY.md](SECURITY.md) 的私密渠道。
