# 部署与运维手册

> 这份文档回答什么问题：怎么把服务跑起来、每个环境变量是什么/能不能不填/怎么生成、怎么升级回滚、挂了怎么排查。

---

## 0. 先说清楚：现在能部署到什么程度

| 能力 | 状态 |
|---|---|
| MySQL 8.4 + Flyway 自动建表（**V1–V5**） | ✅ 可用 |
| `deploy/`（compose + nginx + MySQL 初始化/最小权限 + Prometheus/Grafana） | ✅ **已交付 13 个文件**；⚠️ **未在本机验证**（开发机没有 Docker） |
| `scripts/`（一键部署 / 备份 / 恢复演练 / 冒烟 / 密钥生成 / 密钥扫描） | ✅ 已交付 6 个脚本；⚠️ 同上未实测 |
| 镜像构建（`server/Dockerfile`、`web/Dockerfile`） | ✅ 已交付（多阶段、非 root、只读根）；⚠️ 未实测 |
| 服务端以 MySQL 启动 | ✅ 可用（需 JDK 17 + Maven，或自行构建镜像） |
| `dev` 档（H2 内存库，无需 MySQL/Redis） | ✅ **可跑**：`db/test/h2-schema.sql` 已随 `pay-adapter-persistence` 的 `src/main/resources` 发布；`dev` 档关掉 Redis 与定时任务，并显式 `management.health.redis.enabled=false`（否则健康检查会因 Redis 不可达整体 503） |
| 服务端测试 | ✅ `mvn -B verify` 全绿（**587** 个测试，最新 CI） |
| `docker compose up -d` 一键起全栈 | ✅ 已具备（7 服务 + 监控 profile），但**首次部署必须走 `bash scripts/deploy.sh`**（见第 1 节） |
| 国内网络下的镜像拉取 | ⚠️ 未验证：`mysql:8.4.3` / `redis:7.4.1-alpine` / `prom/prometheus:v2.55.1` / `grafana/grafana:11.3.0` 需能拉到（或自行镜像到私有仓库） |
| 新机器 30 分钟完成首笔测试支付 | ⬜ 未验证（需要真实商户号 + 已备案回调域名） |

所以本手册给三条路径：**一键部署脚本**（推荐，已交付待验证）、**`dev` 档本地体验**（已验证可跑）、
**手工部署**（无 Docker 时）。三条路径的差异只在前置依赖，业务流程完全一致。

---

## 0. 部署前的 SQL 语法自检（CI 已内置）

```bash
pip install sqlglot==30.38.0
python3 scripts/validate-sql.py     # 校验 V1~V5 迁移 + deploy/mysql 下全部 SQL
```

本机没有 MySQL 时，这是"DDL 不会在部署那天才炸"的最低成本保障。它只做**语法**校验，
语义（索引名长度、collation 支持、权限语句行为）仍需在真实 MySQL 8 上跑一次——
见 §1.7 验证清单第 3 项。

## 1. 一键部署（推荐，`scripts/deploy.sh`）

### 1.1 先看三条会踩坑的硬约束

1. **首次部署必须用 `bash scripts/deploy.sh`，不要直接 `docker compose up -d`**。
   `deploy/certs/` 初始为空，而 `deploy/nginx.conf` 里 443 的证书路径指向它——
   直接 `up` 的结果是 **nginx 起不来**。`deploy.sh` 在缺失时会生成自签证书（**仅联调可用，生产必须换正式证书**）。
2. **绝不要 `source deploy/.env`**。`.env` 里有 `WXMC_RECONCILE_CRON=0 0 2 * * *` 这类**含空格**的值，
   `source` 会把它们拆词并当命令执行。所有脚本都用 `env_get` 逐行解析（`scripts/deploy.sh` 头部注释写明了原因）。
3. **`WXMC_CONSOLE_DOMAIN` 与 `WXMC_NOTIFY_DOMAIN` 必须是两个不同域名**（企划书 11.4）：
   回调域名被刷/被封时可以单独在 DNS/WAF 上处置，不影响管理后台登录。`deploy.sh` 会校验二者不同。

### 1.2 标准流程

```bash
cd deploy
cp .env.example .env && chmod 600 .env
bash ../scripts/gen-keys.sh          # 只打印密钥，不写文件（避免密钥落盘的历史版本）
vim .env                             # 把打印结果填进去，替换所有 CHANGE_ME_*

bash ../scripts/deploy.sh --check-only   # ① 只做前置检查（首次上机建议先跑）
bash ../scripts/deploy.sh                # ② 起栈 → 等健康 → 等 db-grants → 冒烟
bash ../scripts/smoke-test.sh            # ③ 也可单独再跑一次冒烟
```

`deploy.sh` 的顺序（脚本内 8 步）：
前置检查（docker/compose/daemon/磁盘/端口）→ `.env` 深度校验（必填非空、非占位符、
**KEK 解码后必须正好 32 字节**、口令字符集合法）→ 提示密钥生成（**不代写 `.env`**）→
缺证书则生成自签 → `compose config -q` 语法/插值校验 → `up -d` → 等 mysql/redis/server/web 健康 →
**等一次性服务 `wxmc-db-grants` 成功**（最小权限收紧，失败即中止）→ 冒烟 → 打印访问地址与下一步。

常用开关：`--build`（发版强制重建镜像）、`--monitoring`（连带起 prometheus + grafana）、
`--skip-smoke`（仅排障）、`--check-only`。

### 1.3 compose 里的 7 个服务

| 服务 | 容器名 | 作用 | 说明 |
|---|---|---|---|
| `mysql` | `wxmc-mysql` | MySQL **8.4.3** | 执行 `deploy/mysql/init/*.sql`（建库/账号/时区/严格模式/慢查询 200ms） |
| `redis` | `wxmc-redis` | Redis **7.4.1-alpine** | `--requirepass` 注入口令；`redis.conf` 关危险命令 |
| `wxmc-server` | `wxmc-server` | 应用（JRE 17） | `depends_on` mysql+redis `service_healthy`；`read_only` + `cap_drop: ALL` |
| `wxmc-web` | `wxmc-web` | Nginx 托管前端 + 反代 `/api`、`/notify` | **只它发布 80/443** |
| `db-grants` | `wxmc-db-grants` | 一次性作业：**两阶段授权**的第二阶段 | 等 server 健康（= Flyway 已建完表）后把权限收紧为最小集 |
| `prometheus` | `wxmc-prometheus` | 指标抓取 + 10 条告警规则 | 仅 `--profile monitoring` |
| `grafana` | `wxmc-grafana` | 资损看板（6 panel） | 仅 `--profile monitoring`；只绑 `127.0.0.1:${WXMC_GRAFANA_PORT}` |

网络分两层：`wxmc-edge`（对外）与 `wxmc-back`（**`internal: true`，无外网出口**），
mysql/redis/一次性作业/监控都挂在内侧——这样即使应用被攻破也拿不到"直连外网"的通道。
所有服务都带 `healthcheck` + `depends_on: condition: service_healthy`。

### 1.4 最小权限的落地方式（两阶段授权）

`deploy/mysql/init/01-users.sql` 只建账号与基线（此时表还不存在，无法做表级授权）；
真正的最小权限由 `deploy/mysql/grants/01-app-grants.sql` + `apply-grants.sh` 在**迁移完成后**施加：

| 账号 | 库级权限 | 表级 UPDATE/DELETE |
|---|---|---|
| 应用账号 `WXMC_DB_USER` | `SELECT, INSERT` + Flyway 需要的 DDL | **仅 26 张表白名单**；`audit_log` / `order_state_log` / `secret_audit` **不在白名单**（只有 INSERT+SELECT）；`audit_chain_head` 必须在白名单（链尾指针要 UPDATE） |
| 只读报表账号 `WXMC_DB_READONLY_USER` | `SELECT` | 无 |
| 备份账号 `WXMC_DB_BACKUP_USER` | `SELECT, LOCK TABLES, SHOW VIEW, EVENT, TRIGGER` | 无 |

脚本**做硬校验**：若应用账号在任何非白名单表上残留 `UPDATE`/`DELETE`，**部署直接失败**。
每次发布都会重跑该文件，把权限拉回白名单（幂等）。

> 已知取舍：应用账号保留 DDL（`CREATE/ALTER/DROP/INDEX/REFERENCES`），因为 Flyway 与应用共用一套
> datasource。要彻底分离需给 Flyway 单独配 datasource（P2）。这是**有意的摩擦**：
> 新表默认不可改不可删，要改必须在白名单里显式加一行并被 review。

### 1.5 Nginx 做了什么（`deploy/nginx.conf`）

- TLS **1.2+**、HSTS、CSP、`X-Frame-Options`、`X-Content-Type-Options`、`Referrer-Policy`；
- 三档 `limit_req`（常规 / 登录 / 回调）；
- `/notify/` **独立 server 块**：只接受 `POST`、`client_max_body_size 64k`（与后端的 64KB 校验双层兜底）；
- `/actuator/` 在公网**一律 404**（指标由 Prometheus 走容器网络直连 8080 抓）；
  但保留两个**无细节探针**给云 LB 用：`/healthz`（返回 `ok`）与 `/readyz`（代理到 `/actuator/health/readiness`，204/200）；
- `location ^~ /notify/` 在**管理后台域名上直接 404**——回调路径只属于回调域名，出现即视为配置串味或探测；
- 登录/二次验证独立更严的 `limit_req` + `limit_conn`（撞库防护）；
- 静态资源预压缩（gzip）+ 长缓存。

### 1.6 手工部署（没有 Docker 时）



#### 1.6.1 前置

- JDK 17（`java -version` 为 17）
- Maven 3.9+
- MySQL 8.0（InnoDB，`utf8mb4`）
- 可选：Redis 7（不装也能跑，见 `wxmc.redis.enabled`）
- 一台能跑 Nginx 的机器（TLS 终结 + 反向代理）

#### 1.6.2 建库建账号

```sql
CREATE DATABASE wxmc DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'wxmc'@'%' IDENTIFIED BY '<强口令>';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON wxmc.* TO 'wxmc'@'%';

-- 建议（`deploy/mysql-init.sql` 待补）：审计表的应用账号只给 INSERT/SELECT
-- 现实做法是分成两个账号：业务账号无 audit_log 的 UPDATE/DELETE 权限。
```

> 表结构由 **Flyway** 自动创建（`V1__init_schema.sql` → `V2__seed_rbac.sql` → `V3__audit_chain_head.sql` → `V4__merchant_secrets.sql`），
> 不要手工建表。`V2` 会插入 15 个权限点与 4 个内置角色（`SUPER_ADMIN`/`FINANCE`/`OPERATOR`/`AUDITOR`）。

#### 1.6.3 构建

```bash
cd server
mvn -B -ntp verify            # 编译 + 单测 + Checkstyle + JaCoCo 覆盖率门禁
# 产物：server/pay-bootstrap/target/wxmc-server.jar（finalName 已配好）
```

深度检查（发版前）：`mvn -B -ntp -Pdeep-audit verify`（启用 SpotBugs，`effort=Max`/`threshold=Low`）。

#### 1.6.4 注入环境变量并启动

```bash
export WXMC_DB_URL='jdbc:mysql://127.0.0.1:3306/wxmc?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true'
export WXMC_DB_USER='wxmc'
export WXMC_DB_PASSWORD='<强口令>'
export WXMC_JWT_SECRET="$(openssl rand -base64 48)"        # 必填，≥32 字节
export WXMC_KEK_BASE64="$(openssl rand -base64 32)"        # 必填，信封加密主密钥
export WXMC_ADMIN_INITIAL_PASSWORD='<≥12 位且含三类字符>'    # 首次启动必填
export WXMC_NOTIFY_URL_TEMPLATE='https://notify.example.com/notify/wechat/{merchantId}'
export WXMC_ALLOWED_ORIGINS=''                              # 同源部署留空

java -jar server/pay-bootstrap/target/wxmc-server.jar
```

启动成功的判据（按日志顺序）：

1. `信封加密已启用，当前 KEK=kek-v1（版本 1）；可用历史 KEK 数量=0`
2. Flyway 迁移完成（4 个脚本）
3. `已创建初始管理员账号 admin：首次登录后必须修改口令并绑定 MFA（动态码）`
4. Tomcat 监听 `8080`

健康检查（**需要 `config:manage` 权限**，不是匿名接口）：

```bash
curl -s http://127.0.0.1:8080/actuator/health          # 匿名可访问（探针用）
curl -s http://127.0.0.1:8080/actuator/prometheus | head
```

#### 1.6.5 前端

```bash
cd web && pnpm install
VITE_USE_MOCK=false VITE_API_BASE_URL=/api/v1 pnpm run build   # 产物 dist/ 交给 Nginx
```

Nginx 反代 `/api/` → `http://127.0.0.1:8080`，并**必须**用 `$remote_addr` **覆写** `X-Forwarded-For`
（`deploy/nginx.conf` 已经这么写），同时把应用侧 `WXMC_TRUST_FORWARDED_HEADERS=true`：
两者是配套的——只开开关而不覆写，等于让客户端自己声明 IP（详见 [安全文档 13.4](security.md#134-网络与部署)）。

```nginx
proxy_set_header X-Forwarded-For $remote_addr;   # 覆盖而不是追加，否则 IP 限流可被伪造
proxy_set_header X-Forwarded-Proto $scheme;
```

### 1.7 部署验证清单（**当前状态：待部署环境验证**）

`deploy/` 与 `scripts/` 是交付物，但**开发机没有 Docker，所以下面每一项都尚未在真实环境跑过**。
上机时请按顺序过一遍，任一项失败请先修再往下：

| # | 验证项 | 命令 / 判据 |
|---|---|---|
| 1 | compose 语法与变量插值 | `docker compose -f deploy/docker-compose.yml config -q` |
| 2 | 镜像 tag 都可拉取 | `docker manifest inspect mysql:8.4.3`（对 4 个基础镜像 + 自建 2 个镜像逐个确认） |
| 3 | 一键部署前置检查 | `bash scripts/deploy.sh --check-only` |
| 4 | Nginx 配置自检 | `docker run --rm -v "$PWD/deploy/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:alpine nginx -t` |
| 5 | MySQL 8.4 上 init + grants 可执行 | 起 mysql 后 `docker compose logs wxmc-db-grants` 应显示授权成功；再跑一次应幂等通过 |
| 6 | 应用可启动并完成迁移 | `wxmc-server` 健康；日志里 Flyway 显示 V1–V5 |
| 7 | 双域名 HTTPS（SNI） | `curl -kI https://$WXMC_CONSOLE_DOMAIN`、`curl -kI https://$WXMC_NOTIFY_DOMAIN` 都通 |
| 8 | 回调只收 POST | `curl -k -X GET https://$WXMC_NOTIFY_DOMAIN/notify/wechat/1` 应 405/404，POST 才进入验签 |
| 9 | `/actuator` 公网不可达 | `curl -kI https://$WXMC_CONSOLE_DOMAIN/actuator/prometheus` 应 404 |
| 10 | 冒烟 | `bash scripts/smoke-test.sh`（MFA 挑战会被记为 SKIP，不是失败） |
| 11 | 备份 + 恢复演练 | `bash scripts/backup.sh` 产出 2 个 `.enc` + 1 个 `.sha256`；`bash scripts/restore.sh --drill --file …` 走临时库并核对行数/金额/审计链头 |
| 12 | 监控自动加载 | `--profile monitoring` 起后，Grafana 里能看到「资损看板」（6 panel），Prometheus 有 10 条规则 |
| 13 | 密钥扫描 | `bash scripts/secret-scan.sh` 通过（无密钥入库） |

## 2. 三档部署拓扑（与 [服务端文档](server.md#5-三档规模配置) 对应）

| 档位 | 拓扑 | 关键点 |
|---|---|---|
| 小型（1 万笔/天） | 单机：Nginx + 应用 + MySQL（同机）+ Redis 可选 | 必须 `wxmc.redis.enabled=false` 或装 Redis；单实例语义 |
| 中型（10 万笔/天） | Nginx + 应用 ×2 + MySQL 4C8G + Redis | **必须开 Redis**（幂等/锁跨实例），定时任务需分布式调度或只在一台开 |
| 大型（100 万笔/天） | 应用 ×2 起 + MySQL 主从 + Redis Cluster + 独立账单存储 | 读写分离/归档/OLAP 需额外开发（未实现） |

---

## 3. 环境变量全表

**图例**：`✅ 生效` = 有代码/配置读取；`⬜ 未实现` = 键存在但功能未做。
本表以 `server/pay-bootstrap/src/main/resources/application.yml` 与
`CryptoConfiguration` / `WechatConfiguration` / `BillStorageConfiguration` 的**实际读取点**为准，
已与代码逐键核对（历史版本里 `wxmc.crypto.kek-*`、`wxmc.storage.bill-dir`、`wxmc.wechat.api-base-url`
三处错位**已修正**）。

### 3.1 必填（缺失会拒绝启动）

| 环境变量 | 用途 | 默认 | 怎么生成 |
|---|---|---|---|
| `WXMC_JWT_SECRET` | 管理端/小程序令牌 HS256 密钥 | 无（**缺失即启动失败**） | `openssl rand -base64 48`（≥32 字节，`JwtTokenIssuer` 构造时校验） |
| `WXMC_KEK_BASE64` | 信封加密主密钥（KEK） | 无（**缺失即启动失败**） | `openssl rand -base64 32`（解码后必须正好 32 字节） |
| `WXMC_ADMIN_INITIAL_PASSWORD` | 首启创建的管理员口令 | 无（首次启动缺失即失败） | 自定：≥12 位、含大写/小写/数字/符号至少三类、不含用户名 |
| `WXMC_DB_PASSWORD` | 数据库口令 | 空 | 数据库侧设定（`dev` 档用 H2 不需要） |

> **KEK 不走 Spring 配置**：`EnvelopeCipher` 直接读环境变量
> `WXMC_KEK_BASE64`（必填）、`WXMC_KEK_VERSION`（默认 1）、`WXMC_KEK_ID_<版本>`（轮换期保留旧版本）。
> 这样"主密钥"只有一条进入路径，减少它出现在配置文件/日志里的机会——`application.yml` 里也已注明这一点。
>
> `WXMC_ADMIN_INITIAL_PASSWORD` 只在**库中没有任何用户**时使用；之后启动会被忽略
> （日志：`已存在用户，跳过初始化管理员创建`）。本地演示可设
> `WXMC_BOOTSTRAP_ALLOW_INSECURE_START=true` 跳过（会明确 WARN，且系统没有任何可用账号）。

### 3.2 数据源、Redis 与代理

| 环境变量 | 对应属性 | 默认 | 说明 |
|---|---|---|---|
| `WXMC_DB_URL` | `spring.datasource.url` | `jdbc:mysql://localhost:3306/wxmc?...serverTimezone=UTC...` | 生产建议显式写全参数 |
| `WXMC_DB_USER` | `spring.datasource.username` | `wxmc` | |
| `WXMC_DB_POOL_SIZE` | `spring.datasource.hikari.maximum-pool-size` | `24` | 公式 `CPU×2+磁盘数`；中型 20–30；观 `hikaricp_connections_pending` |
| `WXMC_FLYWAY_ENABLED` | `spring.flyway.enabled` | `true` | 生产**不要**关；`clean-disabled: true` 已写死 |
| `WXMC_REDIS_HOST` / `WXMC_REDIS_PORT` / `WXMC_REDIS_PASSWORD` | `spring.data.redis.*` | `localhost` / `6379` / 空 | |
| `WXMC_REDIS_ENABLED` | `wxmc.redis.enabled` | `true` | ✅ `true` → `RedisInfraConfiguration`（连不上自动退化到进程内实现）；`false` → `InMemoryInfraConfiguration`（**仅单实例**）。`dev` 档设为 `false` |
| `WXMC_TRUST_FORWARDED_HEADERS` | `wxmc.security.trust-forwarded-headers` | **`false`** | ✅ **默认不信任 `X-Forwarded-For`**。只有部署在"会覆写该头"的代理之后才设 `true`，否则 IP 可被伪造（绕过限流 / 污染审计 IP）。启动时 `ProxyTrustInitializer` 会打一条日志说明当前取值 |

### 3.3 安全

| 环境变量 | 对应属性 | 默认 | 说明 |
|---|---|---|---|
| `WXMC_ALLOWED_ORIGINS` | `wxmc.security.allowed-origins` | 空（**不开放任何跨域**） | 逗号分隔；同源部署留空 |
| `WXMC_KEK_VERSION` / `WXMC_KEK_ID_<版本>` | 由 `EnvelopeCipher` 直读 | `1` / 无 | ✅ 当前加密版本 + 历史版本（只用于解密），探测 1~16 版 |

> `wxmc.security.access-token-ttl`（15m）、`mfa-challenge-ttl`（5m）、
> `ip-rate-limit-per-second`（100）、`ip-rate-limit-burst`（200）在 yml 里是固定默认值，
> 如需调整用 `--wxmc.security.xxx=` 或 `SPRING_APPLICATION_JSON`。

### 3.4 微信支付（全部在 `wxmc.wechat.pay.*` 下）

| 环境变量 | 对应属性 | 默认 | 说明 |
|---|---|---|---|
| `WXMC_WECHAT_API_BASE` | `wxmc.wechat.pay.api-base-url` | `https://api.mch.weixin.qq.com` | 支付 APIv3 地址 |
| `WXMC_WECHAT_TOKEN_BASE` | `wxmc.wechat.pay.token-base-url` | `https://api.weixin.qq.com` | `code2session` / `access_token` |
| `WXMC_WECHAT_UA` | `wxmc.wechat.pay.user-agent` | `wxmc-wechat-adapter/0.1.0` | 便于微信侧排障定位 |
| `WXMC_NOTIFY_URL_TEMPLATE` | `wxmc.wechat.notify-url-template` | `https://notify.example.com/notify/wechat/{merchantId}` | ✅ **必改**：`NotifyUrlProvider` 用它拼回调地址。前端**不能**指定 `notify_url`（防 SSRF / 回调劫持） |
| `WXMC_PLATFORM_CERT_CRON` | `wxmc.wechat.pay.platform-cert-refresh-cron` | `0 30 3 * * *` | ✅ 平台证书每日全量刷新（`ScheduledJobs.refreshPlatformCertificates`） |

其余 `wxmc.wechat.pay.*` 项在 yml 内固定为安全默认值（可用 `--` 或环境变量按 Spring 宽松绑定覆盖）：

| 属性 | 默认 | 为什么是这个值 |
|---|---|---|
| `connect-timeout` / `request-timeout` | `5s` / `15s` | 连接超时要短（快速失败），读超时要能覆盖账单下载 |
| `max-response-bytes` | `33554432`（32MB） | 超限直接失败且**不可重试**，防异常响应打满堆 |
| `notify-timestamp-tolerance` | `5m` | 回调时间戳窗口；**生产不要调大**（窗口越大重放窗口越大） |
| `platform-cert-min-refresh-interval` | `30s` | 未命中强刷的节流窗口（防伪造序列号放大攻击） |
| `platform-cert-expiry-warning-window` | `7d` | 平台证书到期告警窗口 |
| `channel-cache-ttl` / `credential-cache-ttl` | `10m` / `10m` | 证书/密钥轮换后最长生效延迟 |

### 3.5 存储与定时任务

| 环境变量 | 对应属性 | 默认 | 说明 |
|---|---|---|---|
| `WXMC_BILL_DIR` | `wxmc.bill.dir` | `./data/bills` | ✅ **必须挂持久卷**（账单是审计证据，容器重建丢了等于没有留痕） |
| `WXMC_JOBS_ENABLED` | `wxmc.jobs.enabled` | `true` | ✅ **已生效**：`ScheduledJobs` 上有 `@ConditionalOnProperty(name="wxmc.jobs.enabled", matchIfMissing=true)`；设 `false` 真的不会注册任何定时任务（`dev` 档就是这么关的） |
| `WXMC_RECONCILE_CRON` | `wxmc.jobs.reconcile-cron` | `0 0 2 * * *` | 日终对账（须 08:00 前跑完） |
| `WXMC_REPORT_CRON` | `wxmc.jobs.report-cron` | `0 30 7 * * *` | 报表预聚合 |
| `WXMC_AUDIT_CHAIN_CRON` | `wxmc.jobs.audit-chain-cron` | `0 0 3 * * *` | 审计链校验 |
| `WXMC_CERT_RETIRE_CRON` | `wxmc.jobs.certificate-cron` | `0 15 * * * *` | 商户证书退役（并存期满 24h） |

> 五个"固定延迟"任务的间隔在 yml 里是字面值（`notify-consumer-delay-ms: 1000`、
> `query-compensation-delay-ms: 60000`、`expire-close-delay-ms: 300000`、
> `refund-retry-delay-ms: 120000`、`notify-requeue-delay-ms: 300000`），
> 要调整用 `--wxmc.jobs.xxx=` 或 `SPRING_APPLICATION_JSON`。

### 3.6 小程序

| 环境变量 | 对应属性 | 默认 | 说明 |
|---|---|---|---|
| `WXMC_MP_APP_SECRETS` | `wxmc.miniprogram.app-secrets` | 空 | ✅ 兜底用，格式 `appid:secret,appid2:secret2`；**生产建议写商户表**（`merchant.app_secret_cipher`，信封加密） |
| `WXMC_MP_SUBSCRIBE_TEMPLATES` | `wxmc.miniprogram.templates` | 空 | ✅ 订阅消息模板，格式 `key:templateId:标题,...` |

### 3.7 运维杂项

| 环境变量 | 对应属性 | 默认 | 说明 |
|---|---|---|---|
| `WXMC_SERVER_PORT` | `server.port` | `8080` | |
| `WXMC_TOMCAT_MAX_THREADS` | `server.tomcat.threads.max` | `200` | |
| `WXMC_VERSION` | `wxmc.version` | `0.1.0` | 出现在 `GET /api/v1/system/health` 与 `/system/config` |
| `WXMC_LOG_LEVEL` | `logging.level.io.github.wxmc` | `INFO` | 排障临时调 `DEBUG` |
| `WXMC_LOG_FILE` | `logging.file.name` | `./logs/wxmc.log` | 滚动：200MB/文件、保留 30 天、总上限 5GB |
| `WXMC_BOOTSTRAP_ALLOW_INSECURE_START` | `wxmc.bootstrap.allow-insecure-start` | `false` | 仅本地演示，**生产禁止** |
| `WXMC_ADMIN_USERNAME` | `wxmc.bootstrap.admin-username` | `admin` | 首启管理员用户名 |

### 3.8 部署编排变量（`deploy/.env`，40 余项）

`deploy/.env.example` 里逐项标了【必填/可选/如何生成/默认值】，这里只列**运维最容易搞错的**那几项：

| 变量 | 必填 | 说明 |
|---|---|---|
| `WXMC_CONSOLE_DOMAIN` | 【必填】 | 管理后台域名（备案；首次部署用于生成自签证书的 CN） |
| `WXMC_NOTIFY_DOMAIN` | 【必填】 | 回调网关域名，**必须与管理后台不同域**；compose 用它拼出 `WXMC_NOTIFY_URL_TEMPLATE`，**不要在 `.env` 里重复定义** |
| `WXMC_HTTP_PORT` / `WXMC_HTTPS_PORT` | 【可选】 | 默认 `80`/`443`；只有 web 服务发布端口（容器内 nginx 监听 8080/8443，非 root 不需特权端口） |
| `MYSQL_ROOT_PASSWORD` | 【必填】 | **只在容器内使用**：建库、`db-grants`、备份脚本。应用进程拿不到它 |
| `WXMC_DB_READONLY_USER` / `WXMC_DB_READONLY_PASSWORD` | 【必填】 | 只读报表账号（导出/BI），从权限上保证报表不可能改坏资金数据 |
| `WXMC_DB_BACKUP_USER` / `WXMC_DB_BACKUP_PASSWORD` | 【必填】 | 备份专用账号（无写权限）。备份机被攻破也改不了数据 |
| `WXMC_BACKUP_KEY` | 【必填】 | 备份加密口令（AES-256 + PBKDF2 30 万次迭代）。**必须与备份文件分开离线保管**；丢了等于所有备份报废 |
| `WXMC_BACKUP_DIR` / `WXMC_BACKUP_KEEP_DAYS` | 【可选】 | 默认 `./backups` / 30 天；生产建议放独立数据盘，且**不要放在代码仓库目录** |
| `WXMC_GRAFANA_ADMIN_USER` / `WXMC_GRAFANA_ADMIN_PASSWORD` | 【条件必填】 | 只有 `--profile monitoring` 才需要；Grafana 只绑 `127.0.0.1` |
| `WXMC_SMOKE_USERNAME` / `WXMC_SMOKE_PASSWORD` | 【必填】 | 冒烟脚本登录用；上线后建议建一个"只读" smoke 账号，别让监控握有资金操作权限 |
| `WXMC_TRUST_FORWARDED_HEADERS` | 【可选】 | 本部署形态下 nginx 用 `$remote_addr` **覆写**该头，所以模板里给的是 `true`；若你把应用直接暴露到公网，必须改回 `false` |

> **口令字符集受限**（只允许 `A-Z a-z 0-9 . _ ~ ! @ # % ^ * + = : ? -`）：
> 这些值会被 compose 插值、被 `db-grants` 用 `sed` 渲染进 SQL，出现 `$ \` `"` `'` 空格等会导致插值错乱或 SQL 语法错。
> `scripts/gen-keys.sh` 生成的口令天然满足该约束。

### 3.9 前端（`web/.env`）

| 变量 | 默认 | 说明 |
|---|---|---|
| `VITE_API_BASE_URL` | `/api/v1` | 走 Nginx/vite proxy |
| `VITE_API_TIMEOUT` | `20000` | 毫秒 |
| `VITE_USE_MOCK` | `false` | `true` = 纯前端演示（无需后端） |
| `VITE_MOCK_DELAY` | `260` | Mock 延迟 |
| `VITE_REFRESH_TOKEN_STORAGE` | `session` | `session`（标签页级）/ `memory`（刷新即失效） |

## 4. 升级与回滚

### 4.1 发布流程

```
开发 → CI（mvn verify + web build/test + gitleaks + Trivy + hygiene）
     → 构建产物/JAR（附带 SHA256）
     → 预发验证（迁移在预发库先跑一遍）
     → 灰度（Nginx 分流 10%）→ 全量
     → 观察 30 分钟（支付成功率、回调失败率、对账差异、错误日志）
```

### 4.2 数据库变更规则（必须遵守）

- **全部走 Flyway**，禁手工改生产库（`validate-on-migrate: true`，`clean-disabled: true`）。
- **向前兼容**：先加列/加表 → 发版 → 下一版再删旧列。这样**回滚镜像不需要回滚 DB**。
- 回滚镜像 ≤ 5 分钟：保留上一版 JAR，切换软链或 `docker` 镜像标签即可。
- ⚠️ Flyway checksum 变了会拒绝启动（有人手工改了已应用的脚本）。正确修法：新增 `V5__...sql`，不要改历史脚本。

### 4.3 升级检查清单

- [ ] 新版本的环境变量是否新增必填项（对照第 3 节）
- [ ] 迁移脚本是否向前兼容（旧版本代码能否跑在新库上）
- [ ] `deploy/.env` 是否需要同步（`.env` 不入库）
- [ ] 上一版 JAR / 镜像仍在手边
- [ ] 备份已完成（第 5 节）

---

## 5. 备份与恢复

**已交付脚本，优先用它**（细节见脚本头注释）：

```bash
export WXMC_BACKUP_KEY='<与备份文件分开保管的口令>'
bash scripts/backup.sh                    # 每日全量：mysqldump --single-transaction + 账单卷 tar
bash scripts/backup.sh --keep-days 7      # 覆盖保留天数
bash scripts/restore.sh --drill --file backups/wxmc-db-<ts>.sql.gz.enc            # 演练（默认模式）
bash scripts/restore.sh --drill --file … --drop                                  # 演练后清理临时库
```

| 项 | 策略 | 落点 |
|---|---|---|
| 全量备份 | `--single-transaction` 一致性快照 + 账单文件 tar；保留 30 天 | `scripts/backup.sh`，产物 2 个 `.enc` + 1 个 `.sha256` |
| 加密 | **AES-256-CBC + PBKDF2-sha256（30 万次迭代）**；口令只从环境变量读，不回显不落盘 | 同上 |
| 完整性 | 每份备份附 `.sha256`，恢复前先校验（介质损坏比丢备份更常见） | `restore.sh` 会校验 |
| 恢复 | **默认就是演练模式**：恢复到临时库 `wxmc_drill_<时间戳>`，不碰生产库；恢复后核对关键表行数 / 金额合计 / 审计链头 | `scripts/restore.sh --drill` |
| binlog | 实时归档，保留 7 天（RPO ≤ 5min 靠它） | 需在 MySQL 侧开启 `log_bin`（compose 未默认打开） |
| 异地 | 每周一份全量到异地/对象存储 | **脚本不自动上传**（避免把云凭据放进 `.env`），需你自行同步 |
| 演练记录 | 每季度一次真实恢复，记录到 `docs/dr-drill.md`（**文件待建**） | — |

**恢复顺序**：MySQL 全量 → binlog 增量 → 账单目录 → 应用启动（Flyway 会校验 schema 版本）。

> ⚠️ **KEK 与备份必须分开存**：备份里的密文（商户私钥、APIv3 密钥、payer openid、回调报文）
> 没有 KEK 就是一堆废字节；而 KEK 与备份放一起，等于备份泄漏即密钥泄漏。

---

## 6. 日常运维 checklist

### 每日

- [ ] `GET /api/v1/system/health`：`openDiffs`=0、`stuckOrders` 正常、`certAlerts` 无 0 级、`auditChain.valid=true`
- [ ] 对账批次全部 `SUCCESS`（`GET /api/v1/reconcile/batches?date=T-1`），差异已处理
- [ ] 回调失败率 < 1%（`notify_log.process_result='FAIL'` 占比）
- [ ] 磁盘水位 < 80%（日志 + 账单 + MySQL）
- [ ] 日志中无 `【P0】`（审计链断链）、无 `回调验签/解密失败` 批量出现

### 每周

- [ ] `my.cnf` 慢查询（`long_query_time=0.2`）Top 10 复核
- [ ] `payment_order` / `notify_log` / `audit_log` 日增量与容量预测对齐
- [ ] Dependabot PR 处理（高危 48h 内）
- [ ] 证书到期：`/system/health` 的 `certAlerts`，30/7/1 天分级处理

### 每月 / 每季度

- [ ] 依赖升级窗口 + 全量 Trivy（nightly 已在跑）
- [ ] 备份文件做一次**真实恢复演练**（不是"看备份存在"就算）
- [ ] 混沌演练：杀主库 / 微信 API 超时 / 回调风暴 / 队列积压 / Redis 宕机（企划书 14.3）
- [ ] 审计表按月归档（**未实现**，见缺口）

---

## 6.5 指标契约（Prometheus 告警依赖这些名字）

`deploy/prometheus/rules/wxmc-alerts.yml` 里的 10 条告警**按名字抓指标**，
名字由 `MetricsConfiguration` 暴露（`/actuator/prometheus`，仅内网可达）。
改指标名 = 同时改告警规则，**否则告警会静默失效**（不会报错，只是永远不触发，这是最危险的一类"改坏"）。

| 指标名 | 含义 | 对应告警 |
|---|---|---|
| `wxmc_pay_success_rate` | 近 15 分钟支付成功率（%） | `WxmcPaySuccessRateLow`（< 95% 持续 5min → P1） |
| `wxmc_callback_fail_rate` | 近 15 分钟回调处理失败率（%） | `WxmcCallbackFailRateHigh`（> 1% → P1） |
| `wxmc_callback_pending_count` | 已落库但尚未处理成功的回调条数 | `WxmcCallbackBacklog`（积压 → P2） |
| `wxmc_reconcile_diff_count` | 未处理对账差异笔数 | `WxmcReconcileDiffFound`（> 0 → P2）、`WxmcReconcileDiffMany`（> 10 → P1） |
| `wxmc_order_stuck_count` | `PAYING` 超 30 分钟未终态的订单数 | `WxmcOrderStuck`（> 10 → P2） |
| `wxmc_cert_expiring_count` | 30 天内到期的证书数 | `WxmcCertExpiring30d`（→ P2） |
| `wxmc_audit_chain_broken` | **1 = 断链**（P0），由每日校验任务写快照 | `WxmcAuditChainBroken`（= 1 → P0） |
| `wxmc_refund_pending_submit` | 待提交或待复核的退款单数 | 同看板展示（附录 C：> 0 → P2） |
| `http_server_requests_*`（Micrometer 标准） | QPS / 延迟 / 错误率，含 SLO 桶 `50ms/200ms/800ms/3s` | `WxmcHttp5xxHigh`、`WxmcServerDown` |

> **为什么 `wxmc_audit_chain_broken` 是"快照"而不是"每次抓取都校验"**：
> 整链校验要扫 `audit_log` 窗口（单次上限 10000 条），若每 15 秒被 Prometheus 触发一次，
> 等于用一个监控项把数据库打挂。所以校验结果由每日 03:00 的任务写进 `AuditChainHealth` 快照，
> 抓取时只读快照。**这意味着断链的最长发现延迟是一天**——这是刻意的取舍（P0 告警靠日志兜第二层：
> 校验任务发现断链会直接 `log.error("【P0】审计链校验失败")`，请给该关键字配日志告警）。

## 7. 常见故障排查（按症状查）

### 7.1 启动失败

| 日志关键字 | 原因 | 处理 |
|---|---|---|
| `WXMC_JWT_SECRET 未配置或长度不足 32 字节；请用 openssl rand -base64 48 生成后写入环境变量` | 令牌密钥缺失/过短 | 生成并注入（这份日志本身就是修复指引） |
| `缺少环境变量 WXMC_KEK_BASE64，拒绝启动` | KEK 缺失 | `openssl rand -base64 32`；**轮换时保留旧版本** |
| `首次启动必须设置管理员初始口令：WXMC_ADMIN_INITIAL_PASSWORD` | 库为空且未设初始口令 | 设置后重启（或本地演示设 `WXMC_BOOTSTRAP_ALLOW_INSECURE_START=true`） |
| `WXMC_KEK_BASE64 不是合法的 Base64 文本` / `必须是 32 字节` | KEK 格式错 | 确认是 `openssl rand -base64 32` 的输出（解码后 32 字节） |
| Flyway `Validate failed: Migration checksum mismatch` | 有人改了已应用的迁移脚本 | 恢复原脚本，新增 `V6__...sql` 做修正 |
| `dev` 档启动后 `/actuator/health` 返回 503 | 未关 Redis 健康检查 | `dev` 档已在 yml 里设 `management.health.redis.enabled=false`；自定义 profile 时请照抄 |
| `dev` 档报 `Cannot read SQL script from classpath resource [db/test/h2-schema.sql]` | 镜像里缺 `pay-adapter-persistence` 的 resources | 确认打包包含 `db/test/h2-schema.sql`（该文件现在位于 `src/main/resources`，随 jar 发布） |
| `Could not resolve placeholder '...'` | 引用了不存在的环境变量 | 检查第 3 节表格 |
| `No qualifying bean of type ... Port` | 某端口未装配 | 检查是否误关 `wxmc.redis.enabled` 导致两套配置都不生效（正常情况会二选一） |

### 7.2 回调相关

| 症状 | 排查顺序 | 常见原因 |
|---|---|---|
| **回调全部 401**（`code=FAIL`） | ① 看应用日志 `回调验签/解密失败 merchantId=... reason=...`；② 看 `notify_log`（`signature_valid=0`）；③ 比对请求头 `Wechatpay-Serial` 与 `GET /api/v1/platform-certs` 返回的序列号 | 401 = **报文本身有问题**（验签不符、时间戳超窗、解密失败、报文 >64KB）。注意区分下一行：证书不可用不是 401 |
| **回调返回 503** | 看日志是否 `平台证书不可用` / `商户证书未配置` | 503 = **我方暂时不可用**（`CallbackAck.temporaryUnavailable`）：平台证书拉不到、商户证书/APIv3 密钥未配。回 503 是让微信**退避重试**，而不是判它签名错——看到 503 请修证书/密钥，不要改验签逻辑 |
| 401 且 `reason` 指向签名不符、serial 却正确 | 服务器时钟 | `Wechatpay-Timestamp` 偏差 > 5 分钟窗口；开 NTP（`timedatectl`/`chrony`） |
| 回调 413 | 报文超限 | 回调体 > 64KB（正常回调只有几 KB，超大报文通常是伪造或异常事件）→ 查网关与 WAF |
| 回调 200 但订单不动 | ① `notify_log.process_result` 是否 `PENDING`；② 定时任务是否在跑（`消费回调 N 条` 日志）；③ 是否多实例下队列实现不一致 | `EventQueue` 没被消费（任务被关/实例换成了内存队列）；或回调事件类型没匹配到（`event_type` 不含 `TRANSACTION`/`REFUND`）；补投任务每 5 分钟会重投 |
| 回调处理 `FAIL` 且日志 `订单不存在（长款，待对账补录）` | 正常设计 | 该笔会作为 D01 长款在次日对账中补录，不需要人工干预 |
| 回调风暴/队列积压 | `notify_log` PENDING 数量、`callback_lag` | 扩容消费者（多实例 + Redis 队列）；检查是否有人刷回调 |

### 7.3 对账相关

| 症状 | 排查 | 结论 |
|---|---|---|
| 批次状态 `FAILED`，`failure_reason` 含"汇总行与解析结果不一致" | 账单被截断/格式变更/编码不对 | `50003`；整批重下，**不要**拿半份账单生成工单 |
| 批次全部失败且日志是下载失败 | 账单接口权限/频率限制/网络 | `50001`；确认商户号已开通账单权限，错开 02:00 重跑 |
| 差异数暴增、几乎全是 D01/D02 | 账单列映射/单号列解析错（`BillColumns`）、时区或统计窗口错 | 先核对一份人工账单与 `reconcile_staging` 行；**在 staging 层修**，不要动业务单 |
| 差异全是 D03（金额不符）且差额固定 | 可能是手续费/优惠字段被算进金额 | 核对 `BillAmounts` 的取列与 `payment_order.paid_amount` 口径 |
| 差异全是 D04（状态不符） | 本地回调/查单链路没跑通 | 先解决 7.2，再重跑对账 |
| 差异处理时前端报"不允许该处理动作" | 差异码白名单 | D02/D03/D05/D06 只能 `FREEZE`/`IGNORE`（见 [对账文档](audit.md#3-差异码处理矩阵d01d07与代码白名单严格一致)） |

### 7.4 退款相关

| 症状 | 原因 | 处理 |
|---|---|---|
| `40002` 退款金额超过可退余额，但"看起来够" | **在途退款占用**（`CREATED`/`PROCESSING`） | 查该单 `GET /api/v1/refunds?outTradeNo=...`；等在途收敛或人工查退款（`POST /api/v1/refunds/{outRefundNo}/query`） |
| `40004` 需要复核 | 风控命中（单笔 ≥5000 元 / 22:00–08:00 且 ≥1000 元） | 由另一个有 `refund:approve` 的人复核；**复核人不得是发起人** |
| 发起退款被拒 `R_REFUND_FREQ` / `R_OPERATOR_HOURLY_LIMIT` | 24h 内该单退款 ≥3 次 / 操作人 1h 退款总额 >5 万 | 人工核查后由财务负责人处理（阈值在 `RiskControlService` 常量里） |
| 退款长期 `PROCESSING` | 异步退款未收敛 | 补偿任务每 2 分钟查询；也可手工 `POST /api/v1/refunds/{outRefundNo}/query` |

### 7.5 审计与其他

| 症状 | 排查 | 处理 |
|---|---|---|
| 日志出现 `【P0】审计链校验失败` / 接口 `70003` | `GET /api/v1/audit/verify?from=&to=` 看 `brokenIndex` 与 `reason` | 断链意味着**记录被删除或被修改**。先保全现场（导出该窗口审计），再查 DB 账号权限与是否有直连改库操作 |
| 审计链校验报 `10001 窗口超过 10000 条` | 窗口太大 | 按天或更小窗口分批校验 |
| 429 `请求过于频繁` | 登录接口 5/s（`RateLimitFilter` 的 login 桶）或 IP 桶 100/s | 检查是否撞库。**IP 口径**：默认 `wxmc.security.trust-forwarded-headers=false` → 取 `remoteAddr`（就是代理 IP）；若已部署在会覆写 `X-Forwarded-For` 的 Nginx 之后，请显式设 `WXMC_TRUST_FORWARDED_HEADERS=true`，否则所有用户共用一个桶 |
| 413 | 请求体 >256KB | 前端不要一次提交超大 JSON（如整批导出条件） |
| `HikariPool-1 - Connection is not available, request timed out after 3000ms` | 连接池耗尽 | 查长事务（禁事务内调外部 HTTP）、查慢查询、适度加大 `WXMC_DB_POOL_SIZE` |
| Redis 探活失败但业务正常 | **预期行为** | `RedisInfraConfiguration` 已退化到进程内实现；但**多实例下幂等/锁会退化为单实例语义**，应尽快恢复 Redis |
| 多实例部署对账重复跑/账单接口被限流 | `@Scheduled` 无分布式调度 | 只在 1 台开任务，或换 XXL-Job / 加分布式锁（`LockRegistry` 可用） |
| `GET /api/v1/system/health` 返回 403 | 该接口需要 `config:manage` 权限 | 用管理员账号，或把 `config:manage` 授权给值班角色 |
| 管理员登录后**所有业务接口都 403 + `10008`** | 强制 MFA 闸门生效了 | 到「个人设置」绑定 TOTP 再操作；这是设计行为（未绑定 MFA 的 `SUPER_ADMIN`/`FINANCE` 只能访问 `/api/v1/auth/**`） |
| 日志出现 `X-Forwarded-For 未被信任` 类提示 | `ProxyTrustInitializer` 启动日志 | 仅当"代理确实覆写该头"时才开 `WXMC_TRUST_FORWARDED_HEADERS=true` |

---

## 8. 已知缺口（必须知道才能跑起来）

按"阻挡程度"排序。当前版本**服务端可跑、测试全绿、部署物齐备**，剩下的主要是"验证"与"运维细节"：

1. **部署链路未经真机验证**：`deploy/` 13 个文件与 `scripts/` 6 个脚本已交付，但**开发机没有 Docker**，
   第 1.7 节的 13 项验证**全部待做**。其中第 2 项（镜像可拉取）在受限网络下最可能先卡住。
2. **TLS 证书是自签**：`deploy.sh` 缺证书时生成自签，仅供联调；生产必须换正式证书（否则小程序真机与
   微信回调都会失败）。证书路径在 `deploy/certs/`，`deploy/nginx.conf` 的 443 配置指向它。
3. **无压测 / 无真机支付联调 / 无渗透测试 / 无 E2E**：卫生性材料缺失，SLO 仍是设计目标。
4. **备份"异地复制"需你手工做**：脚本刻意不把云凭据放进 `.env`，所以没有自动上传；`docs/dr-drill.md` 待建、未演练。
5. **`binlog` 未默认开启**：RPO ≤ 5min 依赖 binlog 归档，需在 MySQL 侧自行打开并归档。
6. **平台证书只存进程内存**（`platform_cert` 表未使用）：重启后首次验签走"未命中→强刷"慢路径（每日 03:30 有全量刷新）。
7. **刷新令牌仍在响应体**（非 HttpOnly Cookie）：前端已把访问令牌限制在内存、刷新令牌限制在 `sessionStorage`，
   CSP 双注入；但 XSS 仍可读到刷新令牌。
8. **多实例部署**：容器名固定（`wxmc-mysql`/`wxmc-server`/`wxmc-web`/`wxmc-db-grants`），
   **不能用 `--scale` 扩副本**；且定时任务无分布式调度。单机 4C8G 档够用，横向扩展需改 compose 与调度（注释已标）。
9. **本机未直接跑构建**：文档编写环境无 JDK/Maven，构建/覆盖率数字取自 CI。

> **已修好、不要再当缺口**（历史版本里曾列为缺口）：`deploy/` 空目录、强制 MFA 闸门未注册、
> `wxmc.jobs.enabled` 无效、`dev` 档缺 H2 脚本、配置键错位、`X-Forwarded-For` 默认信任、
> 报表口径偏差、资金账单 D06、汇总层校验、D02/D05 动作、主动查单退避、错误码→HTTP 映射。
