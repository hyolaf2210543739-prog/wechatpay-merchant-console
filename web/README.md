# 微信支付多商户管理后台 · 前端

> 多商户号、证书、订单、退款与对账，收进一个可追溯的中后台。

本目录是 [微信支付多商户管理后台](../../README.md) 的**管理端前端**，基于 Vue 3.5 + TypeScript + Vite 7 + Element Plus。
UI 全中文，内置 Mock 数据，**不启动后端也能跑起来看全部页面**。

---

## 30 秒启动

```bash
cd web
pnpm install
VITE_USE_MOCK=true pnpm dev        # 打开 http://127.0.0.1:5173
```

想直接部署一份纯前端演示站（无后端）：

```bash
VITE_USE_MOCK=true pnpm run build   # 产物在 dist/，Mock 代码是独立懒加载 chunk
pnpm run preview                    # http://127.0.0.1:4173
```

> 不设置 `VITE_USE_MOCK` 时，Mock 代码会被完全 tree-shake 掉，不会进入生产包。

演示账号（Mock 模式）：

| 账号 | 密码 | 说明 |
|---|---|---|
| `admin` | `demo123456` | 超级管理员（**需要动态码 `123456`**） |
| `finance01` | `demo123456` | 财务：可复核退款、处理对账差异 |
| `demo` | `demo123456` | 运营：订单/商户操作，看不到用户与审计 |

> `admin` 走两步验证，用 `123456` 通过；其余账号直接登录。
>
> Mock 模式的「服务端状态」（令牌表、新增的订单/退款/差异处理结果）只在内存里，
**刷新页面后需要重新登录**、改动也会重置。接上真实后端后不存在这个问题。

---

## 页面与权限映射

菜单由 `permissions` 过滤；按钮用 `v-permission` 控制；路由守卫对缺少权限点直接跳 `/403`。

| 路由 | 页面 | 路由级权限点 | 主要操作按钮（按钮级权限点） |
|---|---|---|---|
| `/login` | 登录（账号密码 → 6 位动态码） | 公开 | — |
| `/` | 仪表盘：指标卡 + 交易趋势 + 商户排行 + 待办告警 | `dashboard:view` | — |
| `/merchants` | 商户列表 | `merchant:view` | 新增 `merchant:create`、改费率 `merchant:update`、启用 `merchant:enable`、停用 `merchant:disable` |
| `/merchants/:id` | 商户详情：费率、启停用、`sub_appid` 绑定、商户证书、平台证书 | `merchant:view` | 绑 AppID `merchant:subappid`、证书管理 `merchant:cert:manage` |
| `/orders` | 订单列表（游标分页 + 虚拟滚动 + 金额区间 + 导出） | `order:view` | 创建 `order:create`、导出 `order:export` |
| `/orders/:outTradeNo` | 订单详情：金额拆解、状态时间线、关联退款、渠道原始报文 | `order:view` | 关单 `order:close`、查单 `order:query`、发起退款 `refund:create` |
| `/refunds` | 退款列表 + 复核弹窗（大额双人复核提示） | `refund:view` | 复核 `refund:approve`、查退款 `refund:query`、发起 `refund:create` |
| `/reconcile` | 对账批次列表 + 触发对账 | `reconcile:view` | 触发 `reconcile:run` |
| `/reconcile/:batchId` | 差异工作台：D01~D07 分组统计、逐条处理、报告下载 | `reconcile:view` | 处理差异 `reconcile:handle`、下载报告 `reconcile:report` |
| `/reports` | 报表中心：日/周/月切换、汇总、下钻到明细、导出 | `report:view` | 导出 `report:export` |
| `/users` | 用户管理 | `user:view` | 新增 `user:create`、编辑 `user:update`、重置密码 `user:reset-password`、分配角色 `user:assign-role` |
| `/roles` | 角色与权限点勾选矩阵 | `role:view` | 新增 `role:create`、编辑 `role:update` |
| `/audit` | 审计日志：哈希链可视化 + 检索 | `audit:view` | 校验哈希链 `audit:verify` |
| `/system` | 系统健康看板 + 配置 | `system:view` | — |
| `/profile` | 个人设置：改密码、绑定 TOTP | 只需登录 | — |
| `/403` `/404` | 错误页 | — | — |

权限点共 35 个，分组见 `src/api/mock/data.ts` 的 `PERMISSION_CATALOG`（与后端 `/permissions` 返回一致）。

---

## 功能勾选表

| 模块 | 能力 | 状态 |
|---|---|---|
| 认证 | 账号密码登录、MFA 两步验证、刷新令牌、登出 | ✅ |
| 认证 | 修改密码、绑定 TOTP（显示 Base32 密钥与 otpauth 链接） | ✅ |
| 仪表盘 | 今日交易/退款/实收/手续费/订单数、30 天趋势、商户 Top5、待办告警 | ✅ |
| 商户 | 列表/筛选/新增、详情、改费率、启用停用、`sub_appid` 绑定 | ✅ |
| 证书 | 商户证书列表/上传/轮换/吊销、平台证书列表、到期提醒 | ✅ |
| 订单 | 列表（游标分页 + 200 行以上虚拟滚动）、状态/商户/金额区间/日期筛选、创建、详情、关单、主动查单、CSV 导出 | ✅ |
| 退款 | 列表、发起（部分退款）、大额双人复核弹窗、查询 | ✅ |
| 对账 | 批次列表、触发对账、批次详情、D01~D07 分组统计、逐条处理（动作白名单按差异码限制）、CSV 报告下载 | ✅ |
| 报表 | 日/周/月切换、汇总卡、明细表、下钻订单、导出、口径说明 | ✅ |
| 用户与角色 | 用户 CRUD、重置密码、分配角色；角色权限点勾选矩阵、数据权限 | ✅ |
| 审计 | 检索（操作人/动作/资源/时间）、哈希链可视化、一键校验 | ✅ |
| 系统 | 健康看板（DB/Redis/队列/卡单/差异/审计链）、证书到期、配置项（敏感项脱敏） | ✅ |
| 通用 | 403/404、路由懒加载、按钮级权限、金额全整数「分」、时间统一 Asia/Shanghai | ✅ |

---

## 架构

```
web/
├── index.html                 # 生产构建时由 vite 插件注入 CSP
├── vite.config.ts             # 别名 @、/api 代理、manualChunks 拆包、CSP 注入
├── vitest.config.ts           # jsdom 环境 + setupFiles
├── src/
│   ├── main.ts                # 启动顺序：Pinia → Mock → 恢复会话 → Router → mount
│   ├── App.vue                # el-config-provider（中文 locale）
│   ├── api/
│   │   ├── http.ts            # axios 实例：注入令牌/trace_id、解包、错误码映射、401 刷新单飞
│   │   ├── types.ts           # 后端契约类型（金额一律 *Cents: number）
│   │   ├── auth|orders|refunds|merchants|reconcile|reports|users|audit|system.ts
│   │   ├── params.ts          # 查询参数清洗（丢掉空条件）
│   │   └── mock/              # 数据生成 + 路由表 + axios adapter（覆盖全部契约接口）
│   ├── router/                # routes.ts（含 meta.permission）、guard.ts（纯函数，可单测）
│   ├── stores/                # auth（内存令牌 + 权限判断）、app（侧边栏折叠）
│   ├── directives/            # permission.ts（v-permission / .disable）
│   ├── components/            # VirtualTable、StatusTag、AmountText、BaseChart、MetricCard…
│   ├── layouts/BasicLayout.vue
│   ├── views/                 # 各业务页面（全部路由懒加载）
│   ├── utils/                 # money、datetime、dict、errorCode、download、echarts（按需引入）
│   ├── types/table.ts         # 虚拟表格列类型
│   └── styles/index.css       # 主题变量微调 + 中后台布局样式
└── tests/                     # 10 个测试文件 / 77 条用例
```

数据流：

```
View ──> api/*.ts ──> api/http.ts ──┬──> 真实后端 /api/v1/**
                                   └──> mock adapter（VITE_USE_MOCK=true）
                              ↓
                    统一 {code,message,data,trace_id} 解包 + 中文错误文案
```

---

## 接后端

1. 复制环境变量：`cp .env.example .env.local`
2. 关闭 Mock 并指向后端：
   ```dotenv
   VITE_USE_MOCK=false
   VITE_API_BASE_URL=/api/v1        # 走 vite proxy → http://127.0.0.1:8080
   ```
   跨域直连时改成完整地址（此时需要后端配合 CORS，且生产 CSP 的 `connect-src` 要放开该域名）。
3. `pnpm dev`；生产构建 `pnpm run build` 后把 `dist/` 交给 Nginx，并把 `/api` 反代到后端。

后端需要满足的约定（详见交付报告「契约偏差」一节）：

- 响应统一 `{code,message,data,trace_id}`，成功 `code === 0`；
- 分页统一游标：`data = { items, nextCursor }`；
- 所有金额字段为**整数分**；
- 时间统一 ISO-8601 UTC，前端展示转 `Asia/Shanghai`；
- 建议后端把刷新令牌放进 `HttpOnly + Secure + SameSite=Strict` Cookie，并在 `/auth/me` 增补 `mfaBound`。

---

## 安全设计

| 项 | 实现 |
|---|---|
| 访问令牌 | 仅存于内存（Pinia + `api/http.ts` 模块作用域），**不写 localStorage** |
| 刷新令牌 | 默认只写 `sessionStorage`（关闭标签页即失效），可用 `VITE_REFRESH_TOKEN_STORAGE=memory` 改为纯内存；推荐后端改用 HttpOnly Cookie |
| 401 处理 | 单飞刷新 + 等待队列，并发 401 只发一次 `/auth/refresh`；失败即清会话跳登录 |
| XSS | 全站不使用 `v-html` / `innerHTML`，所有后端文本走模板插值转义 |
| CSP | 生产构建自动注入 `script-src 'self'`、`frame-ancestors 'none'`（开发模式不注入，避免挡 HMR） |
| 前端不做安全判断 | 金额校验、权限校验只用于体验，权威判定在后端 |
| 导出 | CSV 加 BOM + 单元格转义 + 公式注入防护（`=`/`+`/`-`/`@` 前置 `'`） |

---

## 性能

- 全部业务路由懒加载；`manualChunks` 拆出 `vendor-vue` / `vendor-element` / `vendor-echarts`；
- ECharts 按需引入（`echarts/core` + 折线/柱/饼 + 必要组件），不是整包；
- 订单列表与审计日志在 **> 200 行时启用虚拟滚动**（`components/VirtualTable.vue`：只渲染可视窗口 + overscan），几千行不卡；
- 订单/审计列表用游标分页 + 触底加载，不做大偏移 `offset`；
- 图表在无 Canvas 环境（含 jsdom）自动降级，不影响页面其余部分。

---

## 脚本

| 命令 | 说明 |
|---|---|
| `pnpm dev` | 开发服务器（127.0.0.1:5173，`/api` 代理到 8080） |
| `pnpm run build` | `vue-tsc --noEmit` 类型检查 + `vite build` |
| `pnpm run test` | Vitest 跑 10 个文件 / 77 条用例 |
| `pnpm run test:watch` | 监听模式 |
| `pnpm run typecheck` | 只做类型检查 |
| `pnpm run preview` | 预览构建产物（4173） |

> 本仓库不使用全局 node/npm，请用 harness 提供的 node 跑 pnpm（见下）。

```bash
NODE=/Users/olaf/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/node/bin/node
PNPM=/Users/olaf/.dsh/dsh-runtimes/dsh-primary-runtime/dependencies/pnpm/bin/pnpm.mjs
$NODE $PNPM install && $NODE $PNPM run build && $NODE $PNPM run test
```

---

## 测试

| 文件 | 覆盖点 |
|---|---|
| `tests/money.spec.ts` | 分↔元格式化、千分位、负数、`1.15 × 100` 浮点陷阱、非法输入、求和、区间比较 |
| `tests/datetime.spec.ts` | UTC→Asia/Shanghai、日期区间转 ISO、时长、证书剩余天数 |
| `tests/errorCode.spec.ts` | 业务码→中文文案、HTTP 兜底、登录态判定、成功码兼容 |
| `tests/download.spec.ts` | `Content-Disposition` 文件名解析、CSV 转义与公式注入防护、Blob 下载 |
| `tests/permission.spec.ts` | `v-permission` 移除/置灰、数组任一命中、`*` 与 `order:*` 通配 |
| `tests/http.spec.ts` | trace_id 注入、响应解包、错误码映射、**并发 401 只刷新一次**、刷新失败清理会话 |
| `tests/router-guard.spec.ts` | 未登录跳登录（带 redirect）、缺权限跳 403、已登录访问登录页回首页 |
| `tests/views.spec.ts` | 登录页/403/404 渲染、主框架菜单按权限过滤 |
| `tests/mock.spec.ts` | **契约全覆盖**：认证、订单、退款、商户证书、对账、报表、用户角色、审计、系统；并校验报表口径自洽 |
| `tests/app-smoke.spec.ts` | 用真实路由表 + 真实 Mock 把 15 个路由页面全部挂载一遍（集成冒烟） |

---

## 路线图

- [x] P0：认证（MFA）、仪表盘、商户与证书、订单、退款复核、对账差异工作台、报表、用户角色、审计、系统健康
- [ ] P1：通知中心（企业微信/邮件/Webhook）、分账（服务商模式）、开放 API Key 管理
- [ ] P1：ECharts 之外的图表主题切换、报表自定义维度
- [ ] P2：移动端审批与看板、多租户隔离视图、电子发票

## 贡献

请先读仓库根目录的 [CONTRIBUTING.md](../../CONTRIBUTING.md) 与 [SECURITY.md](../../SECURITY.md)，提交遵循 Conventional Commits；
资金相关改动（金额、退款、对账）需要至少两人 review。代码风格遵循根目录 `.editorconfig`（2 空格缩进、UTF-8、LF）。

## License

Apache-2.0，见 [LICENSE](../../LICENSE)。
