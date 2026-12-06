# 冷热数据归档（热表瘦身）控制台 —— Docker 镜像
#
# 构建方式（必须在 deploy/ 目录执行）：
#   1) 先把应用包放进 deploy/app/：执行 deploy/build.ps1（自动 mvn package 并复制）
#   2) 再构建镜像：docker build -t archive-console:1.0.0 .
#
# 注意：deploy/app/*.jar 不随仓库入库（见仓库根 .gitignore），
#       克隆仓库后必须先执行一次 build.ps1，否则本文件的 COPY 阶段会因为找不到应用包而失败。

FROM eclipse-temurin:17-jre-jammy

LABEL org.opencontainers.image.title="archive-console" \
      org.opencontainers.image.version="1.0.0" \
      org.opencontainers.image.description="冷热数据归档（热表瘦身）管理控制台"

# 时区必须是业务数据所在时区：
# MySQL 方言按文本绑定时间参数，归档服务的会话时区与业务数据时区不一致会导致时间窗分片边界错位。
# 数据源 JDBC URL 里的 serverTimezone 也应与本值保持一致。
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    SERVER_PORT=8090 \
    ARCHIVING_STORAGE_PATH=/app/data/archive.db \
    JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8 -Xms256m -Xmx1024m"

# glibc 发行版（不用 alpine/musl）：达梦、金仓、OceanBase 的 JDBC 驱动依赖 glibc 符号。
RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends curl tzdata; \
    rm -rf /var/lib/apt/lists/*; \
    ln -snf "/usr/share/zoneinfo/$TZ" /etc/localtime; \
    echo "$TZ" > /etc/timezone

WORKDIR /app
RUN mkdir -p /app/app/lib /app/data /app/logs

# 应用包与额外驱动：
#   archive-console.jar  —— 由 deploy/build.ps1 放入（构建产物，不入库）
#   lib/*.jar            —— 额外的 JDBC 驱动（如金仓 KingbaseES，驱动不在 Maven 中央仓库）
# 启动时通过 -Dloader.path 加载 lib/ 下的驱动，驱动类即可被 DataSource 注册发现。
COPY app/ /app/app/

# 8090：控制台 HTTP（REST + SSE + 静态前端）
# actuator 健康端点 /actuator/health 已在 SecurityConfig 中 permitAll，可直接用于探活。
EXPOSE 8090

# /app/data：SQLite 元数据库 + 数据源密码密钥文件（<db>.key）
# /app/logs：应用日志
VOLUME ["/app/data", "/app/logs"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${SERVER_PORT}/actuator/health" || exit 1

# 用 PropertiesLauncher 而不是默认 JarLauncher：
# 只有 PropertiesLauncher 才会处理 -Dloader.path，从而把 /app/app/lib 下的额外驱动加载进来。
# 其余启动参数通过环境变量（ARCHIVE_ADMIN_*、ARCHIVING_*）交给 Spring 宽松绑定。
ENTRYPOINT ["java", "-Dloader.path=/app/app/lib", "-cp", "/app/app/archive-console.jar", "org.springframework.boot.loader.launch.PropertiesLauncher"]
