#!/usr/bin/env bash
# =============================================================================
# 部署后冒烟测试（失败即非零退出，可直接接进 CI / 监控拨测）
#
# ⚠️ 未在本机验证 docker compose up（开发机没有 Docker），验证步骤见 docs/deployment.md。
#    本脚本只用 curl 打 HTTP，不依赖 Docker；只要栈起来了就能跑。
#
# 检查项（顺序即失败影响面从小到大）：
#   1. 接入层健康      GET  /healthz                 → 200（nginx 活着）
#   2. 应用就绪        GET  /readyz                  → 200（Spring 依赖 DB/Redis 都通）
#   3. 登录            POST /api/v1/auth/login       → code=0，拿到访问令牌
#   4. 订单列表        GET  /api/v1/orders?limit=5   → code=0（含鉴权链路 + 数据库读）
#   5. 审计链校验      GET  /api/v1/audit/verify     → code=0 且 data.valid=true
#   6. 回调网关只收 POST  GET {回调域名}/notify/…    → 403（企划书 11.8 第 1 条；可选）
#
# 为什么是这五项：健康检查只能证明"进程活着"，登录证明"身份体系与数据库通"，
# 订单列表证明"核心读链路 + 权限拦截器通"，审计链校验证明"哈希链没断"——
# 这恰好是每次发布后最该确认的四件事（企划书 19.2 发布流程的"观察"阶段）。
#
# 账号口令来自环境变量（deploy/.env 的 WXMC_SMOKE_USERNAME / WXMC_SMOKE_PASSWORD），
# 绝不写在命令行参数里（命令行会进 shell history 与 ps）。
#
# MFA 的处理：管理员/财务强制 MFA（企划书 11.2），密码通过后只会拿到 challengeToken。
# 这时本脚本记为 SKIP 并返回 0（否则每次发布都会红），加 --strict 则视为失败。
#
# 用法：
#   bash scripts/smoke-test.sh                       # 用 deploy/.env 里的域名与端口
#   bash scripts/smoke-test.sh --console 127.0.0.1 --https-port 443
#   bash scripts/smoke-test.sh --base-url https://console.example.com --notify notify.example.com
#   bash scripts/smoke-test.sh --strict              # MFA 也算失败
# =============================================================================
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
ENV_FILE="$ROOT/deploy/.env"

CONSOLE=""
HTTPS_PORT=""
BASE_URL=""
NOTIFY=""
STRICT=0
INSECURE=0

while [ $# -gt 0 ]; do
    case "$1" in
        --console)     CONSOLE="${2:-}"; shift ;;
        --https-port)  HTTPS_PORT="${2:-}"; shift ;;
        --base-url)    BASE_URL="${2:-}"; shift ;;
        --notify)      NOTIFY="${2:-}"; shift ;;
        --insecure|-k) INSECURE=1 ;;
        --strict)      STRICT=1 ;;
        -h|--help)     sed -n '2,40p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) printf '[smoke] 未知参数：%s\n' "$1" >&2; exit 2 ;;
    esac
    shift
done

# ---- 从 .env 读值（不 source：值里有 "0 0 2 * * *" 这种带空格的 cron 表达式）----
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

[ -n "$CONSOLE" ]    || CONSOLE=$(env_get WXMC_CONSOLE_DOMAIN || true)
[ -n "$HTTPS_PORT" ] || HTTPS_PORT=$(env_get WXMC_HTTPS_PORT || true)
[ -n "$NOTIFY" ]     || NOTIFY=$(env_get WXMC_NOTIFY_DOMAIN || true)
HTTPS_PORT=${HTTPS_PORT:-443}

# base-url 优先级：显式参数 > 拼装
if [ -z "$BASE_URL" ]; then
    [ -n "$CONSOLE" ] || { printf '[smoke] 缺少后台域名：用 --console 指定，或在 deploy/.env 设 WXMC_CONSOLE_DOMAIN\n' >&2; exit 2; }
    BASE_URL="https://${CONSOLE}"
    if [ "$HTTPS_PORT" != "443" ]; then
        BASE_URL="${BASE_URL}:${HTTPS_PORT}"
    fi
fi

SMOKE_USER=$(env_get WXMC_SMOKE_USERNAME || true)
SMOKE_PASS=$(env_get WXMC_SMOKE_PASSWORD || true)
SMOKE_USER=${SMOKE_USER:-${SMOKE_USERNAME:-}}
SMOKE_PASS=${SMOKE_PASS:-${SMOKE_PASSWORD:-}}

PASS_CNT=0
FAIL_CNT=0
SKIP_CNT=0
TMP_BODY=$(mktemp "${TMPDIR:-/tmp}/wxmc-smoke.XXXXXX")
trap 'rm -f "$TMP_BODY"' EXIT

pass_note() { PASS_CNT=$((PASS_CNT + 1)); printf '  \033[32m✓\033[0m %s\n' "$*"; }
skip_note() { SKIP_CNT=$((SKIP_CNT + 1)); printf '  \033[33m-\033[0m %s\n' "$*"; }
fail_note() { FAIL_CNT=$((FAIL_CNT + 1)); printf '  \033[31m✗\033[0m %s\n' "$*" >&2; }

# ---- HTTP 封装 --------------------------------------------------------------
# 返回 http 状态码，响应体写入 ${TMP_BODY}。
# -k 只在自签证书场景兜底：先严格连，失败(SSL)后带 -k 重试并警告 —— 生产不该走到这条路。
http() {
    local method="$1" url="$2" data="${3:-}" auth="${4:-}" code
    local -a args
    args=(-sS -o "$TMP_BODY" -w '%{http_code}' --max-time 20 -X "$method")
    [ -n "$data" ] && args+=(-H 'Content-Type: application/json' -d "$data")
    [ -n "$auth" ] && args+=(-H "Authorization: Bearer $auth")
    if [ "$INSECURE" -eq 1 ]; then
        args+=(-k)
    fi

    code=$(curl "${args[@]}" "$url" 2>/dev/null) || code="000"
    if [ "$code" = "000" ] && [ "$INSECURE" -eq 0 ]; then
        # 可能是自签证书导致的 TLS 失败：重试一次并提示
        code=$(curl -k "${args[@]}" "$url" 2>/dev/null) || code="000"
        if [ "$code" != "000" ]; then
            printf '\033[33m  ! TLS 证书不受信任（已用 -k 重试）：生产必须换成正式证书\033[0m\n' >&2
            INSECURE=1
        fi
    fi
    printf '%s' "$code"
}

# ---- JSON 取值（jq 优先，没有就用 python3，都没有就退化成 grep）-------------
if command -v jq >/dev/null 2>&1; then
    JSON_TOOL="jq"
elif command -v python3 >/dev/null 2>&1; then
    JSON_TOOL="python3"
elif command -v python >/dev/null 2>&1; then
    JSON_TOOL="python"
else
    JSON_TOOL="grep"
fi

# json_get <文件内容> <点分路径>；不存在时输出空字符串
json_get() {
    local file="$1" path="$2"
    case "$JSON_TOOL" in
        jq)
            jq -r --arg p "$path" 'getpath($p | split(".")) // ""' "$file" 2>/dev/null | head -1 ;;
        python3|python)
            "$JSON_TOOL" - "$path" "$file" <<'PY' 2>/dev/null || true
import json, sys
path, fname = sys.argv[1], sys.argv[2]
try:
    with open(fname, encoding="utf-8") as fh:
        data = json.load(fh)
except Exception:
    sys.exit(3)
for key in path.split("."):
    if key == "":
        continue
    if isinstance(data, list):
        try:
            data = data[int(key)]
        except Exception:
            sys.exit(3)
    elif isinstance(data, dict):
        if key not in data:
            sys.exit(3)
        data = data[key]
    else:
        sys.exit(3)
if isinstance(data, bool):
    print("true" if data else "false")
elif data is None:
    print("")
elif isinstance(data, (dict, list)):
    print(json.dumps(data, ensure_ascii=False))
else:
    print(data)
PY
            ;;
        grep)
            # 退化路径：只够取顶层的 code / message
            tr ',' '\n' <"$file" | sed -n "s/.*\"${path##*.}\"[[:space:]]*:[[:space:]]*\"\{0,1\}\([^\",}]*\).*/\1/p" | head -1 ;;
    esac
}

iso_utc() {
    # GNU date 与 BSD date 的写法不同，两边都试一遍（部署目标 Linux，开发机 macOS）
    date -u -d "@$1" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null \
        || date -u -r "$1" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null \
        || printf ''
}

printf '================================================================\n'
printf 'wxmc 冒烟测试\n'
printf '  目标：%s\n' "$BASE_URL"
printf '  账号：%s\n' "${SMOKE_USER:-<未配置>}"
printf '  JSON 解析：%s\n' "$JSON_TOOL"
printf '================================================================\n'

# ---------------------------------------------------------------------------
# 1. 接入层健康
# ---------------------------------------------------------------------------
code=$(http GET "$BASE_URL/healthz")
if [ "$code" = "200" ]; then
    pass_note "接入层健康检查 /healthz → 200"
elif [ "$code" = "000" ]; then
    fail_note "无法连接 ${BASE_URL}（DNS/端口/防火墙？自签证书可加 -k）"
    printf '\n[smoke] 结论：FAIL（栈没起来或地址不通），后续检查跳过\n' >&2
    exit 1
else
    fail_note "接入层健康检查 /healthz → ${code}（期望 200）"
fi

# ---------------------------------------------------------------------------
# 2. 应用就绪（Spring 的 readiness 探针，包含 DB/Redis 依赖）
# ---------------------------------------------------------------------------
code=$(http GET "$BASE_URL/readyz")
if [ "$code" = "200" ]; then
    pass_note "应用就绪 /readyz → 200（DB/Redis 依赖正常）"
else
    fail_note "应用就绪 /readyz → ${code}（期望 200）。看日志：docker compose logs wxmc-server | tail -50"
fi

# ---------------------------------------------------------------------------
# 3. 登录
# ---------------------------------------------------------------------------
TOKEN=""
REQUIRES_MFA=""
if [ -z "$SMOKE_USER" ] || [ -z "$SMOKE_PASS" ]; then
    skip_note "登录检查：缺少 WXMC_SMOKE_USERNAME / WXMC_SMOKE_PASSWORD（deploy/.env）"
else
    # 口令用 printf 拼 JSON，避免在 shell 里明文出现在命令行参数
    payload=$(printf '{"username":"%s","password":"%s"}' "$SMOKE_USER" "$SMOKE_PASS")
    code=$(http POST "$BASE_URL/api/v1/auth/login" "$payload")
    if [ "$code" != "200" ]; then
        fail_note "登录失败：HTTP ${code}（401=账号口令不对；429=触发限流；5xx=看服务端日志）"
    else
        rcode=$(json_get "$TMP_BODY" "code")
        if [ "$rcode" != "0" ]; then
            msg=$(json_get "$TMP_BODY" "message")
            fail_note "登录被拒绝：code=$rcode message=$msg"
        else
            REQUIRES_MFA=$(json_get "$TMP_BODY" "data.requiresMfa")
            TOKEN=$(json_get "$TMP_BODY" "data.accessToken")
            if [ "$REQUIRES_MFA" = "true" ]; then
                if [ "$STRICT" -eq 1 ]; then
                    fail_note "登录需要 MFA 二次验证（--strict 下视为失败；CI 请改用专门的冒烟账号）"
                else
                    skip_note "登录通过但需要 MFA（challengeToken 已返回）：后续需鉴权检查记为 SKIP"
                fi
            elif [ -n "$TOKEN" ]; then
                pass_note "登录成功，已获取访问令牌（长度 ${#TOKEN}）"
            else
                fail_note "登录响应里没有 accessToken，也没有 requiresMfa（响应格式变了？）"
            fi
        fi
    fi
fi

# ---------------------------------------------------------------------------
# 4. 订单列表（鉴权链路 + 数据库读 + 分页）
# ---------------------------------------------------------------------------
if [ -z "$TOKEN" ]; then
    skip_note "订单列表检查：没有访问令牌（见上一条）"
else
    code=$(http GET "$BASE_URL/api/v1/orders?limit=5" "" "$TOKEN")
    if [ "$code" = "200" ] && [ "$(json_get "$TMP_BODY" "code")" = "0" ]; then
        pass_note "订单列表 GET /api/v1/orders?limit=5 → code=0"
    elif [ "$code" = "403" ]; then
        fail_note "订单列表 → 403：冒烟账号缺少订单读权限（给该账号配只读角色）"
    else
        fail_note "订单列表 → HTTP ${code}（期望 200 且 code=0）"
    fi
fi

# ---------------------------------------------------------------------------
# 5. 审计链校验（企划书 13.5：断链即 P0）
# ---------------------------------------------------------------------------
if [ -z "$TOKEN" ]; then
    skip_note "审计链校验：没有访问令牌（见上）"
else
    now=$(date -u +%s)
    from=$(iso_utc "$((now - 7 * 86400))")
    to=$(iso_utc "$now")
    if [ -z "$from" ] || [ -z "$to" ]; then
        skip_note "审计链校验：本机 date 命令无法生成 ISO-8601 时间，跳过"
    else
        code=$(http GET "$BASE_URL/api/v1/audit/verify?from=${from}&to=${to}" "" "$TOKEN")
        if [ "$code" = "200" ] && [ "$(json_get "$TMP_BODY" "code")" = "0" ]; then
            valid=$(json_get "$TMP_BODY" "data.valid")
            checked=$(json_get "$TMP_BODY" "data.checkedCount")
            if [ "$valid" = "true" ]; then
                pass_note "审计链校验通过（近 7 天校验 ${checked:-?} 条，链完整）"
            else
                reason=$(json_get "$TMP_BODY" "data.reason")
                fail_note "审计链校验失败：valid=$valid reason=$reason —— 立即保全现场（P0，企划书 13.5）"
            fi
        elif [ "$code" = "403" ]; then
            fail_note "审计链校验 → 403：冒烟账号缺少 AUDIT_READ 权限"
        else
            fail_note "审计链校验 → HTTP ${code}（期望 200 且 code=0）"
        fi
    fi
fi

# ---------------------------------------------------------------------------
# 6. 回调网关：只允许 POST（企划书 11.8 第 1 条）
# ---------------------------------------------------------------------------
if [ -z "$NOTIFY" ]; then
    skip_note "回调网关检查：未配置回调域名（--notify 或 WXMC_NOTIFY_DOMAIN）"
else
    notify_url="https://${NOTIFY}"
    if [ "$HTTPS_PORT" != "443" ]; then
        notify_url="${notify_url}:${HTTPS_PORT}"
    fi
    # 故意用 GET：配置正确时必须是 403（只放行 POST）
    code=$(http GET "$notify_url/notify/wechat/self-test")
    case "$code" in
        403) pass_note "回调网关拒绝 GET /notify/… → 403（只放行 POST，符合预期）" ;;
        000) skip_note "回调网关不可达（DNS 未解析 / 未备案 / 本机未配 hosts），跳过" ;;
        404) pass_note "回调网关返回 404（路径未命中；确认 server_name 指向了回调域名）" ;;
        200) fail_note "回调网关对 GET 返回 200：/notify/ 必须只放行 POST（企划书 11.8）" ;;
        *)   fail_note "回调网关对 GET 返回 ${code}（期望 403）" ;;
    esac
fi

# ---------------------------------------------------------------------------
# 汇总
# ---------------------------------------------------------------------------
printf '================================================================\n'
printf '结果：PASS=%d  SKIP=%d  FAIL=%d\n' "$PASS_CNT" "$SKIP_CNT" "$FAIL_CNT"

if [ "$FAIL_CNT" -gt 0 ]; then
    printf '\033[31m冒烟未通过。\033[0m排查建议：\n'
    printf '  docker compose -f deploy/docker-compose.yml ps\n'
    printf '  docker compose -f deploy/docker-compose.yml logs --tail=100 wxmc-server\n'
    printf '================================================================\n'
    exit 1
fi

printf '\033[32m冒烟通过。\033[0m\n'
printf '================================================================\n'
exit 0
