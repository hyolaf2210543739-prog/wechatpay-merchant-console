#!/bin/sh
# =============================================================================
# 最小权限应用脚本（阶段 B）—— 在 MySQL 容器侧执行，由 compose 的一次性服务 db-grants 调用
#
# ⚠️ 未在本机验证（开发机没有 Docker）。验证步骤见 docs/deployment.md：
#      docker compose up -d db-grants
#      docker compose logs db-grants          # 应看到"校验通过"
#      docker compose exec mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -N -B \
#        -e "SHOW GRANTS FOR \"wxmc\"@\"%\""'   # 审计三表不得出现 UPDATE/DELETE
#
# 为什么用 /bin/sh 而不是 bash：mysql:8.4 官方镜像基于 debian-slim，bash 未必存在；
# 本脚本只用 POSIX 语法（set -eu / case / grep），两种 shell 都能跑。
#
# 职责：
#   1. 校验口令字符集（含 | & \ / $ ' " 等字符会把 sed 渲染搞坏 → 宁可快速失败）；
#   2. 把 01-app-grants.sql 里的 __占位符__ 渲染成真实值；
#   3. 执行并做硬校验：审计三表只要有一条写权限就让部署失败（fail-closed）。
#
# 口令全部来自容器环境变量（compose 从 deploy/.env 注入），
# 从不打印、从不落盘、从不进命令行参数（mysql 用 MYSQL_PWD）。
# =============================================================================
set -eu

DB_NAME="${WXMC_DB_NAME:-wxmc}"
APP_USER="${WXMC_DB_USER:-wxmc}"
RO_USER="${WXMC_DB_READONLY_USER:-wxmc_ro}"
RO_PASSWORD="${WXMC_DB_READONLY_PASSWORD:-}"
BACKUP_USER="${WXMC_DB_BACKUP_USER:-wxmc_backup}"
BACKUP_PASSWORD="${WXMC_DB_BACKUP_PASSWORD:-}"
GRANTS_SQL="/grants/01-app-grants.sql"

log() { printf '[db-grants] %s\n' "$*"; }
die() { printf '[db-grants] 失败：%s\n' "$*" >&2; exit 1; }

# ---- 1. 前置校验 -------------------------------------------------------------
[ -n "${MYSQL_PWD:-}" ] || die "缺少 MYSQL_PWD（MySQL root 口令）"
[ -n "$RO_PASSWORD" ] || die "缺少 WXMC_DB_READONLY_PASSWORD"
[ -n "$BACKUP_PASSWORD" ] || die "缺少 WXMC_DB_BACKUP_PASSWORD"
[ -f "$GRANTS_SQL" ] || die "权限脚本不存在：$GRANTS_SQL"

# 口令字符集：只允许 A-Za-z0-9 . _ ~ ! @ # % ^ * + = : ? -
# 原因见 deploy/.env.example 的"三条铁律"第 2 条。
for pair in "WXMC_DB_READONLY_PASSWORD:$RO_PASSWORD" "WXMC_DB_BACKUP_PASSWORD:$BACKUP_PASSWORD"; do
    name="${pair%%:*}"
    value="${pair#*:}"
    if printf '%s' "$value" | grep -q '[^A-Za-z0-9._~!@#%^*+=:?-]'; then
        die "$name 含不允许的字符（只允许 A-Za-z0-9._~!@#%^*+=:?-，见 deploy/.env.example）"
    fi
    if [ "${#value}" -lt 16 ]; then
        die "$name 长度不足 16 位（openssl rand -base64 24 | tr -d '/+=' 生成）"
    fi
done

# ---- 2. 渲染并执行 -----------------------------------------------------------
# 用 | 作为 sed 分隔符；配合上一步的字符集校验，替换文本里不可能出现 | & \ 。
# 占位符形如 __DB_NAME__，与 shell 变量 ${} 语法刻意区分开，避免二次展开。
render() {
    sed \
        -e "s|__DB_NAME__|${DB_NAME}|g" \
        -e "s|__APP_USER__|${APP_USER}|g" \
        -e "s|__READONLY_USER__|${RO_USER}|g" \
        -e "s|__READONLY_PASSWORD__|${RO_PASSWORD}|g" \
        -e "s|__BACKUP_USER__|${BACKUP_USER}|g" \
        -e "s|__BACKUP_PASSWORD__|${BACKUP_PASSWORD}|g" \
        "$GRANTS_SQL"
}

log "目标库=${DB_NAME} 应用账号=${APP_USER} 只读账号=${RO_USER} 备份账号=${BACKUP_USER}"

# mysql 客户端参数说明：
#   --protocol=TCP 起：避免被解析到 unix socket 而在跨容器场景下连错实例
#   MYSQL_PWD      ：口令不进 argv（ps / docker inspect 都看不到）
#   -N -B          ：后续校验取纯值输出
render | mysql --host=mysql --port=3306 --protocol=TCP --user=root --connect-timeout=10
log "权限脚本执行完成"

# ---- 3. 硬校验：审计三表不可改不可删 ----------------------------------------
# 这一步是"承诺变成事实"的地方：只写在注释里的安全约束不算约束。
BAD=$(mysql --host=mysql --port=3306 --protocol=TCP --user=root -N -B -e "
    SELECT COUNT(*) FROM information_schema.TABLE_PRIVILEGES
    WHERE TABLE_SCHEMA = '${DB_NAME}'
      AND TABLE_NAME IN ('audit_log','order_state_log','secret_audit')
      AND GRANTEE = CONCAT(CHAR(39),'${APP_USER}',CHAR(39),'@',CHAR(39),'%',CHAR(39))
      AND PRIVILEGE_TYPE IN ('UPDATE','DELETE');
")

if [ "${BAD:-1}" != "0" ]; then
    die "审计表仍残留写权限（计数=${BAD}）：audit_log / order_state_log / secret_audit 必须只有 INSERT+SELECT"
fi
log "校验通过：audit_log / order_state_log / secret_audit 仅 INSERT+SELECT"

# ---- 4. 打印可审计的最终权限快照 --------------------------------------------
log "应用账号库级权限："
mysql --host=mysql --port=3306 --protocol=TCP --user=root -N -B -e "
    SELECT PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES
    WHERE TABLE_SCHEMA='${DB_NAME}'
      AND GRANTEE = CONCAT(CHAR(39),'${APP_USER}',CHAR(39),'@',CHAR(39),'%',CHAR(39))
    ORDER BY PRIVILEGE_TYPE;" | while IFS= read -r priv; do
    printf '[db-grants]   - %s\n' "$priv"
done

log "完成。提示：新增业务表默认没有 UPDATE/DELETE，需要改状态时请显式加入 01-app-grants.sql 白名单。"
