# 微信支付多商户管理后台 · 前端

> 多商户号、证书、订单、退款与对账，收进一个可追溯的中后台。

本目录是 [微信支付多商户管理后台](../../README.md) 的**管理端前端**，基于 Vue 3.5 + TypeScript + Vite 7 + Element Plus。
UI 全中文，内置 Mock 数据（**60 个接口，字段与后端 record 逐字对齐**），不启动后端也能跑起来看全部页面。

---

## 30 秒启动

```bash
cd web
pnpm install
VITE_USE_MOCK=true pnpm dev        # 打开 http://127.0.0.1:5173
```

演示账号（Mock 模式，密码统一 `demo123456`）：

| 账号 | 动态码 | 角色与能力 |
|---|---|---|
| `admin` | `123456` | 超级管理员，15 个权限点全开，数据范围 ALL |
| `finance01` | — | 财务：退款发起/复核、对账处理、报表导出；数据范围=授权商户 |
| `auditor03` | `123456` | 审计：只读（订单/商户/对账/报表/审计），无任何写权限 |
| `newbie` | — | 运营，**登录后被强制跳转改密页**（演示 mustChangePassword） |
| `demo` | — | 运营，数据范围只有商户 1、2（演示数据权限过滤） |

> Mock 的「服务端状态」（令牌表、新增的订单/退款/差异处理结果、改过的密码）只在内存里，
> **刷新页面需重新登录**、改动也会重置。接上真实后端后不存在这个问题。
> 想直接部署纯前端演示站：`VITE_USE_MOCK=true pnpm run build && pnpm run preview`。

---

## 接口契约（与后端一致）

| 项 | 约定 |
|---|---|
| 响应 | `{code, message, data, trace_id}`，**`code` 是字符串**，成功为 `"0"`；失败走 HTTP 4xx/5xx 且 `data=null` |
| 分页 | 订单/退款/审计：游标 `{items, nextCursor}`；**商户/用户/角色/权限/差异/批次返回纯数组** |
| 金额 | 一律整数「分」，字段名以 `Cents` 结尾（`amountCents` / `paidAmountCents` / `refundedAmountCents` / `refundableAmountCents` / `feeAmountCents`） |
| 时间 | ISO-8601 Instant（UTC），展示转 `Asia/Shanghai`；报表 `from/to` 是 `YYYY-MM-DD` |
| 百分比 | `refundRate`、`feeRatePercent` 后端已格式化为字符串（如 `"1.23%"`），前端直接展示 |
| 错误码 | 字符串分段：`1xxxx` 通用、`2xxxx` 商户证书、`3xxxx` 订单、`4xxxx` 退款、`5xxxx` 对账、`6xxxx` 报表、`7xxxx` 权限审计 |

---

## 页面、路由与权限映射

菜单由 `permissions`（后端权限码）过滤；按钮用 `v-permission`；守卫对缺权限的路由直接跳 `/403`。

| 路由 | 页面 | 路由权限 | 主要按钮（按钮权限） |
|---|---|---|---|
| `/login` | 登录（账号密码 → 6 位动态码） | 公开 | — |
| `/change-password` | 修改密码（`mustChangePassword=true` 时**唯一可达页**） | 公开（需登录态） | — |
| `/` | 仪表盘：今日指标 + 30 天趋势 + 商户 Top5 + 待办告警 | `report:read` | — |
| `/merchants` | 商户列表（纯数组，limit ≤ 100） | `merchant:read` | 新增/改费率/启停用 `merchant:manage` |
| `/merchants/:id` | 商户详情：费率、启停用、`sub_appid`、**门店列表**、APIv3 密钥 / AppSecret 配置状态、商户证书、平台证书刷新 | `merchant:read` | 商户维护与门店增改 `merchant:manage`、证书与密钥 `cert:manage` |
| `/orders` | 订单列表（游标分页 + 虚拟滚动 + 多状态筛选） | `order:read` | 创建/关单/重发起 `order:fix`、导出 `data:export` |
| `/orders/:outTradeNo` | 订单详情：金额拆解、状态时间线（含来源）、关联退款、查单/关单/重发起/发起退款 | `order:read` | 关单/重发起 `order:fix`、查单 `order:read`、退款 `refund:create` |
| `/refunds` | 退款列表 + 复核弹窗（大额双人复核、禁止自审） | `order:read` | 复核 `refund:approve`、查退款 `refund:create` |
| `/reconcile` | 对账批次（`date` 必填）+ 触发对账 | `reconcile:read` | 触发 `reconcile:handle` |
| `/reconcile/:batchId` | 差异工作台：D01~D07 分组、逐条处理（动作白名单）、报告下载 | `reconcile:read` | 处理差异 `reconcile:handle` |
| `/reports` | 报表：日/周/月、汇总、下钻订单、**服务端导出** | `report:read` | 导出 `data:export` |
| `/users` | 用户管理（数组接口，本地关键词过滤） | `user:manage` | 停用/启用/重置密码 `user:manage`、分配角色 `role:manage` |
| `/roles` | 角色与权限点勾选矩阵（按模块分组） | `role:manage` | 新建角色 `role:manage` |
| `/audit` | 审计日志：哈希链可视化 + 检索 + 一键校验 | `audit:read` | 校验 `audit:read` |
| `/system` | 系统状态：DB/Redis 延迟、卡单、待处理差异、证书告警、审计链、系统约定 | `config:manage` | — |
| `/profile` | 个人设置：账号信息、权限点、绑定 TOTP | 只需登录 | — |
| `/403` `/404` | 错误页 | — | — |

权限点共 15 个，与后端 `Permission` 枚举逐个对应：
`order:read` `order:fix` `refund:create` `refund:approve` `merchant:read` `merchant:manage`
`cert:manage` `reconcile:read` `reconcile:handle` `report:read` `data:export`
`user:manage` `role:manage` `audit:read` `config:manage`。

---

## 门店（store）

门店挂在商户下面，**不单开一级菜单**（避免菜单膨胀）：入口在 `/merchants/:id` 的「门店」卡片。

| 能力 | 接口 | 权限点 |
|---|---|---|
| 门店列表（含停用开关） | `GET /stores?merchantId=&includeDisabled=&limit=` → **纯数组** | `merchant:read` |
| 新建门店 | `POST /stores {merchantId, storeCode, storeName}` → 回读后的 `StoreView` | `merchant:manage` |
| 改名 / 启停用 | `PATCH /stores/{id} {storeName?, status?}` | `merchant:manage` |

约束（前端与后端同源）：

- `storeCode` 6~32 位 `[A-Za-z0-9_-]`，同商户内唯一，**创建后不可修改**（它是小程序多门店切换与对账单筛选的业务标识）；前端校验规则在 `utils/store.ts`，与后端 `Store.CODE_PATTERN` 一致。
- 门店**不能删除**，只能停用：历史订单引用了 `store_id`。停用会二次确认并提示「历史订单仍可查询与对账」。
- 每次改名/启停用 `version + 1`（乐观锁）；并发修改后端返回 `10005`，前端提示「请重试」。
- 越权访问他商户的门店返回 `70002`（403）；门店不存在 `10006`；编码重复/缺 `merchantId` 都是 `10001`。
- 订单列表的门店下拉**依赖已选商户**（`/stores` 的 `merchantId` 必填）；未选商户时禁用并提示「请先选择商户」。订单详情展示门店名 + 编码，且用 `includeDisabled=true` 拉取，保证历史订单指向已停用门店时仍能显示名称。

## 认证与会话的关键行为

| 场景 | 行为 |
|---|---|
| 登录要求两步验证 | `requiresMfa=true` → 输入 6 位动态码 → `/auth/mfa/verify` 换令牌 |
| 登录/`me` 返回 `mustChangePassword=true` | 守卫**只放行 `/change-password`**，其余页面一律重定向（改密后强制重新登录） |
| `10002`（登录态无效） | 单飞刷新令牌 → 重放原请求（并发 401 只发一次 `/auth/refresh`，有测试覆盖） |
| `10009`（TOKEN_REUSED，令牌重放） | **不刷新**，立即清会话并跳登录，文案「令牌已重用，为保护账号安全请重新登录」 |
| `10008`（MFA_REQUIRED） | **不刷新、不清会话**，跳 `/profile?needMfa=1` 引导绑定动态码，文案「请先绑定动态验证码后再继续」 |
| 访问令牌 | 只存在内存（Pinia + `api/http.ts` 模块作用域），**不写 localStorage** |
| 刷新令牌 | 默认只进 `sessionStorage`，可 `VITE_REFRESH_TOKEN_STORAGE=memory` 改为纯内存；推荐后端改 HttpOnly Cookie |
| 登出 | `POST /auth/logout` 带 `{refreshToken}`，后端吊销整族令牌 |

---

## 安全与性能

| 项 | 实现 |
|---|---|
| XSS | 全站 0 处 `v-html` / `innerHTML`；后端文本一律模板插值转义 |
| CSP | 生产构建自动注入 `script-src 'self'`、`frame-ancestors 'none'`（开发模式不注入，避免挡 HMR） |
| 导出 | CSV 加 BOM、单元格转义、公式注入防护（`=`/`+`/`-`/`@` 前置 `'`）；报表导出走后端接口 |
| 金额 | `utils/money.ts` 纯整数运算，`1.15 × 100` 这类浮点陷阱有单元测试 |
| Element Plus | **按需自动导入**（`unplugin-vue-components` + `unplugin-auto-import`，`importStyle: 'css'`）；不再 `app.use(ElementPlus)`、不再引 `dist/index.css`。函数式组件（`ElMessage`/`ElMessageBox`/`ElNotification`/`ElLoading`）的样式在 `src/main.ts` 显式引入 |
| 路由 | 全部业务页面懒加载；`manualChunks` **只拆 `vendor-echarts`**（把 element-plus 塞进 manualChunks 会让 tree-shaking 失效，详见 `vite.config.ts` 注释） |
| ECharts | `echarts/core` + 只注册实际用到的折线图与 grid/tooltip/legend（不是整包，扩展点见 `utils/echarts.ts`） |
| 首屏体积 | 首屏（index.html 预加载集合）gzip 从 428 kB 降到 ~101 kB；总产物 gzip 693 → 544 kB |
| 大表格 | 订单与审计列表 **> 200 行自动启用虚拟滚动**（`components/VirtualTable.vue`，只渲染可视窗口） |
| 分页 | 订单/退款/审计走游标分页 + 触底加载，不做大偏移 `offset` |

---

## 目录结构

```
web/
├── index.html                 # 生产构建时由 vite 插件注入 CSP
├── vite.config.ts             # 别名 @、/api 代理、manualChunks、CSP 注入
├── vitest.config.ts           # jsdom + setupFiles
├── src/
│   ├── main.ts                # Pinia → Mock → 恢复会话 → Router → mount
│   ├── api/
│   │   ├── http.ts            # 令牌注入、trace_id、解包、错误码映射、401 单飞、10008/10009 特判
│   │   ├── types.ts           # 后端 record 的逐字段 TS 映射
│   │   ├── auth|orders|refunds|merchants|reconcile|reports|users|audit|system.ts
│   │   └── mock/              # 假数据生成 + 60 条路由 + axios adapter（含权限与数据范围）
│   ├── router/                # routes.ts（权限码）、guard.ts（纯函数，含强制改密分支）
│   ├── stores/                # auth（内存令牌、权限、mustChangePassword）、app
│   ├── directives/            # v-permission（支持 * 与 order:* 通配、.disable 置灰）
│   ├── components/            # VirtualTable、StatusTag、AmountText、BaseChart、MetricCard…
│   ├── layouts/BasicLayout.vue
│   ├── views/                 # 各业务页面（全部懒加载）
│   ├── utils/                 # money、datetime、dict（枚举字典）、errorCode、download、echarts
│   └── styles/index.css       # 主题变量微调 + 中后台布局
└── tests/                     # 12 个测试文件 / 113 条用例
```

---

## 接后端

```bash
cp .env.example .env.local
# VITE_USE_MOCK=false
# VITE_API_BASE_URL=/api/v1     # 走 vite proxy → http://127.0.0.1:8080
```

生产把 `dist/` 交给 Nginx，并把 `/api` 反代到后端。跨域直连时需后端配合 CORS，且 CSP 的 `connect-src` 要放开该域名。

---

## 脚本

| 命令 | 说明 |
|---|---|
| `pnpm dev` | 开发服务器（127.0.0.1:5173，`/api` 代理到 8080） |
| `pnpm run build` | `vue-tsc --noEmit` 类型检查 + `vite build` |
| `pnpm run test` | Vitest 跑 12 个文件 / 113 条用例 |
| `pnpm run typecheck` | 只做类型检查 |
| `pnpm run preview` | 预览构建产物（4173） |

> 本仓库不使用全局 node/npm，请用 harness 提供的 node 跑 pnpm：

```bash
NODE=/Users/olaf/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/node/bin/node
PNPM=/Users/olaf/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/pnpm/bin/pnpm.mjs
$NODE $PNPM install && $NODE $PNPM run build && $NODE $PNPM run test
```

---

## 测试

| 文件 | 覆盖点 |
|---|---|
| `tests/money.spec.ts` | 分↔元、千分位、负数、`1.15 × 100` 浮点陷阱、非法输入、求和、区间比较 |
| `tests/datetime.spec.ts` | UTC→Asia/Shanghai、日期区间转 ISO 瞬时点、时长、证书剩余天数 |
| `tests/errorCode.spec.ts` | 字符串码表、同码多义时优先后端 message、可刷新/不可刷新认证错误区分 |
| `tests/download.spec.ts` | `Content-Disposition`（含 RFC5987）解析、CSV 转义与公式注入防护 |
| `tests/permission.spec.ts` | `v-permission` 移除/置灰、数组任一命中、`*` 与 `order:*` 通配 |
| `tests/http.spec.ts` | 解包、错误映射、**并发 10002 只刷新一次**、刷新失败清会话、**10009 不刷新**、**10008 不清会话**、三种认证码文案互不相同 |
| `tests/router-guard.spec.ts` | 未登录跳登录、缺权限跳 403、已登录回首页、**必须改密时强制跳改密页** |
| `tests/views.spec.ts` | 登录页/403/404 渲染、主框架菜单按权限过滤 |
| `tests/mock.spec.ts` | **契约全覆盖**（认证/订单/退款/商户证书/对账/报表/用户角色/审计/系统）+ 权限点校验（10003）+ 数据范围过滤 + 差异动作白名单 + 报表口径自洽 |
| `tests/stores.spec.ts` | 门店三条链路：storeCode 校验、`/stores` 契约（merchantId 必填 / 70002 越权 / 10001 重复编码 / 10006 不存在 / version 递增）、商户详情页门店区块渲染 + 非法编码拦截提交 + 停用二次确认发 PATCH |
| `tests/app-smoke.spec.ts` | 用真实路由表 + 真实 Mock 把 15 个路由页面全部挂载一遍（集成冒烟） |

---

## 路线图

- [x] P0：认证（MFA + 强制改密）、仪表盘、商户与证书密钥、订单、退款复核、对账差异工作台、报表、用户角色、审计、系统状态
- [ ] P1：角色编辑接口（后端目前只有 GET/POST `/roles`，前端矩阵暂用于新建）
- [ ] P1：订单详情展示对账状态（需后端 `OrderView` 增加 reconcile 字段）
- [ ] P1：通知中心（企业微信/邮件/Webhook）、分账（服务商模式）
- [ ] P2：移动端审批与看板、多租户隔离视图、电子发票

## 贡献

请先读仓库根目录的 [CONTRIBUTING.md](../../CONTRIBUTING.md) 与 [SECURITY.md](../../SECURITY.md)，提交遵循 Conventional Commits；
资金相关改动（金额、退款、对账）需要至少两人 review。代码风格遵循根目录 `.editorconfig`（2 空格缩进、UTF-8、LF）。

## License

Apache-2.0，见 [LICENSE](../../LICENSE)。
