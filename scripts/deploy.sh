#!/usr/bin/env bash
# =============================================================================
# 一键部署（企划书 19.1：新机器 30 分钟内完成首笔测试支付）
#
# ⚠️ 未在本机验证 docker compose up —— 开发机（macOS）没有安装 Docker。
#    真机验证步骤见 docs/deployment.md「部署验证清单」，最少要做这四步：
#      docker compose -f deploy/docker-compose.yml config -q   # 语法与变量插值
#      bash scripts/deploy.sh --check-only                     # 只跑前置检查
#      bash scripts/deploy.sh                                  # 真正起栈
#      bash scripts/smoke-test.sh                              # 冒烟
#    本脚本已通过 `bash -n` 语法校验，并且刻意只用 bash 3.2 兼容语法
#    （macOS 自带 /bin/bash 是 3.2：没有关联数组、没有 ${var,,}、没有 mapfile）。
#
# 这个脚本做的事情（顺序即执行顺序）：
#   1. 前置检查：docker/compose 是否存在、daemon 是否可用、磁盘余量、端口占用；
#   2. .env 校验：必填项非空、不是占位符、KEK 必须真的是 32 字节、口令字符集合法；
#   3. 给出密钥生成建议（**不代写** .env：密钥落盘的历史版本是事故来源）；
#   4. TLS 证书：缺失时生成自签证书（仅联调可用，生产必须换正式证书）；
#   5. docker compose config 语法校验 → up -d → 等健康（mysql/redis/server/web）；
#   6. 等一次性作业 db-grants 成功（最小权限收紧，失败即中止部署）；
#   7. 跑冒烟测试（健康 / 登录 / 订单列表 / 审计链 / 回调只收 POST）；
#   8. 打印访问地址与"下一步做什么"。
#
# 用法：
#   bash scripts/deploy.sh                 # 标准部署（含冒烟）
#   bash scripts/deploy.sh --check-only    # 只做检查，不起容器（首次上机建议先跑）
#   bash scripts/deploy.sh --monitoring    # 同时启动 prometheus + grafana
#   bash scripts/deploy.sh --build         # 强制重新构建镜像（发版时用）
#   bash scripts/deploy.sh --skip-smoke    # 跳过冒烟（仅限排障场景）
# =============================================================================
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
DEPLOY_DIR="$ROOT/deploy"
ENV_FILE="$DEPLOY_DIR/.env"
COMPOSE_FILE="$DEPLOY_DIR/docker-compose.yml"
CERTS_DIR="$DEPLOY_DIR/certs"

MONITORING=0
CHECK_ONLY=0
BUILD=0
SKIP_SMOKE=0

# ---- 输出约定：本地终端有颜色，CI/重定向到文件时退化为纯文本 ------------------
if [ -t 1 ]; then
    C_OK=$(printf '\033[32m'); C_WARN=$(printf '\033[33m')
    C_ERR=$(printf '\033[31m'); C_DIM=$(printf '\033[2m'); C_END=$(printf '\033[0m')
else
    C_OK=""; C_WARN=""; C_ERR=""; C_DIM=""; C_END=""
fi

log()  { printf '%s[deploy]%s %s\n' "$C_DIM" "$C_END" "$*"; }
step() { printf '\n%s==> %s%s\n' "$C_OK" "$*" "$C_END"; }
ok()   { printf '%s  ✓%s %s\n' "$C_OK" "$C_END" "$*"; }
warn() { printf '%s  ! %s%s\n' "$C_WARN" "$C_END" "$*"; }
die()  { printf '%s  ✗ %s%s\n' "$C_ERR" "$C_END" "$*" >&2; exit 1; }

# ---- 参数解析 ---------------------------------------------------------------
while [ $# -gt 0 ]; do
    case "$1" in
        --monitoring)  MONITORING=1 ;;
        --check-only)  CHECK_ONLY=1 ;;
        --build)       BUILD=1 ;;
        --skip-smoke)  SKIP_SMOKE=1 ;;
        -h|--help)
            sed -n '2,40p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
            exit 0 ;;
        *) die "未知参数：$1（用 --help 看用法）" ;;
    esac
    shift
done

# ---------------------------------------------------------------------------
# 安全读取 .env：**不能 source**
#   因为 .env 里有 `WXMC_RECONCILE_CRON=0 0 2 * * *` 这种带空格的值，
#   source 会把它们拆成多个词并当作命令执行（这就是"部署脚本自己把自己搞崩"的经典写法）。
# ---------------------------------------------------------------------------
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

# 必填项检查：$1=变量名 $2=中文说明 $3=生成建议（可选）
require_env() {
    local name="$1" desc="$2" hint="${3:-}" val
    val=$(env_get "$name")
    if [ -z "$val" ]; then
        die "$name 未设置（${desc}）。$hint"
    fi
    case "$val" in
        *CHANGE_ME*)
            die "$name 还是占位符（${desc}）。$hint" ;;
    esac
    ok "$name 已设置（${desc}）"
}

# ---------------------------------------------------------------------------
# 0. 环境与依赖
# ---------------------------------------------------------------------------
step "0/8 环境检查"

case "$(uname -s)" in
    Linux)  ok "操作系统：Linux（本项目部署目标）" ;;
    Darwin) warn "当前是 macOS：只能用于联调，生产目标是 Linux 主机（docker 卷/权限行为不同）" ;;
    *)      warn "未识别的操作系统 $(uname -s)，请确认 docker 可用" ;;
esac

command -v docker >/dev/null 2>&1 \
    || die "找不到 docker。安装文档：https://docs.docker.com/engine/install/"
ok "docker 已安装：$(docker --version 2>/dev/null | head -1)"

if ! docker info >/dev/null 2>&1; then
    die "docker daemon 不可用。Linux 上通常是：sudo systemctl start docker；
      也可能是当前用户不在 docker 组（sudo usermod -aG docker \$USER 后重新登录）"
fi
ok "docker daemon 可访问"

docker compose version >/dev/null 2>&1 \
    || die "找不到 docker compose v2 插件（需要 'docker compose'，不是老的 docker-compose）"
ok "compose 版本：$(docker compose version --short 2>/dev/null || echo 'v2')"

command -v openssl >/dev/null 2>&1 || die "找不到 openssl（用于证书与密钥长度校验）"
ok "openssl 可用"

# 磁盘：镜像 + 数据库 + 账单，20GB 起步比较安全（企划书 12.2：10 万笔/天约 73GB/年）
avail_kb=$(df -Pk "$ROOT" | awk 'NR==2 {print $4}')
avail_gb=$((avail_kb / 1024 / 1024))
if [ "$avail_gb" -lt 10 ]; then
    die "磁盘可用空间仅 ${avail_gb}GB，至少需要 10GB（镜像约 2.5GB + 数据库 + 账单）"
elif [ "$avail_gb" -lt 20 ]; then
    warn "磁盘可用空间 ${avail_gb}GB，建议 ≥20GB（按 10 万笔/天估算年增 73GB）"
else
    ok "磁盘可用空间 ${avail_gb}GB"
fi

# 端口占用检查：栈已在运行时跳过（up -d 属于增量更新）
stack_running=0
if docker ps --format '{{.Names}}' 2>/dev/null | grep -qx 'wxmc-web'; then
    stack_running=1
    warn "检测到 wxmc 已在运行：本次按「增量更新」处理，跳过端口占用检查"
fi

port_busy() {
    local port="$1"
    # 优先"查监听"而不是"去连接"：
    #   连接测试(/dev/tcp)在防火墙 DROP 而非 REJECT 时会一直等到 TCP 超时（几十秒），
    #   部署脚本卡在这里且没有任何输出，非常难排查。
    if command -v ss >/dev/null 2>&1; then
        ss -Hltn "sport = :${port}" 2>/dev/null | grep -q . && return 0
        return 1
    fi
    if command -v lsof >/dev/null 2>&1; then
        lsof -nP -iTCP:"${port}" -sTCP:LISTEN >/dev/null 2>&1 && return 0
        return 1
    fi
    if command -v nc >/dev/null 2>&1; then
        nc -z -w 2 127.0.0.1 "${port}" >/dev/null 2>&1 && return 0
        return 1
    fi
    # 最后兜底：bash 内建 /dev/tcp（极简系统上 ss/lsof/nc 都没有时）
    if (exec 3<>"/dev/tcp/127.0.0.1/${port}") 2>/dev/null; then
        exec 3>&- 2>/dev/null || true
        return 0
    fi
    return 1
}

if [ "$stack_running" -eq 0 ]; then
    http_port=$(env_get WXMC_HTTP_PORT);  http_port=${http_port:-80}
    https_port=$(env_get WXMC_HTTPS_PORT); https_port=${https_port:-443}
    for p in "$http_port" "$https_port"; do
        if port_busy "$p"; then
            die "端口 $p 已被占用（本机已有 web 服务？）。
       改端口：在 deploy/.env 里设置 WXMC_HTTP_PORT / WXMC_HTTPS_PORT
       查占用：Linux → ss -ltnp | grep :$p ；macOS → lsof -nP -iTCP:$p -sTCP:LISTEN"
        fi
        ok "端口 $p 空闲"
    done
fi

# ---------------------------------------------------------------------------
# 1. .env 与必填项
# ---------------------------------------------------------------------------
step "1/8 配置检查（deploy/.env）"

if [ ! -f "$ENV_FILE" ]; then
    cp "$DEPLOY_DIR/.env.example" "$ENV_FILE"
    chmod 600 "$ENV_FILE" 2>/dev/null || true
    warn "已从 .env.example 生成 deploy/.env（权限 600）。"
    die "请先填写 deploy/.env 里所有 CHANGE_ME_* 占位符：
       1) bash scripts/gen-keys.sh           # 生成 JWT / KEK / 各类口令建议值
       2) vim deploy/.env                    # 逐个替换
       3) bash scripts/deploy.sh --check-only
       提示：WXMC_BACKUP_KEY 必须另外抄一份到离线密码库，丢了等于所有备份报废（企划书 14.2）。"
fi

# 权限提醒：.env 里有全部凭据，不能是 644
if [ "$(uname -s)" = "Linux" ]; then
    perm=$(stat -c '%a' "$ENV_FILE" 2>/dev/null || echo "600")
    case "$perm" in
        600|400) ok ".env 权限 ${perm}（仅属主可读）" ;;
        *)       warn ".env 权限是 ${perm}，建议 chmod 600 deploy/.env" ;;
    esac
fi

require_env WXMC_CONSOLE_DOMAIN "管理后台域名" "例：console.pay.example.com（.env.example 里有说明）"
require_env WXMC_NOTIFY_DOMAIN  "微信回调域名" "例：notify.pay.example.com，必须与后台域名不同（企划书 11.4）"
require_env MYSQL_ROOT_PASSWORD "MySQL root 口令" "用 bash scripts/gen-keys.sh 生成"
require_env WXMC_DB_PASSWORD    "应用账号口令"    "用 bash scripts/gen-keys.sh 生成"
require_env WXMC_DB_READONLY_PASSWORD "只读报表账号口令" "用 bash scripts/gen-keys.sh 生成"
require_env WXMC_DB_BACKUP_PASSWORD   "备份账号口令"     "用 bash scripts/gen-keys.sh 生成"
require_env WXMC_REDIS_PASSWORD "Redis 口令"      "用 bash scripts/gen-keys.sh 生成"
require_env WXMC_JWT_SECRET     "JWT 签名密钥"    "openssl rand -base64 48"
require_env WXMC_KEK_BASE64     "信封加密 KEK"    "openssl rand -base64 32（必须是 32 字节）"
require_env WXMC_ADMIN_INITIAL_PASSWORD "初始管理员口令" "用 bash scripts/gen-keys.sh 生成；登录后立即改密"
require_env WXMC_BACKUP_KEY     "备份加密口令"    "openssl rand -base64 32 | tr -d '/+='（离线另存！）"
require_env WXMC_SMOKE_USERNAME "冒烟测试账号"    "首次部署可填 admin"
require_env WXMC_SMOKE_PASSWORD "冒烟测试口令"    "首次部署可填与初始管理员口令相同"

# ---- 深度校验（只靠"非空"挡不住配置错误，很多事故都是配错了一个字符）----
jwt=$(env_get WXMC_JWT_SECRET)
if [ "${#jwt}" -lt 44 ]; then
    die "WXMC_JWT_SECRET 只有 ${#jwt} 字符，太短。用 openssl rand -base64 48（约 64 字符）"
fi
ok "WXMC_JWT_SECRET 长度 ${#jwt} 字符"

kek=$(env_get WXMC_KEK_BASE64)
kek_bytes=$(printf '%s' "$kek" | openssl base64 -d -A 2>/dev/null | wc -c | tr -d ' ')
if [ "${kek_bytes:-0}" != "32" ]; then
    die "WXMC_KEK_BASE64 解码后是 ${kek_bytes:-0} 字节，必须是 32 字节（AES-256）。
       生成：openssl rand -base64 32
       自检：printf '%s' '<你的KEK>' | openssl base64 -d -A | wc -c   # 应输出 32"
fi
ok "WXMC_KEK_BASE64 解码为 32 字节（AES-256）"

# 口令字符集：这些值会经过 compose 变量插值与 MySQL 权限脚本的 sed 渲染，
# 出现 $ ' " \ | & / 空格 会导致插值错乱或 SQL 语法错误（见 .env.example 三条铁律第 2 条）
check_charset() {
    local name="$1" val="$2" minlen="$3"
    if ! printf '%s' "$val" | grep -Eq '^[A-Za-z0-9._~!@#%^*+=:?-]+$'; then
        die "$name 含不允许的字符。只允许 A-Za-z0-9 . _ ~ ! @ # % ^ * + = : ? -
       原因：这些值要过 docker compose 插值与 SQL 渲染；用 scripts/gen-keys.sh 生成最稳"
    fi
    if [ "${#val}" -lt "$minlen" ]; then
        die "$name 长度 ${#val} 不足 $minlen 位"
    fi
}
check_charset WXMC_DB_PASSWORD            "$(env_get WXMC_DB_PASSWORD)" 16
check_charset WXMC_DB_READONLY_PASSWORD   "$(env_get WXMC_DB_READONLY_PASSWORD)" 16
check_charset WXMC_DB_BACKUP_PASSWORD     "$(env_get WXMC_DB_BACKUP_PASSWORD)" 16
check_charset MYSQL_ROOT_PASSWORD         "$(env_get MYSQL_ROOT_PASSWORD)" 16
check_charset WXMC_REDIS_PASSWORD         "$(env_get WXMC_REDIS_PASSWORD)" 16
check_charset WXMC_BACKUP_KEY             "$(env_get WXMC_BACKUP_KEY)" 24
ok "数据库/Redis/备份口令字符集与长度合法"

# 示例域名只是提示，不阻塞（本地联调必须允许自签 + 假域名）
console_domain=$(env_get WXMC_CONSOLE_DOMAIN)
notify_domain=$(env_get WXMC_NOTIFY_DOMAIN)
if [ "$console_domain" = "$notify_domain" ]; then
    die "WXMC_CONSOLE_DOMAIN 和 WXMC_NOTIFY_DOMAIN 相同。企划书 11.4 要求后台与回调网关用不同域名
       （这样回调域名被刷时可以单独封禁，不影响后台登录）"
fi
case "$console_domain$notify_domain" in
    *example.com*)
        warn "域名仍是 example.com：仅可用于本地联调。生产要换成已备案的真实域名（企划书 9.2）" ;;
esac

# 监控 profile 的额外必填项
if [ "$MONITORING" -eq 1 ]; then
    require_env WXMC_GRAFANA_ADMIN_PASSWORD "Grafana 管理员口令" "openssl rand -base64 18 | tr -d '/+=' | cut -c1-16"
fi

# 密钥没配好时的建议（不代写，原因见脚本头部说明）
if [ "$(env_get WXMC_JWT_SECRET)" = "" ] || [ "$(env_get WXMC_KEK_BASE64)" = "" ]; then
    warn "建议执行 bash scripts/gen-keys.sh 生成全部密钥建议值（只打印到终端，不写文件）"
fi

# ---------------------------------------------------------------------------
# 2. TLS 证书
# ---------------------------------------------------------------------------
step "2/8 TLS 证书"

mkdir -p "$CERTS_DIR"
cert_is_selfsigned=0
if [ -f "$CERTS_DIR/fullchain.pem" ] && [ -f "$CERTS_DIR/privkey.pem" ]; then
    ok "已存在证书：$CERTS_DIR/fullchain.pem"
    if openssl x509 -in "$CERTS_DIR/fullchain.pem" -noout -text 2>/dev/null | grep -q "CN *= *${console_domain}"; then
        ok "证书 CN 与后台域名一致：$console_domain"
    else
        warn "证书 CN/ SAN 可能不包含 ${console_domain}，浏览器会告警。生产请用正式证书"
    fi
    # 有效期提醒（企划书 19.5：30/7/1 天三档）
    not_after=$(openssl x509 -in "$CERTS_DIR/fullchain.pem" -noout -enddate 2>/dev/null | cut -d= -f2)
    if [ -n "$not_after" ]; then
        if openssl x509 -in "$CERTS_DIR/fullchain.pem" -noout -checkend 604800 >/dev/null 2>&1; then
            ok "证书 7 天内不会过期（到期时间：${not_after}）"
        else
            warn "证书将在 7 天内过期（${not_after}），请立即续期"
        fi
    fi
else
    warn "未找到 TLS 证书，生成自签证书（**仅联调用**；生产必须替换为正式证书）"
    tmpcfg=$(mktemp "${TMPDIR:-/tmp}/wxmc-req.XXXXXX")
    cat >"$tmpcfg" <<EOF
[req]
distinguished_name = dn
x509_extensions = v3_req
prompt = no
[dn]
CN = ${console_domain}
O = wxmc
[v3_req]
subjectAltName = DNS:${console_domain}, DNS:${notify_domain}
basicConstraints = CA:FALSE
keyUsage = digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth
EOF
    openssl req -x509 -nodes -newkey rsa:2048 -sha256 -days 365 \
        -keyout "$CERTS_DIR/privkey.pem" -out "$CERTS_DIR/fullchain.pem" \
        -config "$tmpcfg" -extensions v3_req >/dev/null 2>&1 \
        || { rm -f "$tmpcfg"; die "自签证书生成失败（openssl req 报错），请手工放置 deploy/certs/{fullchain,privkey}.pem"; }
    rm -f "$tmpcfg"
    chmod 600 "$CERTS_DIR/privkey.pem"
    chmod 644 "$CERTS_DIR/fullchain.pem"
    cert_is_selfsigned=1
    ok "自签证书已生成（SAN：$console_domain, ${notify_domain}）"
fi

if [ "$cert_is_selfsigned" -eq 1 ]; then
    warn "浏览器会提示证书不受信任 —— 生产请用 Let's Encrypt（certbot）或商业证书"
fi

# ---------------------------------------------------------------------------
# 3. compose 语法与变量插值校验
# ---------------------------------------------------------------------------
step "3/8 compose 配置校验"

docker compose -f "$COMPOSE_FILE" config -q \
    || die "docker compose config 校验失败：请检查 deploy/.env 与 deploy/docker-compose.yml
       （常见原因：.env 里某行缺 = 号、值里有未转义的 \$、或必填变量为空）"
ok "docker compose config 通过"

if [ "$CHECK_ONLY" -eq 1 ]; then
    step "只做检查（--check-only），未启动任何容器"
    printf '\n%s检查全部通过。下一步：bash scripts/deploy.sh%s\n\n' "$C_OK" "$C_END"
    exit 0
fi

# ---------------------------------------------------------------------------
# 4. 起栈
# ---------------------------------------------------------------------------
step "4/8 启动容器（docker compose up -d）"

profile_args=""
if [ "$MONITORING" -eq 1 ]; then profile_args="--profile monitoring"; fi
build_args=""
if [ "$BUILD" -eq 1 ]; then build_args="--build"; fi

# 注意：$profile_args / $build_args 故意不加引号，靠 word splitting 拆成多个参数
# shellcheck disable=SC2086
docker compose -f "$COMPOSE_FILE" $profile_args up -d $build_args \
    || die "docker compose up 失败：看上方的构建/拉取错误。
       常见原因：镜像 tag 不存在（联网机器上先 docker pull 验证）、磁盘不足、端口被占。"

# ---------------------------------------------------------------------------
# 5. 等健康
# ---------------------------------------------------------------------------
step "5/8 等待服务健康（最长 6 分钟；首次启动要建表 + 拉镜像）"

wait_healthy() {
    local name="$1" limit="$2" waited=0 status
    while [ "$waited" -lt "$limit" ]; do
        status=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \
                 "$name" 2>/dev/null || echo "missing")
        case "$status" in
            healthy) ok "$name 健康"; return 0 ;;
            unhealthy)
                docker logs --tail 40 "$name" 2>&1 || true
                die "$name 处于 unhealthy：上面是最后 40 行日志。
       排查：docker compose -f deploy/docker-compose.yml logs $name" ;;
            missing)
                die "容器 $name 不存在：docker compose up 可能没成功" ;;
        esac
        if [ $((waited % 30)) -eq 0 ]; then
            log "  $name 当前状态：${status}（已等 ${waited}s）"
        fi
        sleep 5
        waited=$((waited + 5))
    done
    docker logs --tail 40 "$name" 2>&1 || true
    die "$name 在 ${limit}s 内未变健康。上面是最后 40 行日志。"
}

wait_healthy wxmc-mysql  240
wait_healthy wxmc-redis  120
wait_healthy wxmc-server 300
wait_healthy wxmc-web     120

# 一次性作业：db-grants（最小权限收紧）。失败必须中止 —— 宁可部署失败，
# 也不要带着"审计表可改可删"的配置上线（企划书 13.5）。
step "6/8 收紧数据库最小权限（一次性作业 db-grants）"

waited=0
while [ "$waited" -lt 180 ]; do
    state=$(docker inspect -f '{{.State.Status}}' wxmc-db-grants 2>/dev/null || echo "missing")
    if [ "$state" = "missing" ]; then
        die "容器 wxmc-db-grants 不存在（compose 里应有该服务）"
    fi
    [ "$state" = "running" ] || break
    sleep 3
    waited=$((waited + 3))
done
if [ "$state" = "running" ]; then
    die "db-grants 超时未结束（>180s）：docker logs wxmc-db-grants"
fi

grant_code=$(docker inspect -f '{{.State.ExitCode}}' wxmc-db-grants 2>/dev/null || echo "1")
if [ "$grant_code" != "0" ]; then
    docker logs --tail 60 wxmc-db-grants 2>&1 || true
    die "db-grants 失败（退出码 ${grant_code}）。上面是日志。
       常见原因：WXMC_DB_READONLY_PASSWORD / WXMC_DB_BACKUP_PASSWORD 含非法字符，
       或 cfg 里账号名与实际不一致。修复后重跑：docker compose -f deploy/docker-compose.yml up -d db-grants"
fi
ok "最小权限已应用：audit_log / order_state_log / secret_audit 仅 INSERT+SELECT"

# ---------------------------------------------------------------------------
# 6. 冒烟
# ---------------------------------------------------------------------------
step "7/8 冒烟测试"

if [ "$SKIP_SMOKE" -eq 1 ]; then
    warn "已按 --skip-smoke 跳过（不推荐：跳过就等于不知道这套栈能不能用）"
else
    # 自签证书场景需要 -k；冒烟脚本自己会判断
    if bash "$ROOT/scripts/smoke-test.sh" --console "$console_domain" --https-port "$(env_get WXMC_HTTPS_PORT || true)"; then
        ok "冒烟通过"
    else
        printf '\n' >&2
        die "冒烟失败。排查顺序：
       1) docker compose -f deploy/docker-compose.yml ps            # 谁不健康
       2) docker compose -f deploy/docker-compose.yml logs wxmc-server | tail -100
       3) 后端没起来常见原因：WXMC_DB_PASSWORD 与 MySQL 实际口令不一致、Flyway 迁移失败
       4) 修好后重跑：bash scripts/smoke-test.sh"
    fi
fi

# ---------------------------------------------------------------------------
# 完成
# ---------------------------------------------------------------------------
https_port=$(env_get WXMC_HTTPS_PORT); https_port=${https_port:-443}
base_url="https://${console_domain}"
if [ "$https_port" != "443" ]; then
    base_url="${base_url}:${https_port}"
fi

cat <<EOF

${C_OK}============================================================${C_END}
 部署完成
${C_OK}============================================================${C_END}

  管理后台：${base_url}/
  回调网关：https://${notify_domain}/notify/wechat/{merchantId}
  健康检查：${base_url}/healthz   （接入层）
            docker exec wxmc-server wget -qO- http://127.0.0.1:8080/actuator/health

${C_WARN}下一步（按顺序做，30 分钟内能跑通首笔测试支付）${C_END}
  1. 用 admin（WXMC_ADMIN_USERNAME）与初始口令登录，系统会强制改密；随后绑定 MFA（企划书 11.2）
  2. 「商户管理 → 新增商户」录入商户号，导入 API 证书与私钥（私钥会信封加密入库）
     导入时用的 APIv3 密钥只存在内存/密文里，绝不回显（企划书 11.3）
  3. 到微信支付商户平台把回调地址配成上面的回调网关地址（注意用**回调域名**，不是后台域名）
  4. 「系统 → 健康」看一眼：数据库/Redis 依赖 UP、审计链 valid、证书 30 天无到期
  5. 配好每日备份（企划书 14.2）：
       0 3 * * * cd ${ROOT} && mkdir -p logs && bash scripts/backup.sh >> logs/backup.log 2>&1
     备份口令 WXMC_BACKUP_KEY 必须离线另存 —— 丢了等于备份全废
  6. 每季度做一次恢复演练：bash scripts/restore.sh --drill

${C_DIM}常用运维命令${C_END}
  docker compose -f deploy/docker-compose.yml ps
  docker compose -f deploy/docker-compose.yml logs -f wxmc-server
  docker compose -f deploy/docker-compose.yml restart wxmc-server
  docker compose -f deploy/docker-compose.yml --profile monitoring up -d   # 监控
  bash scripts/smoke-test.sh --console ${console_domain}

${C_WARN}注意：docker compose up 未在本机验证（开发机无 Docker）${C_END}
  首次上真机请按 docs/deployment.md 的「部署验证清单」逐条打勾。
EOF
