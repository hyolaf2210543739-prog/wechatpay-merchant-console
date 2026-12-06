# =============================================================================
# 微信支付多商户管理后台 · 服务端镜像（多阶段构建）
#
# ⚠️ 未在本机验证 docker build（开发机没有 Docker）。验证步骤见 docs/deployment.md：
#      docker build -f server/Dockerfile -t wxmc-server:0.1.0 .          # 构建上下文=仓库根
#      docker run --rm wxmc-server:0.1.0 java -version
#      docker inspect --format '{{.Config.User}}' wxmc-server:0.1.0      # 应为 10001:10001
#      docker scout quickview wxmc-server:0.1.0 / trivy image …          # 镜像扫描
#
# 构建上下文必须是**仓库根目录**（deploy/docker-compose.yml 里 context: ..）。
# 原因：这是 Maven 多模块工程，要一次拿到父 pom + 六个子模块；只复制 pay-bootstrap
# 目录会缺少兄弟模块依赖。
#
# 安全设计（企划书 11.11 供应链安全）：
#   1. 多阶段：构建阶段的 Maven/JDK/源码不进最终镜像（最终镜像只有 JRE + 一个 fat jar）；
#   2. 最终镜像不含编译器、不含 git、不含 shell 工具链，减少可被利用的二进制；
#   3. 非 root：UID/GID 10001，只读根文件系统友好；
#   4. 需要可写的只有两处（下面 VOLUME 说明）：
#        /app/logs  —— 应用日志（WXMC_LOG_FILE）
#        /app/data  —— 微信对账单/凭证落盘（WXMC_BILL_DIR）
#      另外 JVM 需要 /tmp（hsperfdata、临时文件），compose 里用 tmpfs 提供。
#      为什么不用 VOLUME 指令：VOLUME 会在 compose 未显式挂载时生成匿名卷，
#      升级换镜像后变成一堆孤儿卷，反而增加磁盘与备份的盲区。可写目录在
#      deploy/docker-compose.yml 里以命名卷 wxmc-logs / wxmc-bills 显式声明。
#   5. 时区固定 UTC（与 DB、日志、审计时间戳一致，展示层再转 Asia/Shanghai）。
#
# 可复现性：镜像 tag 固定到具体补丁版本（不用 latest / 不用 -jre 浮动 tag）。
# 建议在 release 流水线里再加 digest 固定 + CycloneDX SBOM（企划书 11.11）。
# =============================================================================

# ---------------------------------------------------------------------------
# 阶段 1：构建（Maven + JDK 17）
# ---------------------------------------------------------------------------
FROM maven:3.9.9-eclipse-temurin-17 AS build

WORKDIR /build

# 先只拷 pom，把依赖解析层单独缓存起来：
# 源码改动不会让 maven 重新下载依赖（BuildKit 的 cache mount 也会兜底）。
COPY server/pom.xml /build/server/pom.xml
COPY server/pay-domain/pom.xml /build/server/pay-domain/pom.xml
COPY server/pay-application/pom.xml /build/server/pay-application/pom.xml
COPY server/pay-adapter-persistence/pom.xml /build/server/pay-adapter-persistence/pom.xml
COPY server/pay-adapter-wechat/pom.xml /build/server/pay-adapter-wechat/pom.xml
COPY server/pay-adapter-web/pom.xml /build/server/pay-adapter-web/pom.xml
COPY server/pay-bootstrap/pom.xml /build/server/pay-bootstrap/pom.xml

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -f /build/server/pom.xml -DskipTests -Djacoco.skip=true \
        dependency:go-offline || true

COPY server/ /build/server/

# 说明：
#   -DskipTests        测试在 CI 里跑（CI 有 surefire/jacoco 报告与门禁），镜像构建不重复跑；
#   -Djacoco.skip=true 避免在打包时生成覆盖率探针（对运行期无影响，但会拖慢构建）；
#   -Dmaven.test.skip=true 连测试编译也跳过，进一步缩短构建时间。
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -f /build/server/pom.xml \
        -Dmaven.test.skip=true -Djacoco.skip=true -Dcheckstyle.skip=true \
        package

# 产物体检：fat jar 必须存在，否则让构建在这里失败而不是运行期才炸
RUN set -eux; \
    JAR=/build/server/pay-bootstrap/target/wxmc-server.jar; \
    test -f "$JAR"; \
    ls -lh "$JAR"; \
    # 结构校验：Spring Boot 3 fat jar 的 BOOT-INF 布局（用 JDK 自带的 jar 命令，
    # 不依赖 unzip —— maven 基础镜像里未必装了它）
    jar tf "$JAR" | grep -q 'BOOT-INF/classes/application.yml'

# ---------------------------------------------------------------------------
# 阶段 2：运行（JRE 17 only）
# ---------------------------------------------------------------------------
FROM eclipse-temurin:17.0.13_11-jre-alpine AS runtime

# OCI 元数据：便于镜像仓库展示与合规审计
LABEL org.opencontainers.image.title="wxmc-server" \
      org.opencontainers.image.description="微信支付多商户管理后台 · 服务端（Spring Boot 3 / Java 17）" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.vendor="wxmc" \
      org.opencontainers.image.base.name="eclipse-temurin:17.0.13_11-jre-alpine"

# 非 root 用户：固定 UID/GID 10001（与 deploy/docker-compose.yml 的 user: 10001:10001 对齐，
# 固定数值而不是用户名，才能在 docker run --user 与 K8s runAsUser 下行为一致）
ARG APP_UID=10001
ARG APP_GID=10001
RUN set -eux; \
    addgroup -g "${APP_GID}" -S wxmc; \
    adduser -S -u "${APP_UID}" -G wxmc -h /app -s /sbin/nologin wxmc; \
    mkdir -p /app/logs /app/data/bills; \
    chown -R "${APP_UID}:${APP_GID}" /app

WORKDIR /app

# 只拷一个 fat jar：源码、pom、构建工具全部留在上一阶段
COPY --from=build --chown=${APP_UID}:${APP_GID} /build/server/pay-bootstrap/target/wxmc-server.jar /app/app.jar

# 时区：容器与 JVM 都固定 UTC（企划书 7.1：全库 DATETIME(3) 以 UTC 存储）
ENV TZ=UTC \
    LANG=C.UTF-8

# JVM 容器感知参数（单独一条 ENV，避免把注释掺进多行指令里 —— Dockerfile 的续行里
# 夹注释在不同 BuildKit 版本上行为不一致，踩过一次就不想再踩）
#   MaxRAMPercentage=70   堆占容器内存上限的 70%（其余留给元空间/线程栈/直接内存/页缓存）
#   InitialRAMPercentage   避免启动期反复扩堆
#   UseG1GC + MaxGCPauseMillis=200  2.5G 堆下停顿可预测，匹配企划书 12.1 的 P99 目标
#   ExitOnOutOfMemoryError OOM 后交给编排重启，比半死不活地继续处理支付请求安全得多
#   HeapDumpOnOutOfMemoryError/HeapDumpPath 转储写到可写卷（含敏感数据，别外传）
#   NativeMemoryTracking=summary 便于排查"堆没满但容器被 OOMKilled"
#   file.encoding / user.timezone 显式固定，避免基础镜像差异
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70.0 -XX:InitialRAMPercentage=40.0 -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/logs/heapdump.hprof -XX:NativeMemoryTracking=summary -Djava.security.egd=file:/dev/urandom -Duser.timezone=UTC -Dfile.encoding=UTF-8 -Djava.io.tmpdir=/tmp"

EXPOSE 8080

# 健康检查：用 Spring Boot Actuator 的 readiness 探针（含 DB/Redis 依赖状态）。
# 用 busybox wget（alpine 自带），刻意不装 curl：少一个可被滥用的二进制。
# compose 里还有一份同样的 healthcheck —— 保留镜像内的一份，是为了 docker run / K8s 场景。
HEALTHCHECK --interval=15s --timeout=5s --start-period=120s --retries=10 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/actuator/health/readiness || exit 1

# 用 sh -c 是为了让 JAVA_OPTS 里的多参数被正确拆分；exec 保证 java 成为 PID 1，
# 从而能正确接收 SIGTERM（配合 spring.lifecycle.timeout-per-shutdown-phase=30s 优雅停机）。
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar \"$@\"", "--"]
