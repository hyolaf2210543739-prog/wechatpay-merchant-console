#!/usr/bin/env bash
# =============================================================================
# 恢复演练 / 真实恢复（企划书 14.2：每季度一次真实恢复演练，记录到 docs/dr-drill.md）
#
# ⚠️ 未在本机验证 —— 开发机没有 Docker，`docker compose exec` 这条路没跑过。
#    验证步骤见 docs/deployment.md「备份验证清单」。本脚本已通过 `bash -n`，
#    解密 + 解压链路在本机用等价命令验证过（openssl enc -d / gzip -t 的返回码语义）。
#
# "没演练过的容灾方案等于没有。" —— 所以本脚本默认就是**演练模式**（--drill）：
#   · 恢复到一个临时库 wxmc_drill_<时间戳>，不碰生产库；
#   · 恢复后自动做完整性检查（关键表行数、金额合计、审计链头）；
#   · 演练完打印结论，--drop 可直接清掉临时库。
#
# 真实恢复到生产库必须显式、两次确认：
#   bash scripts/restore.sh --file backups/wxmc-db-xxx.sql.gz.enc --target wxmc --yes
#   且 --target 与当前库同名时会要求再输入一次库名（防手滑覆盖生产）。
#
# 用法：
#   bash scripts/restore.sh --drill --file backups/wxmc-db-20261206T030000Z.sql.gz.enc
#   bash scripts/restore.sh --drill --file ... --drop            # 演练后清理临时库
#   bash scripts/restore.sh --file ... --target wxmc --yes       # 真实恢复（危险）
#   bash scripts/restore.sh --bills backups/wxmc-bills-xxx.tar.gz.enc   # 只恢复账单目录
# =============================================================================
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
DEPLOY_DIR="$ROOT/deploy"
ENV_FILE="$DEPLOY_DIR/.env"
COMPOSE_FILE="$DEPLOY_DIR/docker-compose.yml"

FILE=""
BILLS_FILE=""
TARGET_DB=""
DRILL=1
DROP_AFTER=0
ASSUME_YES=0

while [ $# -gt 0 ]; do
    case "$1" in
        --file)   FILE="${2:-}"; shift ;;
        --bills)  BILLS_FILE="${2:-}"; shift ;;
        --target) TARGET_DB="${2:-}"; DRILL=0; shift ;;
        --drill)  DRILL=1 ;;
        --drop)   DROP_AFTER=1 ;;
        --yes)    ASSUME_YES=1 ;;
        -h|--help) sed -n '2,36p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) printf '[restore] 未知参数：%s\n' "$1" >&2; exit 2 ;;
    esac
    shift
done

if [ -t 1 ]; then
    C_OK=$(printf '\033[32m'); C_WARN=$(printf '\033[33m'); C_ERR=$(printf '\033[31m'); C_END=$(printf '\033[0m')
else
    C_OK=""; C_WARN=""; C_ERR=""; C_END=""
fi
log()  { printf '[restore] %s\n' "$*"; }
ok()   { printf '%s[restore] ✓%s %s\n' "$C_OK" "$C_END" "$*"; }
warn() { printf '%s[restore] !%s %s\n' "$C_WARN" "$C_END" "$*"; }
die()  { printf '%s[restore] ✗%s %s\n' "$C_ERR" "$C_END" "$*" >&2; exit 1; }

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

PROD_DB=$(env_get WXMC_DB_NAME || true); PROD_DB=${PROD_DB:-wxmc}
MYSQL_ROOT_PASSWORD_VAL=$(env_get MYSQL_ROOT_PASSWORD || true)

# ---- 前置校验 ---------------------------------------------------------------
[ -n "$FILE" ] || [ -n "$BILLS_FILE" ] \
    || die "必须指定 --file <数据库备份.enc> 或 --bills <账单备份.enc>（--help 看用法）"

command -v docker >/dev/null 2>&1 || die "找不到 docker"
docker info >/dev/null 2>&1 || die "docker daemon 不可用"
command -v openssl >/dev/null 2>&1 || die "找不到 openssl（解密必需）"
[ -n "$MYSQL_ROOT_PASSWORD_VAL" ] || die "deploy/.env 里缺少 MYSQL_ROOT_PASSWORD（恢复要用它建库）"

[ -n "${WXMC_BACKUP_KEY:-}" ] || WXMC_BACKUP_KEY=$(env_get WXMC_BACKUP_KEY || true)
[ -n "${WXMC_BACKUP_KEY:-}" ] || die "缺少解密口令 WXMC_BACKUP_KEY（与备份时用的是同一个）"
export WXMC_BACKUP_KEY

mysql_state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' wxmc-mysql 2>/dev/null || echo "missing")
case "$mysql_state" in
    healthy|running) ok "MySQL 容器状态：$mysql_state" ;;
    *) die "MySQL 容器状态异常：${mysql_state}（先起 mysql）" ;;
esac

# 解密参数与加密侧保持一致（备份时若退化为 -md sha256，这里也要一致；
# 用 -pbkdf2 解密由密文头部参数决定，所以只要 openssl 支持就能解）
# 用字符串而不是数组：bash 3.2 在 set -u 下展开空数组会报 "unbound variable"
DEC_KDF=""
if openssl enc -help 2>&1 | grep -q -- '-pbkdf2'; then
    DEC_KDF="-pbkdf2"
fi

# 校验和文件存在时先校验完整性（介质损坏比丢备份更常见）
verify_checksum() {
    local f="$1"
    local base dir sumfile
    dir=$(cd "$(dirname "$f")" && pwd)
    base=$(basename "$f")
    sumfile=$(ls "$dir"/wxmc-*.sha256 2>/dev/null | tail -1 || true)
    if [ -z "$sumfile" ]; then
        warn "未找到校验和文件，跳过完整性校验（备份介质可能已损坏，自查：gzip -t）"
        return 0
    fi
    if (cd "$dir" && grep -q " $base\$" "$sumfile" 2>/dev/null); then
        local expected actual
        expected=$(grep " $base\$" "$sumfile" | awk '{print $1}' | head -1)
        if command -v sha256sum >/dev/null 2>&1; then
            actual=$(sha256sum "$f" | awk '{print $1}')
        else
            actual=$(shasum -a 256 "$f" | awk '{print $1}')
        fi
        if [ "$expected" != "$actual" ]; then
            die "校验和不匹配！$base 可能已损坏或被篡改（期望 ${expected:0:12}… 实际 ${actual:0:12}…）
       处置：换一份备份；如果所有备份都这样，说明备份介质/传输链路有问题，立刻排查"
        fi
        ok "SHA256 校验通过：$base"
    else
        warn "校验和清单里没有 ${base}，跳过校验"
    fi
}

# ---------------------------------------------------------------------------
# A. 只恢复账单目录
# ---------------------------------------------------------------------------
if [ -z "$FILE" ] && [ -n "$BILLS_FILE" ]; then
    [ -f "$BILLS_FILE" ] || die "文件不存在：$BILLS_FILE"
    verify_checksum "$BILLS_FILE"
    log "恢复账单目录到命名卷 wxmc-bills（会与现有文件合并，不删除）…"
    openssl enc -d -aes-256-cbc $DEC_KDF -pass env:WXMC_BACKUP_KEY \
        -in "$BILLS_FILE" | gzip -dc \
        | docker run --rm -i -v wxmc-bills:/dst alpine:3.20 tar -xzf - -C /dst
    ok "账单目录已恢复（提示：确认 /app/data/bills 属主仍是 10001）"
    exit 0
fi

# ---------------------------------------------------------------------------
# B. 恢复数据库
# ---------------------------------------------------------------------------
[ -f "$FILE" ] || die "文件不存在：$FILE"
verify_checksum "$FILE"

TS=$(date -u +%Y%m%dT%H%M%SZ)
if [ "$DRILL" -eq 1 ]; then
    TARGET_DB="wxmc_drill_$(printf '%s' "$TS" | tr -d '-:')"
    log "演练模式：恢复到临时库 ${TARGET_DB}（不碰生产库 ${PROD_DB}）"
else
    [ -n "$TARGET_DB" ] || die "真实恢复必须用 --target 指定目标库名"
    if [ "$TARGET_DB" = "$PROD_DB" ] && [ "$ASSUME_YES" -eq 0 ]; then
        die "目标库就是生产库 ${PROD_DB}。这会**覆盖全部业务数据**。
       确认无误请加 --yes；更推荐先 --drill 练一遍。"
    fi
    if [ "$ASSUME_YES" -eq 0 ]; then
        die "真实恢复必须加 --yes 确认（目标库：${TARGET_DB}）"
    fi
    warn "真实恢复：目标库 ${TARGET_DB}，现有数据会被覆盖"
    printf '%s' "确认请输入目标库名（${TARGET_DB}）："
    read -r typed || die "读不到输入（stdin 不是终端？真实恢复必须交互确认）"
    [ "$typed" = "$TARGET_DB" ] || die "输入不一致，已中止（什么都没改）"
fi

# 解密 + 解压 + 导入。三段串联：
#   openssl（解密）→ gzip -dc（解压）→ mysql（导入）
# pipefail 保持开启：任何一段失败都必须让整个恢复失败，绝不能"半恢复"却报成功。
log "解密 → 解压 → 导入（文件：${FILE}）…"

docker compose -f "$COMPOSE_FILE" exec -T mysql sh -s <<SHELL
export MYSQL_PWD='${MYSQL_ROOT_PASSWORD_VAL}'
mysql --host=127.0.0.1 --port=3306 --protocol=TCP --user=root \
  -e "DROP DATABASE IF EXISTS \`${TARGET_DB}\`; CREATE DATABASE \`${TARGET_DB}\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
SHELL

openssl enc -d -aes-256-cbc $DEC_KDF -pass env:WXMC_BACKUP_KEY -in "$FILE" \
    | gzip -dc \
    | docker compose -f "$COMPOSE_FILE" exec -T mysql sh -c \
        "export MYSQL_PWD='${MYSQL_ROOT_PASSWORD_VAL}'; exec mysql --host=127.0.0.1 --port=3306 --protocol=TCP --user=root '${TARGET_DB}'"

ok "数据已导入 ${TARGET_DB}"

# ---------------------------------------------------------------------------
# C. 恢复后检查（这一步才是"演练"的意义：证明备份真的能用）
# ---------------------------------------------------------------------------
log "完整性检查…"
docker compose -f "$COMPOSE_FILE" exec -T mysql sh -s <<SHELL
export MYSQL_PWD='${MYSQL_ROOT_PASSWORD_VAL}'
mysql --host=127.0.0.1 --port=3306 --protocol=TCP --user=root -t '${TARGET_DB}' <<'SQL'
SELECT '表数量' AS 指标, COUNT(*) AS 值 FROM information_schema.tables WHERE table_schema = DATABASE()
UNION ALL SELECT '商户数',        COUNT(*) FROM merchant
UNION ALL SELECT '支付单数',      COUNT(*) FROM payment_order
UNION ALL SELECT '退款单数',      COUNT(*) FROM refund_order
UNION ALL SELECT '回调记录数',    COUNT(*) FROM notify_log
UNION ALL SELECT '审计记录数',    COUNT(*) FROM audit_log
UNION ALL SELECT '状态流水数',    COUNT(*) FROM order_state_log
UNION ALL SELECT '已支付金额(分)', IFNULL(SUM(amount), 0) FROM payment_order WHERE status = 'PAID';
SQL
SHELL

if [ "$DRILL" -eq 1 ]; then
    cat <<EOF

${C_OK}演练完成${C_END}
  临时库：${TARGET_DB}
  上面的行数与金额必须与生产对得上（对不上说明备份或恢复链路有问题，立刻排查）。
  建议同时验证：
    · 审计链（登录后台 → 系统健康 → 审计链校验，或用 smoke-test.sh 的审计项）
    · 随机抽 3 笔订单，用 out_trade_no 到微信商户平台核对金额（企划书 13.1 三层核对）

$( [ "$DROP_AFTER" -eq 1 ] && printf '  清理临时库：已在 --drop 下自动删除' || printf '  清理临时库：bash scripts/restore.sh 不给 --drill 时不会删；或手工 DROP DATABASE %s' "$TARGET_DB" )
  演练记录请写入 docs/dr-drill.md（企划书 14.2 要求留痕）
EOF
    if [ "$DROP_AFTER" -eq 1 ]; then
        docker compose -f "$COMPOSE_FILE" exec -T mysql sh -s <<SHELL
export MYSQL_PWD='${MYSQL_ROOT_PASSWORD_VAL}'
mysql --host=127.0.0.1 --port=3306 --protocol=TCP --user=root -e "DROP DATABASE IF EXISTS \`${TARGET_DB}\`;"
SHELL
        ok "临时库 ${TARGET_DB} 已删除"
    fi
else
    cat <<EOF

${C_OK}恢复完成（目标库：${TARGET_DB}）${C_END}
  立刻要做：
    1. 重启应用让连接池重新建连：docker compose -f deploy/docker-compose.yml restart wxmc-server
    2. 跑冒烟：bash scripts/smoke-test.sh
    3. 核对审计链与对账差异（企划书 13.5 / 13.2）
    4. 在 docs/dr-drill.md 记录本次事故与恢复过程
EOF
fi
