#!/usr/bin/env bash
# =============================================================================
# 仓库密钥泄漏扫描（CI 与上线前自查用）
#
# ⚠️ 未在本机验证 docker compose up（开发机没有 Docker），验证步骤见 docs/deployment.md。
#    本脚本不依赖 Docker，但它是"零密钥入库"这条验收项（企划书 22.3）的执行体。
#
# 为什么除了 gitleaks 还要有本脚本：
#   1. gitleaks 靠熵与规则库，扫不出业务特有的泄漏形态 ——
#      比如 MySQL 初始化脚本里写死 IDENTIFIED BY、把 KEK（Base64 的 32 字节，44 字符）
#      直接贴进配置文件、或者微信 APIv3 密钥（32 位十六进制）散落在文档里；
#   2. 本脚本零依赖（只用 git + grep/正则），任何机器、任何离线环境都能跑，
#      连 CI 的第三方 action 都不需要；
#   3. 它同时检查"文件名"层面：私钥/证书文件被 git 跟踪本身就是事故（.gitignore 漏项）。
#
# 退出码：
#   0 = 未发现高危项（可以有 WARN，不影响通过）
#   1 = 发现 HIGH（CI 应失败）
#   2 = 扫描环境异常（例如不是 git 仓库）
#
# 白名单策略（关键设计）：
#   · 占位符：CHANGE_ME / LOCKED__ / __XXX__ / <placeholder> / example.com；
#   · 变量引用：${VAR} / process.env / System.getenv();
#   · 测试目录（src/test、tests/）里的命中降级为 WARN —— 单元测试必须能构造 PEM 与
#     假密钥，把它们当高危会让 CI 天天红，最后所有人都无视告警（比没有告警更糟）。
#     但降级 ≠ 静默：报告里照样列出来，逼着测试夹具写成一眼可辨的假值。
# =============================================================================
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$ROOT"

if [ ! -d .git ]; then
    printf '[secret-scan] 失败：%s 不是 git 仓库根目录，无法枚举被跟踪文件\n' "$ROOT" >&2
    exit 2
fi

REPORT="${SECRET_SCAN_REPORT:-}"
HIGH_COUNT=0
WARN_COUNT=0
OUT=$(mktemp "${TMPDIR:-/tmp}/wxmc-secret-scan.XXXXXX")
HITS=$(mktemp "${TMPDIR:-/tmp}/wxmc-secret-hits.XXXXXX")
trap 'rm -f "$OUT" "$HITS"' EXIT

emit() {
    printf '%s\n' "$1" >>"$OUT"
    printf '%s\n' "$1"
}

# 扫描范围 = `git ls-files`（被 Git 跟踪的文件）。
# 为什么不用 `grep -r .`：
#   1. 只有"进了 git"的内容才构成泄漏，node_modules/target/dist 扫了没有意义；
#   2. `grep -r .` 会一头扎进 node_modules（几万文件、分钟级耗时）；
#   3. 与 CI 语义一致（CI checkout 出来就是这批文件）。
# 参数说明：
#   -i  不区分大小写（`mysqlPassword = "..."` 这种驼峰写法也要抓）
#   -I  跳过二进制文件（jar/png 不参与文本规则）
#   --  必须加：模式以 `-----BEGIN` 开头时，不加 -- 会被 grep 当成命令行选项，
#       错误被 2>/dev/null 吞掉，规则就静默失效了（踩过，记一笔）。
scan_to_file() {
    local pattern="$1" out="$2"
    : >"$out"
    git ls-files -z 2>/dev/null \
        | xargs -0 grep -InE -i -I -- "$pattern" 2>/dev/null >"$out" \
        || true
}

is_allowlisted() {
    local line="$1"
    case "$line" in
        *CHANGE_ME*)             return 0 ;;
        *LOCKED__*)              return 0 ;;
        *example.com*)           return 0 ;;
        *'${'*)                  return 0 ;;
        *'<placeholder>'*)       return 0 ;;
        # 渲染型占位符（部署时由 apply-grants.sh 用 .env 的值替换）
        *__READONLY_PASSWORD__*) return 0 ;;
        *__BACKUP_PASSWORD__*)   return 0 ;;
        *__DB_NAME__*)           return 0 ;;
        *__APP_USER__*)          return 0 ;;
        *'openssl rand'*)        return 0 ;;
        # UI 输入框提示文本（如商户证书导入页的 placeholder）
        *placeholder=*)          return 0 ;;
    esac
    case "$line" in
        *'process.env'*)  return 0 ;;
        *'getenv('*)      return 0 ;;
        *'getProperty('*) return 0 ;;
    esac
    return 1
}

is_test_path() {
    case "$1" in
        */src/test/*) return 0 ;;
        */tests/*)    return 0 ;;
        */test/*)     return 0 ;;
    esac
    return 1
}

# 单条规则：$1=名称 $2=级别(HIGH/WARN) $3=正则 $4=说明
run_rule() {
    local name="$1" level="$2" pattern="$3" hint="$4"
    local hit eff note shown

    scan_to_file "$pattern" "$HITS"
    [ -s "$HITS" ] || return 0

    shown=0
    # 用 `< "$HITS"` 而不是管道：管道会让 while 跑在子 shell 里，计数器就白加了
    while IFS= read -r hit; do
        [ -z "$hit" ] && continue
        if is_allowlisted "$hit"; then
            continue
        fi

        eff="$level"
        note=""
        if [ "$level" = "HIGH" ] && is_test_path "$hit"; then
            eff="WARN"
            note="（测试夹具，已降级）"
        fi

        if [ "$shown" -eq 0 ]; then
            emit ""
            emit "── [$level 级规则] $name"
            emit "   说明：$hint"
            shown=1
        fi
        # 行内容可能很长，截断到 200 字符，保证报告可读
        emit "   [${eff}] ${hit:0:200}${note}"

        if [ "$eff" = "HIGH" ]; then
            HIGH_COUNT=$((HIGH_COUNT + 1))
        else
            WARN_COUNT=$((WARN_COUNT + 1))
        fi
    done <"$HITS"
}

emit "================================================================"
emit "wxmc 密钥泄漏扫描（零密钥入库验收项，企划书 22.3）"
emit "仓库：$ROOT"
emit "时间：$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
emit "范围：$(git ls-files | grep -c . || true) 个被跟踪文件"
emit "================================================================"

# ---------------------------------------------------------------------------
# 规则 1：私钥 PEM 明文（最高危）
# ---------------------------------------------------------------------------
run_rule "私钥 PEM 明文" HIGH \
    '-----BEGIN ([A-Z]+ )?PRIVATE KEY-----' \
    "私钥只能由部署机生成或由商户后台导入后信封加密入库，绝不入库/进镜像（企划书 11.3）"

# ---------------------------------------------------------------------------
# 规则 2：配置/代码里硬编码口令（16 位以上字面量）
# ---------------------------------------------------------------------------
QUOTE="[\"']"
run_rule "疑似硬编码口令" HIGH \
    "(password|passwd|pwd|secret|api[_-]?key|apikey|access[_-]?key|token)[[:space:]]*[:=][[:space:]]*${QUOTE}[A-Za-z0-9._~!@#%^*+=:?-]{16,}${QUOTE}" \
    "口令只应来自环境变量（application.yml 里的 \${WXMC_*} 写法就是范式）"

# ---------------------------------------------------------------------------
# 规则 3：MySQL 脚本里写死账号口令
# ---------------------------------------------------------------------------
run_rule "MySQL 账号口令写死" HIGH \
    "IDENTIFIED BY[[:space:]]+'[^']{8,}'" \
    "账号口令必须由 deploy/mysql/grants/apply-grants.sh 从 .env 渲染，SQL 里只允许占位符"

# ---------------------------------------------------------------------------
# 规则 4：微信支付 APIv3 密钥 / AppSecret（32 位十六进制，需与关键词同现）
# ---------------------------------------------------------------------------
run_rule "疑似微信 APIv3 密钥/AppSecret" HIGH \
    '(appsecret|app_secret|api[_-]?v3[_-]?key|apiv3|mch[_-]?key)[^A-Za-z0-9]{0,8}[0-9a-fA-F]{32}' \
    "APIv3 密钥属于 L4 密钥：只在商户后台录入，信封加密入库（企划书 11.3）"

# ---------------------------------------------------------------------------
# 规则 5：云厂商 AccessKey
# ---------------------------------------------------------------------------
run_rule "云厂商 AccessKey" HIGH \
    '(AKIA[0-9A-Z]{16}|LTAI[0-9A-Za-z]{12,}|AKID[0-9A-Za-z]{32})' \
    "对象存储/备份同步请用实例角色或独立 secrets 管理，凭据不进仓库"

# ---------------------------------------------------------------------------
# 规则 6：疑似 KEK / JWT 密钥字面量（Base64 的 32 字节 = 44 字符以 = 结尾）
# 误报率最高的规则，所以要求同行出现密钥类关键词才报。
# ---------------------------------------------------------------------------
run_rule "疑似 KEK / JWT 密钥字面量" HIGH \
    '(kek|jwt|hmac|encrypt)[_-]?(secret|key|base64)?[^A-Za-z0-9]{0,8}[A-Za-z0-9+/]{43}=' \
    "KEK/JWT 密钥只能在 deploy/.env 与运行时环境变量里，用 scripts/gen-keys.sh 生成"

# ---------------------------------------------------------------------------
# 规则 7：证书内容（WARN —— 公钥不敏感，但常与私钥同目录，提醒复核）
# ---------------------------------------------------------------------------
# 注意模式里把 I 写成 [I]：这样**规则自身的文本**不会被下一条规则命中（自己扫自己），
# 否则扫描器会稳定地报告自己第 197 行"含证书"—— 噪音会让人开始无视报告。
run_rule "证书文件内容" WARN \
    '-----BEGIN CERTIF[I]CATE-----' \
    "证书不是密钥，但请确认同目录下没有同名私钥一起入库"

# ---------------------------------------------------------------------------
# 规则 8：密钥类文件被 git 跟踪（文件名层面，.gitignore 漏项的兜底）
# ---------------------------------------------------------------------------
while IFS= read -r f; do
    [ -z "$f" ] && continue
    if [ "${KEYFILE_HEADER_SHOWN:-0}" -eq 0 ]; then
        emit ""
        emit "── [HIGH] 密钥类文件被 git 跟踪"
        emit "   说明：私钥/证书文件必须由部署机生成（.gitignore 已排除 *.pem/*.key/*.p12 等）"
        KEYFILE_HEADER_SHOWN=1
    fi
    emit "   [HIGH] $f"
    HIGH_COUNT=$((HIGH_COUNT + 1))
done <<EOF
$(git ls-files 2>/dev/null | grep -Ei '\.(pem|key|p12|pfx|jks|keystore|cer)$' || true)
EOF

# ---------------------------------------------------------------------------
# 规则 9：真实 .env 被 git 跟踪（.env.example 不算）
# ---------------------------------------------------------------------------
while IFS= read -r f; do
    [ -z "$f" ] && continue
    if [ "${ENVFILE_HEADER_SHOWN:-0}" -eq 0 ]; then
        emit ""
        emit "── [HIGH] .env 被 git 跟踪"
        emit "   说明：真实 .env 只能存在于部署机，仓库里只放 .env.example"
        ENVFILE_HEADER_SHOWN=1
    fi
    emit "   [HIGH] $f"
    HIGH_COUNT=$((HIGH_COUNT + 1))
done <<EOF
$(git ls-files 2>/dev/null | grep -E '(^|/)\.env$' || true)
EOF

# ---------------------------------------------------------------------------
# 汇总
# ---------------------------------------------------------------------------
emit ""
emit "================================================================"
emit "扫描结果：HIGH=$HIGH_COUNT  WARN=$WARN_COUNT"

if [ -n "$REPORT" ]; then
    cp "$OUT" "$REPORT"
    emit "报告已写入：$REPORT"
fi

if [ "$HIGH_COUNT" -gt 0 ]; then
    emit "结论：发现高危项，禁止发布（企划书 22.3：零密钥入库是硬性验收项）"
    emit "================================================================"
    exit 1
fi

emit "结论：通过（无高危密钥泄漏；WARN 项请人工确认）"
emit "================================================================"
exit 0
