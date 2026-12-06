# Docker 部署包

冷热数据归档（热表瘦身）控制台的容器化部署物料。

```
deploy/
├── Dockerfile              镜像定义
├── docker-compose.yml      单服务编排（端口、环境变量、数据卷、探活）
├── .env.example            环境变量模板（复制为 .env 后填写；.env 不入库）
├── build.ps1               开发机侧：mvn package → 复制应用包到 app/ → 可选 docker build
├── app/
│   ├── README.md           应用包与额外驱动的放置说明
│   ├── archive-console.jar 应用包（构建产物，不入库）
│   └── lib/                额外 JDBC 驱动（如金仓 KingbaseES），不入库
├── data/                   SQLite 元数据库与密码密钥文件的宿主机挂载点
└── logs/                   应用日志的宿主机挂载点
```

## 1. 环境准备

| 项 | 要求 |
|---|---|
| 目标机 | Linux / Windows Server 均可；需 Docker 20.10+ 与 Docker Compose v2（`docker compose version`） |
| 基础镜像 | `eclipse-temurin:17-jre-jammy`（glibc 发行版，达梦/金仓/OceanBase 驱动依赖 glibc 符号） |
| 内存 | 建议 ≥ 1 GB；`-Xmx1024m` 为默认值，可按数据量调整 |
| 时区 | 容器 `TZ` 必须与业务数据时区一致 |

离线环境：在有网机器上 `docker pull eclipse-temurin:17-jre-jammy` 后
`docker save -o temurin17-jre.tar eclipse-temurin:17-jre-jammy`，拷到目标机
`docker load -i temurin17-jre.tar`。镜像本身也要 `docker save` 导出再导入。

## 2. 构建

### 2.1 生成应用包（开发机）

```powershell
.\deploy\build.ps1
```

脚本会执行 `mvn clean package`（含全部单元测试），再把
`archive-console\target\archive-console-1.0.0.jar` 复制为 `deploy\app\archive-console.jar`。

- 跳过测试：`.\deploy\build.ps1 -SkipTests`
- 已有 jar 只做复制：`.\deploy\build.ps1 -SkipMaven`
- 连同镜像一起构建：`.\deploy\build.ps1 -Docker`

> `mvn clean` 会删除 `target/`。若 IntelliJ 里正在运行 archive-console，Windows 下 jar 被占用会导致
> 构建失败，先停掉该运行实例。

Maven 路径解析顺序：`$env:M2_HOME\bin\mvn.cmd` → `PATH` 中的 `mvn.cmd` → `-MavenPath` 参数。

### 2.2 构建镜像

```powershell
cd deploy
docker build -t archive-console:1.0.0 .
```

镜像构建上下文是 `deploy/` 目录（`Dockerfile` 中的 `COPY app/ /app/app/` 依赖此上下文）。

### 2.3 导出/导入镜像（跨机部署）

```powershell
docker save -o archive-console-1.0.0.tar archive-console:1.0.0
# 目标机
docker load -i archive-console-1.0.0.tar
```

## 3. 环境变量

复制模板并按环境填写：

```powershell
cd deploy
Copy-Item .env.example .env
```

`docker-compose.yml` 中对 **管理口令** 与 **数据源密码密钥** 用了 `${VAR:?提示}` 语法：
未设置时 `docker compose` 直接报错退出，不会带着空口令启动。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `ARCHIVE_HOST_PORT` | `8090` | 宿主机映射端口（容器内固定 8090） |
| `TZ` | `Asia/Shanghai` | 容器时区，须与业务数据时区一致 |
| `ARCHIVE_ADMIN_USER` | `admin` | 控制台登录账号 |
| `ARCHIVE_ADMIN_PASSWORD` | **必填** | 控制台登录口令；默认值 `admin123` 在本 public 仓库公开可见，必须改掉 |
| `ARCHIVING_STORAGE_SECRETKEY` | **必填** | 数据源密码加密密钥，Base64 的 32 字节随机值；录入数据源密码后不可更换 |
| `ARCHIVING_SCHEDULER_ENABLED` | `true` | 调度器开关；关掉后只能手工触发任务 |
| `ARCHIVING_SCHEDULER_SCANINTERVALMS` | `30000` | 调度扫描间隔（毫秒） |
| `ARCHIVING_SCHEDULER_CHUNKSTALEMS` | `300000` | 分片僵死阈值（毫秒），超过视为僵死分片 |
| `ARCHIVING_CONSOLE_ENABLED` | `true` | 控制台开关 |
| `ARCHIVING_CONSOLE_LOGRETENTIONDAYS` | `30` | 日志保留天数 |
| `ARCHIVING_CONSOLE_MAXROWSPERPAGE` | `200` | 单页最大条数 |
| `ARCHIVING_CONSOLE_CONFIRMTOKENTTTLSECONDS` | `300` | 危险操作确认令牌有效期（秒） |
| `ARCHIVING_SECURITY_ENABLED` | `true` | 鉴权开关；控制台具备触发生产数据 `DELETE` 的能力，不建议关闭 |
| `JAVA_TOOL_OPTIONS` | `-Dfile.encoding=UTF-8 -Xms256m -Xmx1024m` | JVM 参数 |

变量名与 `application.yml` 的属性是**宽松绑定**关系：

- `archiving.storage.secret-key` → `ARCHIVING_STORAGE_SECRETKEY`
- `archiving.scheduler.scan-interval-ms` → `ARCHIVING_SCHEDULER_SCANINTERVALMS`
- `archiving.console.confirm-token-ttl-seconds` → `ARCHIVING_CONSOLE_CONFIRMTOKENTTTLSECONDS`

> 命名规则：**去掉连字符、全大写、点分前缀保留**。写成 `ARCHIVE_SECRET_KEY` 会被解析成
> `archive.secret.key`，与本服务无关，表现为「密钥永远没生效、每次启动随机生成」。

密钥生成：

```bash
openssl rand -base64 32
```

```powershell
[Convert]::ToBase64String((1..32 | ForEach-Object { Get-Random -Minimum 0 -Maximum 256 }))
```

## 4. 启动

```powershell
cd deploy
docker compose up -d
docker compose ps
docker compose logs -f archive-console
```

访问 `http://<目标机IP>:8090`，用 `.env` 中的 `ARCHIVE_ADMIN_USER / ARCHIVE_ADMIN_PASSWORD` 登录。

停止与更新：

```powershell
docker compose stop
docker compose down          # 保留 ./data 与 ./logs（宿主机目录）
docker compose up -d --force-recreate
```

## 5. 数据卷

| 宿主机路径 | 容器路径 | 内容 | 丢失后果 |
|---|---|---|---|
| `deploy/data/` | `/app/data` | SQLite 元数据库 `archive.db` + 密码密钥文件 `archive.db.key` | 任务配置、数据源配置、审计与运行日志全部丢失 |
| `deploy/logs/` | `/app/logs` | `archive-console.log` | 仅日志丢失，不影响业务 |
| `deploy/app/lib/` | `/app/app/lib`（只读） | 额外 JDBC 驱动 | 金仓等缺少驱动的库无法连接 |

`archive.db.key` 与 `archive.db` **同等敏感**：拿到 key 就能解密所有数据源口令。
两者都在 `deploy/data/` 下，随宿主机目录一起备份，但**不要放进任何公开仓库或共享盘**。

## 6. 目标库连接

- 容器使用默认 bridge 网络，可主动访问内网里的达梦/金仓/OceanBase/MySQL/PG。
- 目标库就在宿主机上时，改用 `network_mode: host`，或在 compose 中加
  `extra_hosts: ["host.docker.internal:host-gateway"]`。
- 镜像默认以 root 运行（`Dockerfile` 未设 `USER`），这样 bind mount 的 `./data` 一定能写。
  若要改成非 root：在 compose 里加 `user: "1000:1000"`，并把宿主机 `deploy/data`、`deploy/logs`
  的属主改成对应 uid，否则 SQLite 建不了文件。
- 数据源的 JDBC URL 在控制台界面里填写，连接测试与归档执行都在容器内发起，
  URL 里的主机名必须是**容器内可达**的地址。
- MySQL 方言按文本绑定时间参数，容器 `TZ` 与数据源 URL 的 `serverTimezone` 必须一致。

## 7. 金仓 KingbaseES 驱动

金仓驱动不在 Maven 中央仓库，fat jar 内没有。手工放入驱动：

```powershell
Copy-Item 'C:\path\to\kingbase8*.jar' .\app\lib\
docker compose restart
```

镜像用 `PropertiesLauncher` 启动（`-Dloader.path=/app/app/lib`），这是唯一能加载
`app/lib` 下额外 jar 的启动方式；换成默认的 `JarLauncher` 会找不到驱动。

## 8. 常见问题

| 现象 | 原因与处理 |
|---|---|
| `docker compose` 报 `ARCHIVE_ADMIN_PASSWORD` 未设置 | `.env` 没建或没填这两个必填项，`${VAR:?}` 直接拦截 |
| 容器起来但 `/actuator/health` 401 | 健康端点已在 `SecurityConfig` 中 `permitAll`；若被改过则检查 `ARCHIVING_SECURITY_ENABLED` |
| 启动报「解密数据源密码失败」 | `ARCHIVING_STORAGE_SECRETKEY` 与录入时不一致，换回原值或重新录入数据源密码 |
| 归档执行后冷热行数对不上 | 优先查容器 `TZ` 与数据源 URL `serverTimezone` 是否一致，再查日志中的「水位线推进」记录 |
| `no such file or directory: /app/app/archive-console.jar` | 没执行 `deploy\build.ps1`，或 jar 名字被改成了别的（Dockerfile 依赖固定名 `archive-console.jar`） |
| 金仓连接报「找不到驱动」 | `app/lib` 里没有驱动 jar，或镜像启动方式被改成了 `JarLauncher` |
