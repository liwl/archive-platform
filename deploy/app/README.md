# deploy/app —— 应用包与额外驱动放置目录

## archive-console.jar

归档控制台的可执行应用包（Spring Boot fat jar）。**本文件不随仓库入库**（根目录 `.gitignore` 已忽略 `*.jar`）。

生成方式（开发机执行）：

```powershell
.\deploy\build.ps1
```

该脚本会执行 `mvn clean package`，再把 `archive-console\target\archive-console-1.0.0.jar`
复制为 `deploy\app\archive-console.jar`。Dockerfile 以固定文件名 `archive-console.jar` 引用它，
因此**不要改这个名字**。

若在其它机器上构建（离线环境常见），直接把这个 jar 拷到本目录即可：

```powershell
Copy-Item ..\archive-console\target\archive-console-1.0.0.jar .\app\archive-console.jar
```

## lib/ —— 额外 JDBC 驱动

fat jar 内已内置 MySQL、PostgreSQL、达梦 DM、OceanBase、SQLite 的驱动。

**金仓 KingbaseES 的驱动不在 Maven 中央仓库**，需要手工把 `kingbase*.jar` 放进本目录。
镜像启动时通过 `-Dloader.path=/app/app/lib` 加载这里的驱动（见 Dockerfile），驱动类被加载后
即可被数据源连接自动发现。

放入驱动后需重启容器：

```powershell
docker compose restart
```

`.gitkeep` 与本说明文件会随仓库入库，驱动 jar 本身不入库。
