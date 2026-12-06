-- =============================================================================
-- 微信支付多商户管理后台 · 最小权限矩阵（阶段 B：迁移完成之后执行）
--
-- ⚠️ 未在本机验证（开发机没有 Docker/MySQL 8.4）。验证步骤见 docs/deployment.md。
--
-- 谁执行本文件：docker-compose.yml 里的一次性服务 `db-grants`
--   （依赖 wxmc-server 达到 service_healthy ⇒ Flyway 已建完表）
--   执行器：deploy/mysql/grants/apply-grants.sh（负责把 __占位符__ 渲染成 .env 里的值）
--
-- 为什么必须等到迁移之后：MySQL 的表级授/撤权要求表已存在；初始化阶段表还不存在。
-- 本文件幂等，可反复执行（每次发布都会重跑一次，把权限拉回白名单）。
--
-- 占位符（由 apply-grants.sh 用 sed 渲染，口令字符集由 deploy.sh 校验，
--   只允许 A-Za-z0-9._~!@#%^*+=:?- ，避免 sed/compose 转义问题）：
--   __DB_NAME__           库名            ← WXMC_DB_NAME
--   __APP_USER__          应用账号        ← WXMC_DB_USER
--   __READONLY_USER__     只读报表账号    ← WXMC_DB_READONLY_USER
--   __READONLY_PASSWORD__ 只读账号口令    ← WXMC_DB_READONLY_PASSWORD
--   __BACKUP_USER__       备份账号        ← WXMC_DB_BACKUP_USER
--   __BACKUP_PASSWORD__   备份账号口令    ← WXMC_DB_BACKUP_PASSWORD
--
-- ---------------------------------------------------------------------------
-- 权限矩阵（改这个文件前先读一遍）
-- ---------------------------------------------------------------------------
-- 账号              库级权限                                             表级 UPDATE/DELETE
-- ------------------+----------------------------------------------------+--------------------
-- __APP_USER__      SELECT, INSERT, CREATE, ALTER, DROP, INDEX,        只给下面 UPDATE_WRITABLE_
--                   REFERENCES                                        TABLES 白名单
-- ------------------+----------------------------------------------------+--------------------
-- __READONLY_USER__ SELECT                                              无（整库只读）
-- ------------------+----------------------------------------------------+--------------------
-- __BACKUP_USER__   SELECT, LOCK TABLES, SHOW VIEW, EVENT, TRIGGER      无
-- ------------------+----------------------------------------------------+--------------------
--
-- 三条硬约束：
--   1. 审计三表 audit_log / order_state_log / secret_audit **只有 INSERT/SELECT**
--      （库级已给 SELECT/INSERT，且它们不在 UPDATE 白名单里 ⇒ 天然不可改不可删）。
--      企划书 13.5：哈希链一旦能改就等于没有链。
--   2. 应用账号**不给** UPDATE/DELETE 的库级权限：新表默认不可改不可删，
--      要改必须在这里显式加一行白名单。这是故意的摩擦。
--   3. 应用账号保留 DDL（CREATE/ALTER/DROP/INDEX/REFERENCES），因为 Flyway 迁移
--      与同一个数据源共用账号（application.yml 只有一套 datasource）。
--      想彻底分离 DDL 权限，需要给 Flyway 单独配 datasource（P2，见 docs/deployment.md）。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 0. 幂等前置：确保三个账号存在（阶段 A 已建两个锁定账号，这里兜底）
-- ---------------------------------------------------------------------------
CREATE USER IF NOT EXISTS '__APP_USER__'@'%'
    IDENTIFIED BY 'LOCKED__SET_BY_APPLY_GRANTS_SH';
CREATE USER IF NOT EXISTS '__READONLY_USER__'@'%'
    IDENTIFIED BY 'LOCKED__SET_BY_APPLY_GRANTS_SH';
CREATE USER IF NOT EXISTS '__BACKUP_USER__'@'%'
    IDENTIFIED BY 'LOCKED__SET_BY_APPLY_GRANTS_SH';

-- ---------------------------------------------------------------------------
-- 1. 应用账号：先清空，再按最小集重建
--    （REVOKE ALL 会连 GRANT OPTION 一起收回，防止应用账号再转授权）
-- ---------------------------------------------------------------------------
REVOKE ALL PRIVILEGES, GRANT OPTION FROM '__APP_USER__'@'%';

-- 1.1 库级：DML 只给 SELECT/INSERT；UPDATE/DELETE 一律不给（见约束 2）
--     另加 Flyway 需要的 DDL：CREATE / ALTER / DROP / INDEX / REFERENCES
GRANT SELECT, INSERT, CREATE, ALTER, DROP, INDEX, REFERENCES
    ON `__DB_NAME__`.* TO '__APP_USER__'@'%';

-- 1.2 表级 UPDATE/DELETE 白名单：只有确实需要"改状态/软删"的表在这里
--     分组说明便于评审：
--       · 主数据：merchant / store / merchant_cert / platform_cert
--       · 交易：payment_order / refund_order / notify_log
--       · 对账：reconcile_batch / reconcile_bill_file / reconcile_staging / reconcile_detail
--       · 报表：report_daily
--       · 权限与用户：sys_user / sys_role / sys_permission / sys_role_permission /
--                     sys_user_role / sys_data_scope / refresh_token / mp_user
--       · 防重放与风控：idempotency_record / risk_rule / risk_hit
--       · 分账：profit_sharing_receiver
--       · Flyway 自己的历史表（迁移过程必须能改状态位）
--
--     ⚠️ audit_chain_head（V3 迁移新增）必须在这里：它是审计哈希链的**链尾指针**单行表，
--        每写一条审计都要在同一个事务里 UPDATE 这一行做串行化（否则链会分叉、事后等价于被篡改）。
--        它不属于"审计内容"（内容在 audit_log，仍然只有 INSERT/SELECT），
--        改它只会让链断裂从而被发现 —— 这也正是它被允许更新的原因。
--        漏掉它的后果：所有写审计的接口在运行期报 UPDATE command denied（写操作全挂）。
GRANT UPDATE, DELETE ON `__DB_NAME__`.merchant                 TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.store                    TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.merchant_cert            TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.platform_cert            TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.payment_order            TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.refund_order             TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.notify_log               TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.reconcile_batch          TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.reconcile_bill_file      TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.reconcile_staging        TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.reconcile_detail         TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.report_daily             TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.sys_user                 TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.sys_role                 TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.sys_permission           TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.sys_role_permission      TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.sys_user_role            TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.sys_data_scope           TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.refresh_token            TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.mp_user                  TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.idempotency_record       TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.profit_sharing_receiver   TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.risk_rule                TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.risk_hit                 TO '__APP_USER__'@'%';
GRANT UPDATE, DELETE ON `__DB_NAME__`.flyway_schema_history    TO '__APP_USER__'@'%';
-- 审计链链尾指针（单行）：只能改这一行，audit_log 本身依旧只追加
GRANT UPDATE, DELETE ON `__DB_NAME__`.audit_chain_head          TO '__APP_USER__'@'%';

-- 1.3 显式声明"只追加"三表没有任何表级 UPDATE/DELETE 授权。
--     MySQL 没有 "GRANT NONE" 语法，这里的正确做法就是**什么都不授**；
--     下面 4.1 会做硬校验，一旦有人手工加了权限，部署会直接失败。

-- ---------------------------------------------------------------------------
-- 2. 只读报表账号：整库 SELECT，其余一律没有
-- ---------------------------------------------------------------------------
REVOKE ALL PRIVILEGES, GRANT OPTION FROM '__READONLY_USER__'@'%';
GRANT SELECT ON `__DB_NAME__`.* TO '__READONLY_USER__'@'%';
ALTER USER '__READONLY_USER__'@'%'
    IDENTIFIED BY '__READONLY_PASSWORD__'
    ACCOUNT UNLOCK
    WITH MAX_USER_CONNECTIONS 10;

-- ---------------------------------------------------------------------------
-- 3. 备份账号：只够 mysqldump，不够改数据
--    注意：不给 PROCESS（那是全局权限，会暴露全库 processlist）；
--    backup.sh 因此使用 mysqldump --no-tablespaces，避免需要 PROCESS。
-- ---------------------------------------------------------------------------
REVOKE ALL PRIVILEGES, GRANT OPTION FROM '__BACKUP_USER__'@'%';
GRANT SELECT, LOCK TABLES, SHOW VIEW, EVENT, TRIGGER
    ON `__DB_NAME__`.* TO '__BACKUP_USER__'@'%';
ALTER USER '__BACKUP_USER__'@'%'
    IDENTIFIED BY '__BACKUP_PASSWORD__'
    ACCOUNT UNLOCK
    WITH MAX_USER_CONNECTIONS 3;

-- ---------------------------------------------------------------------------
-- 4. 校验与留痕
-- ---------------------------------------------------------------------------

-- 4.1 审计三表必须没有任何 UPDATE/DELETE 授权（结果应为 0；
--     apply-grants.sh 会读取本查询结果，非 0 直接让部署失败）
SELECT COUNT(*) AS audit_write_privileges
FROM information_schema.TABLE_PRIVILEGES
WHERE TABLE_SCHEMA = '__DB_NAME__'
  AND TABLE_NAME IN ('audit_log', 'order_state_log', 'secret_audit')
  AND GRANTEE = CONCAT('''', '__APP_USER__', '''@''%''')
  AND PRIVILEGE_TYPE IN ('UPDATE', 'DELETE');

-- 4.2 应用账号的库级权限（应只看到 SELECT/INSERT + DDL 六个）
SELECT PRIVILEGE_TYPE AS `库级权限`
FROM information_schema.SCHEMA_PRIVILEGES
WHERE TABLE_SCHEMA = '__DB_NAME__'
  AND GRANTEE = CONCAT('''', '__APP_USER__', '''@''%''')
ORDER BY PRIVILEGE_TYPE;

-- 4.3 应用账号的表级写权限清单（= 上面 1.2 的白名单，用于和代码评审对照）
SELECT TABLE_NAME AS `可改可删的表`
FROM information_schema.TABLE_PRIVILEGES
WHERE TABLE_SCHEMA = '__DB_NAME__'
  AND GRANTEE = CONCAT('''', '__APP_USER__', '''@''%''')
  AND PRIVILEGE_TYPE IN ('UPDATE', 'DELETE')
GROUP BY TABLE_NAME
ORDER BY TABLE_NAME;

FLUSH PRIVILEGES;
