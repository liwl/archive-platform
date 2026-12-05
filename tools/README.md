# tools —— 验证辅助脚本

这些脚本**不属于交付运行时**，是开发期用来在真实数据库上做只读/低风险验证的工具。
全部为独立可执行文件，用 `javac` 编译后直接 `java` 运行。

> 所有针对**生产库**的脚本默认只读（`SELECT` / `SHOW`）。
> 会写库的脚本（`CleanupVerifySchemas`）只删自己创建、带 `_verify` / `_final` 后缀的验证 schema，
> 不会碰业务 schema 与业务表。

## 真机探针（需要 MySQL 驱动）

编译：

```powershell
$jar = "$env:USERPROFILE\.m2\repository\com\mysql\mysql-connector-j\9.7.0\mysql-connector-j-9.7.0.jar"
$slf = "$env:USERPROFILE\.m2\repository\org\slf4j\slf4j-api\2.0.17\slf4j-api-2.0.17.jar"
$core = "archive-core\target\archive-core-1.0.0.jar"
javac -encoding UTF-8 -cp "$jar;$slf;$core" -d tools\out tools\ProbeMySqlFix.java
```

| 脚本 | 用途 | 是否写库 |
|---|---|---|
| `ProbeMySqlFix.java` | **主验证探针**：用平台自身的 MySQL 方言在真机上跑元数据探测 → 冷表 DDL → copy → verify → delete 全流程。热表与冷表都用**会话级 TEMPORARY 表**承载，生产表只做 `SELECT`，连接关闭即销毁，服务器不残留任何对象 | 否 |
| `ProbeDialect.java` | 用方言生成 SQL 并 `EXPLAIN` 验证语法（不执行 DML） | 否 |
| `ProbeTimeCols.java` | 列出生产表的时间候选列及其实际取值范围，为「归档时间列」选型提供依据 | 否 |
| `CheckCold.java` | 检查冷端 schema 的表与行数、确认生产热表行数未被改动 | 否 |
| `ShowCreate.java` | 输出源表 `SHOW CREATE TABLE`、字符集与行格式 | 否 |
| `CleanupVerifySchemas.java` | 删除验证过程中创建的 `_verify` / `_final` 后缀 schema | 仅删自建验证对象 |
| `ProbeMysql.java` / `ProbeMysql2.java` | 早期连接形态排查脚本（多种 JDBC URL 形态、版本/时区/表清单） | 否 |
| `ProbeTimeShardDiff.java` | **按时间窗分片的校验差异定位**：对比「旧冷侧（仅批次）」与「新冷侧（批次+时间窗）」的行数差异，确认为何第二个分片起必然失败 | 否（只 SELECT） |
| `ProbeVerifySqlOnMysql.java` | **用修复后的方言在真机执行双向差集 SQL**：验证 MySQL SET_DIFF 形态在 TIME 模式下的语法与参数绑定，并对比新旧冷侧条件的差异来源 | 否（只 SELECT） |
| `ProbeArchiveScope.java` | 执行归档前评估影响面：统计水位线下的待归档行数、时间跨度、冷表已归档行数 | 否（只 SELECT） |

## SQLite 试运行辅助

| 脚本 | 用途 |
|---|---|
| `MakeBizDb.java` | 造一个 SQLite 业务库（120 行，含 99 行老数据 + 21 行新数据） |
| `CheckBizDb.java` | 检查冷热两侧行数 |

## HTTP 端到端脚本（PowerShell）

针对**已启动的控制台实例**跑完整 API 流程：建数据源 → 测试连接 → 列出源表 →
计划预览 → 建任务 → 取确认令牌 → 执行归档 → 查看分片与日志。

```powershell
# 脚本文件需带 UTF-8 BOM，否则 PowerShell 5.1 会按 ANSI 解析中文而报语法错误
powershell -NoProfile -ExecutionPolicy Bypass -File tools\SmokeMysqlHttp.ps1
```

| 脚本 | 覆盖范围 |
|---|---|
| `SmokeMysqlHttp.ps1` | 全流程 + 确认令牌拒绝 + 列表页脱敏密码测试连接 |
| `SmokeMysqlHttp3.ps1` | 全流程 + 真实搬运行数 + 分片校验结果 + varchar 时间列告警 |
| `SmokeTaskEditDelete.ps1` | **任务编辑与删除**：部分更新的 `null` 语义（改名称不误改开关）、保留期改动重算水位线、删除需确认令牌、删除后任务消失且元数据级联清理、令牌一次性、审计留痕 |
| `SmokeRollingCutoff.ps1` | **滚动水位线**：保留期透传到计划预览、第一次执行搬老数据、第二次执行幂等、改保留期后水位线重算、显式水位线被拒、第三次执行搬「刚好变老」的数据、日志出现「水位线推进」 |

辅助工具：

| 工具 | 用途 |
|---|---|
| `MakeRollingBizDb.java` | 造分三档新旧（200/45/5 天）的业务库，用于滚动水位线验证 |
| `CountRows.java` | 只读统计 SQLite 表行数（`java -cp <sqlite-jdbc>;tools\out CountRows <db> <table>`），用于独立核对热/冷两侧行数，不经 HTTP 自证 |
| `ProbeMeta.java` | 只读查看本地元数据库的任务状态、保留期、水位线、分片状态分布 |
| `ProbeRollingGain.java` | 只读统计真机上「旧水位线 ~ 新水位线」之间新增多少行（**这一轮新变老的数据量**），密码走环境变量 `ARCHIVE_PROBE_PWD` |
| `ProbeTimeDistribution.java` | 只读统计真机热/冷表按月分布与冷表批次分布 |
| `ProbeDailyHistogram.java` | 只读统计真机热表按天分布，用于预估水位线每天前移会多归档多少行 |

> 注意：`powershell` 中函数名 `H` 会与 `Get-History` 别名冲突，
> 脚本里统一用 `Get-AuthH`。

> **PowerShell 变量名的坑**：变量名可以包含 `?`，所以 `"$id?token=x"` 会被解析成
> 变量 `$id?token`（永远为空），而不是 `$id` 后面接字面量 `?token=x`。
> 带查询串的 URL 一律写成 `"$($id)?token=x"`。
> 同理 `Where-Object` 结果只有一条时，`.Count` 在 PowerShell 5.1 上为 `$null`，
> 计数要用 `@(...).Count`。

`SmokeTaskEditDelete.ps1` 的运行前提是控制台已启动：

```powershell
java -jar archive-console\target\archive-console-1.0.0.jar `
  --server.port=8155 --server.address=127.0.0.1 `
  --archiving.storage.path=./data/editdel.db --archiving.scheduler.enabled=false
```

脚本本身会自建数据源与任务、跑完 26 项断言后清理数据源，不依赖任何真实业务库。

`SmokeRollingCutoff.ps1` 用同样的前提（端口 8155），会自建 SQLite 业务库
（`tools\out\rolling.db`），跑完 24 项断言后清理任务与数据源。
它需要 `tools\out\CountRows.class` 与 `MakeRollingBizDb.class`：

```powershell
$sqliteJar = "$env:USERPROFILE\.m2\repository\org\xerial\sqlite-jdbc\3.54.1.0\sqlite-jdbc-3.54.1.0.jar"
javac -encoding UTF-8 -cp $sqliteJar -d tools\out tools\CountRows.java tools\MakeRollingBizDb.java
```
