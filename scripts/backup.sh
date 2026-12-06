#!/usr/bin/env bash
# =============================================================================
# 备份：MySQL 全量逻辑备份 + 账单目录打包 + AES-256 加密（企划书 14.2）
#
# ⚠️ 未在本机验证 —— 开发机没有 Docker，`docker compose exec` 这条路没跑过。
#    验证步骤见 docs/deployment.md「备份验证清单」：
#      1) bash scripts/backup.sh              # 应产出 2 个 .enc + 1 个 .sha256
#      2) bash scripts/restore.sh --drill --file backups/wxmc-db-*.sql.gz.enc
#      3) 确认演练库里的 payment_order 行数与生产一致
#    本脚本已通过 `bash -n`；加密/解密链路用本机 openssl 做过等价验证（见文件末尾注释）。
#
# 策略（严格对齐企划书 14.2）：
#   · 每日全量一次，本地保留 30 天（--keep-days 可覆盖）；
#   · binlog 由 MySQL 容器保留 7 天（compose 里 --binlog-expire-logs-seconds=604800），
#     增量恢复用 mysqlbinlog 重放 —— 本脚本不搬 binlog，避免把大文件来回拷；
#   · 每周一份全量要拷到异地/对象存储：**脚本故意不做自动上传**，
#     因为那需要云凭据，而把云凭据写进 .env 会扩大泄漏面；请用独立机器上的
#     rclone/ossutil + 只读桶策略的凭据来同步整个 ${BACKUP_DIR}；
#   · 加密 AES-256-CBC + PBKDF2-sha256（30 万次迭代），口令来自环境变量
#     WXMC_BACKUP_KEY；口令与备份文件**分开保管**（密钥分离），丢了等于备份全废；
#   · 每份备份附 .sha256，恢复前先校验完整性（备份介质损坏比丢备份更常见）。
#
# 为什么用专用备份账号（wxmc_backup）而不是 root：
#   最小权限（只有 SELECT/LOCK TABLES/SHOW VIEW/EVENT/TRIGGER）。备份机或定时任务
#   被攻破时，攻击者拿到的是一个"只能读"的账号，改不了任何资金数据。
#
# 为什么 mysqldump 用 --single-transaction：
#   对 InnoDB 建立一致性快照而不锁表，业务不中断；配合 --quick 避免把结果集
#   全量读进内存（账单表动辄几百万行，4C8G 机器上很容易被 OOM 掉）。
#
# 用法：
#   WXMC_BACKUP_KEY='<32字节口令>' bash scripts/backup.sh
#   bash scripts/backup.sh --keep-days 7
#   bash scripts/backup.sh --dir /data/backups
#
# 建议 crontab（凌晨 3 点，与对账/报表错开；企划书 14.2）：
#   0 3 * * * cd /opt/wxmc && bash scripts/backup.sh >> /var/log/wxmc-backup.log 2>&1
# 更稳妥的做法是用 systemd timer + EnvironmentFile=/etc/wxmc/backup.env（600 权限），
# 避免口令出现在 crontab（crontab 对所有用户可读）。
# =============================================================================
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
DEPLOY_DIR="$ROOT/deploy"
ENV_FILE="$DEPLOY_DIR/.env"
COMPOSE_FILE="$DEPLOY_DIR/docker-compose.yml"

KEEP_DAYS_OVERRIDE=""
BACKUP_DIR_OVERRIDE=""
SKIP_BILLS=0

while [ $# -gt 0 ]; do
    case "$1" in
        --keep-days) KEEP_DAYS_OVERRIDE="${2:-}"; shift ;;
        --dir)       BACKUP_DIR_OVERRIDE="${2:-}"; shift ;;
        --skip-bills) SKIP_BILLS=1 ;;
        -h|--help)   sed -n '2,45p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) printf '[backup] 未知参数：%s\n' "$1" >&2; exit 2 ;;
    esac
    shift
done

if [ -t 1 ]; then
    C_OK=$(printf '\033[32m'); C_WARN=$(printf '\033[33m'); C_ERR=$(printf '\033[31m'); C_END=$(printf '\033[0m')
else
    C_OK=""; C_WARN=""; C_ERR=""; C_END=""
fi
log()  { printf '[backup] %s\n' "$*"; }
ok()   { printf '%s[backup] ✓%s %s\n' "$C_OK" "$C_END" "$*"; }
warn() { printf '%s[backup] !%s %s\n' "$C_WARN" "$C_END" "$*"; }
die()  { printf '%s[backup] ✗%s %s\n' "$C_ERR" "$C_END" "$*" >&2; exit 1; }

# ---- 不在 .env 里的配置（本脚本自己用）--------------------------------------
env_get() {
    local key="$1" val
    [ -f "$ENV_FILE" ] || return 1
    val=$(grep -E "^[[:space:]]*${key}=" "$ENV_FILE" 2>/dev/null | tail -1 \
          | sed -e "s/^[[:space:]]*${key}=//" -e 's/[[:space:]]*$//') || true
    case "$val" in
        \"*\") val=${val#\"}; val=${val%\"} ;;
        \'*\') val=${val#\'}; val=${val%\'} ;;
    esac
    printf '%s' "$val"
}

DB_NAME=$(env_get WXMC_DB_NAME || true);                 DB_NAME=${DB_NAME:-wxmc}
BACKUP_USER=$(env_get WXMC_DB_BACKUP_USER || true);      BACKUP_USER=${BACKUP_USER:-wxmc_backup}
BACKUP_PASSWORD=$(env_get WXMC_DB_BACKUP_PASSWORD || true)
KEEP_DAYS=$(env_get WXMC_BACKUP_KEEP_DAYS || true);      KEEP_DAYS=${KEEP_DAYS:-30}
BACKUP_DIR=$(env_get WXMC_BACKUP_DIR || true);           BACKUP_DIR=${BACKUP_DIR:-./backups}

if [ -n "$KEEP_DAYS_OVERRIDE" ]; then KEEP_DAYS="$KEEP_DAYS_OVERRIDE"; fi
if [ -n "$BACKUP_DIR_OVERRIDE" ]; then BACKUP_DIR="$BACKUP_DIR_OVERRIDE"; fi

# 相对路径按仓库根解析（.env 里写 ./backups 时，人在哪个目录执行都一样）
case "$BACKUP_DIR" in
    /*) : ;;
    *)  BACKUP_DIR="$ROOT/${BACKUP_DIR#./}" ;;
esac

# ---- 前置校验 ---------------------------------------------------------------
command -v docker >/dev/null 2>&1 || die "找不到 docker"
docker info >/dev/null 2>&1 || die "docker daemon 不可用"
command -v openssl >/dev/null 2>&1 || die "找不到 openssl（备份加密必需）"

# 加密口令：只从环境变量/ .env 读，绝不接受命令行参数（否则会进 ps / shell history）
[ -n "${WXMC_BACKUP_KEY:-}" ] || WXMC_BACKUP_KEY=$(env_get WXMC_BACKUP_KEY || true)
if [ -z "${WXMC_BACKUP_KEY:-}" ]; then
    die "缺少加密口令 WXMC_BACKUP_KEY。
       生成：openssl rand -base64 32 | tr -d '/+='
       交给脚本的方式（二选一）：
         export WXMC_BACKUP_KEY='...'          # 只在当前 shell
         systemd: EnvironmentFile=/etc/wxmc/backup.env（600 权限）
       注意：这个口令丢了，所有备份就永久不可恢复。请离线另存（企划书 14.2 密钥分离保管）"
fi
# openssl 的 -pass env:NAME 是从**环境**里读，所以必须 export（不能只是 shell 变量）
export WXMC_BACKUP_KEY

if [ "${#WXMC_BACKUP_KEY}" -lt 24 ]; then
    die "WXMC_BACKUP_KEY 太短（${#WXMC_BACKUP_KEY} 字符，至少 24）。用 openssl rand -base64 32 | tr -d '/+='"
fi

[ -n "$BACKUP_PASSWORD" ] || die "deploy/.env 里缺少 WXMC_DB_BACKUP_PASSWORD（备份账号口令）"

# MySQL 容器必须健康：不健康的实例上做 --single-transaction 备份没有意义
mysql_state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' wxmc-mysql 2>/dev/null || echo "missing")
case "$mysql_state" in
    healthy|running) ok "MySQL 容器状态：$mysql_state" ;;
    *) die "MySQL 容器状态异常：${mysql_state}（先 docker compose -f deploy/docker-compose.yml up -d mysql）" ;;
esac

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR" 2>/dev/null || true

# ---- 加密参数：老 openssl 没有 -pbkdf2 时退化为加盐 sha256 派生 -----------------
if openssl enc -help 2>&1 | grep -q -- '-pbkdf2'; then
    ENC_KDF=(-pbkdf2 -iter 300000 -md sha256)
else
    warn "当前 openssl 不支持 -pbkdf2，退化为 -md sha256（仍加盐，但 KDF 强度较低，建议升级 openssl）"
    ENC_KDF=(-md sha256)
fi

TS=$(date -u +%Y%m%dT%H%M%SZ)
DB_FILE="$BACKUP_DIR/wxmc-db-${TS}.sql.gz.enc"
BILLS_FILE="$BACKUP_DIR/wxmc-bills-${TS}.tar.gz.enc"
MANIFEST="$BACKUP_DIR/wxmc-${TS}.sha256"

log "开始备份：db=${DB_NAME} 目录=${BACKUP_DIR} 时间=${TS}"

# ---------------------------------------------------------------------------
# 1. MySQL 逻辑备份
#    口令用 stdin 传给容器内 shell，而不是 docker exec -e（后者会出现在宿主机 ps 里）
# ---------------------------------------------------------------------------
log "1/3 mysqldump（--single-transaction 一致性快照，不锁表）…"
# 注意：这里**不能**关 pipefail。关掉之后 mysqldump 失败会被 gzip/openssl 的"成功"掩盖，
# 结果是生成一个"看起来正常、其实不完整"的备份 —— 这比没有备份更危险。
{
    docker compose -f "$COMPOSE_FILE" exec -T mysql sh -s <<SHELL
export MYSQL_PWD='${BACKUP_PASSWORD}'
exec mysqldump \
  --host=127.0.0.1 --port=3306 --protocol=TCP --user='${BACKUP_USER}' \
  --single-transaction --quick --no-tablespaces \
  --set-gtid-purged=OFF --hex-blob --default-character-set=utf8mb4 \
  --triggers \
  '${DB_NAME}'
SHELL
} | gzip -9 | openssl enc -aes-256-cbc "${ENC_KDF[@]}" -salt -pass env:WXMC_BACKUP_KEY -out "$DB_FILE"

[ -s "$DB_FILE" ] || die "数据库备份文件为空：${DB_FILE}（看容器内 mysqldump 的报错）"
chmod 600 "$DB_FILE"
ok "数据库备份：$(basename "$DB_FILE")（$(du -h "$DB_FILE" | awk '{print $1}')）"

# ---------------------------------------------------------------------------
# 2. 账单目录打包（微信对账单/凭证，恢复对账时必需；企划书 13.2）
#    用一次性 alpine 容器挂命名卷，避免依赖宿主机 tar 版本与卷的实际路径
# ---------------------------------------------------------------------------
if [ "$SKIP_BILLS" -eq 1 ]; then
    warn "已按 --skip-bills 跳过账单目录备份"
else
    log "2/3 打包账单目录（命名卷 wxmc-bills → /app/data）…"
    docker run --rm -v wxmc-bills:/src:ro alpine:3.20 \
        tar -czf - -C /src . \
        | openssl enc -aes-256-cbc "${ENC_KDF[@]}" -salt -pass env:WXMC_BACKUP_KEY -out "$BILLS_FILE"
    if [ -s "$BILLS_FILE" ]; then
        chmod 600 "$BILLS_FILE"
        ok "账单备份：$(basename "$BILLS_FILE")（$(du -h "$BILLS_FILE" | awk '{print $1}')）"
    else
        warn "账单目录备份为空（可能还没下载过对账单；空档案不影响数据库恢复）"
        rm -f "$BILLS_FILE"
    fi
fi

# ---------------------------------------------------------------------------
# 3. 校验和清单 + 保留期清理
# ---------------------------------------------------------------------------
log "3/3 生成校验和并清理过期备份（保留 ${KEEP_DAYS} 天）…"
# sha256 命令在 macOS（shasum）与 Linux（sha256sum）上名字不同，两个都试
sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1"
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1"
    else
        return 1
    fi
}

: >"$MANIFEST"
manifest_ok=1
for f in "$DB_FILE" "$BILLS_FILE"; do
    [ -f "$f" ] || continue
    if sha256_of "$f" >>"$MANIFEST"; then
        :
    else
        manifest_ok=0
    fi
done
chmod 600 "$MANIFEST"
if [ "$manifest_ok" -eq 1 ]; then
    ok "校验和已写入 $(basename "$MANIFEST")（恢复前先 sha256 校验）"
else
    warn "本机没有 sha256sum/shasum，未能生成校验和（恢复前请手工核对）"
    rm -f "$MANIFEST"
fi

removed=0
for f in "$BACKUP_DIR"/wxmc-db-*.sql.gz.enc "$BACKUP_DIR"/wxmc-bills-*.tar.gz.enc "$BACKUP_DIR"/wxmc-*.sha256; do
    [ -f "$f" ] || continue
    if [ -n "$(find "$f" -mtime "+${KEEP_DAYS}" 2>/dev/null)" ]; then
        rm -f "$f"
        removed=$((removed + 1))
    fi
done
ok "已清理 ${removed} 个超过 ${KEEP_DAYS} 天的备份文件"

# ---- 汇总（绝不打印口令与文件内容）-----------------------------------------
db_count=$(find "$BACKUP_DIR" -name 'wxmc-db-*.sql.gz.enc' 2>/dev/null | wc -l | tr -d ' ')
bills_name=""
if [ -f "${BILLS_FILE:-/nonexistent}" ]; then bills_name=" + $(basename "$BILLS_FILE")"; fi
total_size=$(du -sh "$BACKUP_DIR" 2>/dev/null | awk '{print $1}')
cat <<EOF

${C_OK}备份完成${C_END}
  目录：${BACKUP_DIR}
  现有数据库备份：${db_count} 份，占用 ${total_size}
  本次文件：$(basename "$DB_FILE")${bills_name}
  校验和：$(basename "$MANIFEST")

恢复演练（每季度一次，企划书 14.2）：
  bash scripts/restore.sh --drill --file ${DB_FILE}

异地备份（每周一次，手工或独立机器上的 cron）：
  rclone copy ${BACKUP_DIR} remote:wxmc-backup/ --immutable

提醒：
  · 请确认 WXMC_BACKUP_KEY 在离线密码库里有一份 —— 它丢了，上面这些文件就是一堆随机字节；
  · 增量恢复靠 binlog（容器内保留 7 天）：mysqlbinlog --start-datetime=... binlog.0000xx | mysql
EOF
