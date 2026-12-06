# =============================================================================
# 微信支付多商户管理后台 · 前端 + 接入层镜像（多阶段构建）
#
# ⚠️ 未在本机验证 docker build（开发机没有 Docker）。验证步骤见 docs/deployment.md：
#      docker build -f web/Dockerfile -t wxmc-web:0.1.0 .                # 构建上下文=仓库根
#      docker inspect --format '{{.Config.User}}' wxmc-web:0.1.0         # 应为 10001:10001
#      docker run --rm -p 8443:8443 -v $PWD/deploy/nginx.conf:/etc/nginx/templates/wxmc.conf.template:ro \
#        -v $PWD/deploy/certs:/etc/nginx/certs:ro --read-only \
#        -e WXMC_CONSOLE_DOMAIN=localhost -e WXMC_NOTIFY_DOMAIN=notify.localhost \
#        --tmpfs /etc/nginx/conf.d:mode=1777 --tmpfs /var/cache/nginx --tmpfs /run --tmpfs /tmp \
#        wxmc-web:0.1.0
#
# 构建上下文必须是**仓库根目录**（deploy/docker-compose.yml 里 context: ..），
# 因为要从 web/ 取源码、从 web/pnpm-lock.yaml 取锁文件。
#
# 关键取舍：
#   1. 用 pnpm + frozen-lockfile：与 CI（.github/workflows/ci.yml 用 pnpm 10）完全一致，
#      锁文件不一致时构建直接失败，避免"本地能跑、线上装出别的版本"。
#   2. 构建期做类型检查（pnpm build = vue-tsc --noEmit && vite build）：类型错误不进镜像。
#   3. 最终镜像里没有 node、没有源码、没有 sourcemap，只有静态产物 + nginx。
#   4. 静态资源在镜像内预压缩成 .gz，运行时由 nginx 的 gzip_static 直接发（省 CPU）。
#   5. 非 root（UID 10001）+ 只读根文件系统：可写目录全部在 compose 里用 tmpfs 提供
#      （/etc/nginx/conf.d 供 envsubst 落盘、/var/cache/nginx、/run、/tmp）。
#      —— 注意：本镜像刻意**不**内置 nginx.conf，配置以
#      deploy/nginx.conf 只读挂载进 /etc/nginx/templates/ 的方式注入，
#      这样"改配置不用重新构建镜像"，也避免配置里出现两份真相。
# =============================================================================

# ---------------------------------------------------------------------------
# 阶段 1：构建前端（Node 20 + pnpm 10）
# ---------------------------------------------------------------------------
FROM node:20.19.0-alpine3.20 AS build

# 版本跟 package.json 的 engines（node >= 20.19.0）与 CI 的 pnpm 10 对齐
ARG PNPM_VERSION=10.18.3

ENV COREPACK_ENABLE_DOWNLOAD_PROMPT=0 \
    CI=true

RUN corepack enable && corepack prepare "pnpm@${PNPM_VERSION}" --activate

WORKDIR /build

# 先装依赖：锁文件不变时这一层永远命中缓存
COPY web/package.json web/pnpm-lock.yaml web/pnpm-workspace.yaml /build/
RUN --mount=type=cache,target=/root/.local/share/pnpm/store \
    pnpm install --frozen-lockfile

# 再拷源码并构建
COPY web/ /build/
RUN pnpm build

# 产物体检：入口文件必须存在，否则在这里失败（而不是启动后 404）
RUN set -eux; \
    test -f /build/dist/index.html; \
    test -d /build/dist/assets; \
    du -sh /build/dist

# ---------------------------------------------------------------------------
# 阶段 2：运行（nginx，只放静态产物）
# ---------------------------------------------------------------------------
FROM nginx:1.27.3-alpine AS runtime

LABEL org.opencontainers.image.title="wxmc-web" \
      org.opencontainers.image.description="微信支付多商户管理后台 · 前端静态资源 + Nginx 接入层" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.vendor="wxmc" \
      org.opencontainers.image.base.name="nginx:1.27.3-alpine"

ARG APP_UID=10001
ARG APP_GID=10001

# 非 root 用户 + 预建目录。
# 为什么不直接用镜像自带的 nginx 用户（101）：全栈统一 UID 便于在宿主机上做
# 目录授权、也让"哪张卷属于谁"一目了然。
RUN set -eux; \
    addgroup -g "${APP_GID}" -S wxmc; \
    adduser -S -u "${APP_UID}" -G wxmc -h /var/lib/nginx -s /sbin/nologin wxmc; \
    mkdir -p /var/cache/nginx /var/www/certbot /etc/nginx/certs /etc/nginx/templates; \
    chown -R "${APP_UID}:${APP_GID}" /var/cache/nginx /var/www/certbot; \
    # 镜像自带的 default.conf 会在 80 端口抢走 default_server，
    # 且我们没有把它纳入配置管理 —— 删掉，所有 server 块统一来自 deploy/nginx.conf
    rm -f /etc/nginx/conf.d/default.conf

# 静态产物（带内容哈希的 assets + index.html）
COPY --from=build --chown=${APP_UID}:${APP_GID} /build/dist/ /usr/share/nginx/html/

# 预压缩：gzip -9 生成 .gz 副本，配合 nginx.conf 里的 gzip_static on，
# 运行时零压缩开销（4C 小机器上，省下的 CPU 直接变成接口延迟）。
# 只压文本类资源；图片（png/jpg/webp）本身就是压缩格式，再压是浪费。
RUN set -eux; \
    cd /usr/share/nginx/html; \
    find . -type f \( -name '*.js' -o -name '*.css' -o -name '*.html' \
        -o -name '*.json' -o -name '*.svg' -o -name '*.woff2' -o -name '*.txt' \) \
        -exec gzip -9 -k {} \; ; \
    ls -1 assets | head -5

ENV TZ=UTC

# 容器内监听高位端口（8080/8443）：非 root 进程不能 bind <1024，
# 由 compose 做 80→8080、443→8443 的端口映射，这样就不需要 CAP_NET_BIND_SERVICE。
EXPOSE 8080 8443

# 健康检查打的是 nginx 自己的 /healthz（不依赖后端，后端挂了 nginx 仍然是健康的，
# 这样"接入层活着但后端挂了"能被区分出来 —— 对排障很重要）
HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/healthz || exit 1

# SIGQUIT = nginx 的优雅退出（处理完存量连接再退出）
STOPSIGNAL SIGQUIT

USER ${APP_UID}:${APP_GID}

# 保持官方镜像的入口脚本（它会执行 envsubst 渲染 /etc/nginx/templates/*.template）。
# 只读根文件系统下 /etc/nginx/conf.d 必须挂 tmpfs，否则渲染写不进去 —— 见 compose。
CMD ["nginx", "-g", "daemon off;"]
