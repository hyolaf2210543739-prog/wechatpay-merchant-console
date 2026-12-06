#!/usr/bin/env bash
# =============================================================================
# 生成部署所需的密钥/口令建议值（只打印到终端，绝不写文件）
#
# ⚠️ 本脚本本身不涉及 Docker；但"用生成值填好 deploy/.env 再 docker compose up"
#    这条路**未在本机验证**（开发机没有 Docker）。验证步骤见 docs/deployment.md。
#
# 为什么坚持"只打印、不写文件"：
#   1. 脚本自动写 .env 会把密钥落到磁盘的历史版本里（编辑器备份、Time Machine、
#      shell 历史、CI 缓存都可能带走一份），而密钥泄漏是不可撤销事故；
#   2. 打印到终端是"人看一眼、手动贴一次"，并且可以在没有磁盘痕迹的环境里生成；
#   3. 生成后立刻 `chmod 600 deploy/.env`，并只把 WXMC_BACKUP_KEY 另外抄到离线密码库。
#
# 用法：
#   bash scripts/gen-keys.sh            # 打印全部建议值 + 对应命令
#   bash scripts/gen-keys.sh --check    # 只检查本机是否有生成工具（openssl 版本等）
#
# 注意：本脚本生成的口令字符集刻意限定在 A-Za-z0-9 与少量安全符号内
#       （不含 $ ` " ' \ | & / 空格），原因见 deploy/.env.example「三条铁律」第 2 条：
#       这些值要经过 docker-compose 变量插值与 MySQL 权限脚本的 sed 渲染。
# =============================================================================
set -euo pipefail

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

# ---- 依赖检查 ---------------------------------------------------------------
if ! command -v openssl >/dev/null 2>&1; then
    printf '[gen-keys] 失败：找不到 openssl。macOS/Linux 自带；Windows 请用 WSL 或 Git Bash。\n' >&2
    exit 1
fi

if [ "${1:-}" = "--check" ]; then
    printf '[gen-keys] openssl 版本：%s\n' "$(openssl version)"
    printf '[gen-keys] 环境就绪，可执行 `bash scripts/gen-keys.sh` 生成密钥建议值。\n'
    exit 0
fi

# ---- 生成器 ----------------------------------------------------------------
# JWT：48 字节熵（application.yml 注释给出的推荐值），Base64 后约 64 字符
gen_jwt() { openssl rand -base64 48 | tr -d '\n'; }

# KEK：32 字节 = AES-256 的密钥长度，Base64 编码后 44 字符
gen_kek() { openssl rand -base64 32 | tr -d '\n'; }

# 口令：24 字节熵 → Base64 → 去掉 / + =（这三个在 shell/SQL/sed 里都是麻烦字符）
gen_pass() {
    openssl rand -base64 24 | tr -d '/+=' | cut -c1-24
}

# 十六进制随机（备用：某些系统要求"必须有大小写+数字+符号"的复杂度策略时可换成它）
gen_hex() { openssl rand -hex 24; }

cat <<'BANNER'
===============================================================================
wxmc 部署密钥建议值（仅为终端输出，未写入任何文件）
------------------------------------------------------------------------------
使用方式：
  1. 复制下面的值到 deploy/.env（替换所有 CHANGE_ME_* 占位符）
  2. chmod 600 deploy/.env
  3. WXMC_BACKUP_KEY 另外抄一份到**离线**密码库（丢了等于所有备份报废）
  4. bash scripts/deploy.sh
安全提醒：不要把这些值贴到聊天工具、Issue、CI 日志里。
===============================================================================
BANNER

printf '\n# ---- 必填：应用安全 ----\n'
printf 'WXMC_JWT_SECRET=%s\n'          "$(gen_jwt)"
printf 'WXMC_KEK_BASE64=%s\n'          "$(gen_kek)"
printf 'WXMC_ADMIN_INITIAL_PASSWORD=%s\n' "$(gen_pass)"

printf '\n# ---- 必填：数据库 / 缓存凭据 ----\n'
printf 'MYSQL_ROOT_PASSWORD=%s\n'         "$(gen_pass)"
printf 'WXMC_DB_PASSWORD=%s\n'            "$(gen_pass)"
printf 'WXMC_DB_READONLY_PASSWORD=%s\n'   "$(gen_pass)"
printf 'WXMC_DB_BACKUP_PASSWORD=%s\n'     "$(gen_pass)"
printf 'WXMC_REDIS_PASSWORD=%s\n'         "$(gen_pass)"

printf '\n# ---- 必填：备份加密口令（AES-256，务必离线另存）----\n'
printf 'WXMC_BACKUP_KEY=%s\n' "$(gen_kek)"

printf '\n# ---- 条件必填：启用 monitoring profile 时 ----\n'
printf 'WXMC_GRAFANA_ADMIN_PASSWORD=%s\n' "$(gen_pass)"

printf '\n# ---- 冒烟测试账号口令（首次部署可先用 admin 的初始口令）----\n'
printf 'WXMC_SMOKE_PASSWORD=<与 WXMC_ADMIN_INITIAL_PASSWORD 相同，或你自建的 smoke 账号口令>\n'

cat <<'FOOTER'

------------------------------------------------------------------------------
等价的原始命令（不信任本脚本时可直接手敲，效果一致）：
  openssl rand -base64 48                          # JWT secret
  openssl rand -base64 32                          # KEK（32 字节，AES-256）
  openssl rand -base64 24 | tr -d '/+=' | cut -c1-24   # 各类口令
  openssl rand -base64 32 | tr -d '/+='            # 备份加密口令
------------------------------------------------------------------------------
自检：KEK 必须是"Base64 的 32 字节"，可用下面命令确认（应输出 32）：
  printf '%s' '<你的 KEK>' | openssl base64 -d -A | wc -c
------------------------------------------------------------------------------
FOOTER
