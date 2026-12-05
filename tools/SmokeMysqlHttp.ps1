$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:8177"
$user = "admin"; $pass = "admin123"

# 真机库凭据一律从环境变量读取，源码里不保留明文口令。
#   $env:ARCHIVE_PROBE_HOST = "<主机>"
#   $env:ARCHIVE_PROBE_USER = "<账号>"
#   $env:ARCHIVE_PROBE_PWD  = "<口令>"
#   $env:ARCHIVE_PROBE_DB   = "<库名>"
if ([string]::IsNullOrWhiteSpace($env:ARCHIVE_PROBE_PWD)) {
    Write-Host "缺少环境变量 ARCHIVE_PROBE_PWD（真机库口令）" -ForegroundColor Red
    exit 1
}
$probeDb = if ($env:ARCHIVE_PROBE_DB) { $env:ARCHIVE_PROBE_DB } else { "itmsv2alarmforward" }
$probeUrl = "jdbc:mysql://$($env:ARCHIVE_PROBE_HOST):3306/$probeDb`?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false"

function Login {
    $pair = "$user`:$pass"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))
    $h = @{ Authorization = "Basic $b64" }
    return $h
}
function JPost($path, $obj, $h) {
    $json = $obj | ConvertTo-Json -Depth 8 -Compress
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
    Invoke-RestMethod -Uri "$base$path" -Method Post -Headers $h -Body $bytes -ContentType "application/json; charset=utf-8"
}
function JGet($path, $h) {
    Invoke-RestMethod -Uri "$base$path" -Method Get -Headers $h
}

$h = Login

Write-Host "=== 1. 概览 ===" -ForegroundColor Cyan
$ov = JGet "/api/overview" $h
Write-Host ("  任务数={0} 数据源数={1}" -f $ov.data.totalTasks, $ov.data.dataSources)

Write-Host "=== 2. 测试连接（MySQL 真机，密码后缀 .db）===" -ForegroundColor Cyan
$dsPayload = @{
    name = "ITMS 告警库"; dbType = "mysql"
    jdbcUrl = $probeUrl
    username = $env:ARCHIVE_PROBE_USER; password = $env:ARCHIVE_PROBE_PWD
    bizSchema = $probeDb; coldSchema = "arc_cold"
}
$t = JPost "/api/datasources/test" $dsPayload $h
Write-Host ("  success={0}" -f $t.success)
if ($t.success) {
    Write-Host ("  产品={0} {1}  方言={2}  UPSERT={3}  集合差={4}  冷端概念={5}" -f `
        $t.data.product, $t.data.version, $t.data.displayName, $t.data.upsertStyle, `
        $t.data.setDifferenceSyntax, $t.data.schemaConcept)
} else {
    Write-Host ("  失败: {0}" -f $t.message) -ForegroundColor Red
    exit 1
}

Write-Host "=== 3. 保存数据源 ===" -ForegroundColor Cyan
$dsPayload.id = $null
$saved = JPost "/api/datasources" $dsPayload $h
$dsId = $saved.data.id
Write-Host ("  数据源 id = {0}" -f $dsId)

Write-Host "=== 4. 列表页测试连接（用脱敏密码 + id 取回真密码）===" -ForegroundColor Cyan
$list = JGet "/api/datasources" $h
$row = $list.data | Where-Object { $_.id -eq $dsId }
Write-Host ("  列表中的密码 = {0}（应为 ********）" -f $row.password)
$t2 = JPost "/api/datasources/test" @{
    id = $dsId; name = $row.name; dbType = $row.dbType; jdbcUrl = $row.jdbcUrl
    username = $row.username; password = $row.password
    bizSchema = $row.bizSchema; coldSchema = $row.coldSchema
} $h
Write-Host ("  success={0}  （脱敏密码也能测通，说明后端正确取回了真密码）" -f $t2.success)

Write-Host "=== 5. 列出源表 ===" -ForegroundColor Cyan
$tables = JGet "/api/datasources/$dsId/tables?schema=$probeDb" $h
Write-Host ("  共 {0} 张表" -f $tables.data.Count)
foreach ($tb in ($tables.data | Select-Object -First 8)) {
    Write-Host ("    {0}.{1}  主键={2}  列数={3}" -f $tb.schema, $tb.table, ($tb.primaryKeys -join ","), $tb.columns.Count)
}

Write-Host "=== 6. 计划预览 ===" -ForegroundColor Cyan
$prev = JPost "/api/tasks/plan-preview" @{
    datasourceId = $dsId; schema = $probeDb; table = "alarm_event_detail"
    timeColumn = "CreatedAt"; pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
} $h
Write-Host ("  分片模式={0} 分片数={1} 时间列有索引={2} 警告={3}" -f `
    $prev.data.shardKeyType, $prev.data.totalChunks, $prev.data.hasIndexOnTimeColumn, $prev.data.warning)
$prev2 = JPost "/api/tasks/plan-preview" @{
    datasourceId = $dsId; schema = $probeDb; table = "push_record"
    timeColumn = "CreatedAt"; pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
} $h
Write-Host ("  push_record: 分片数={0} 警告={1}" -f $prev2.data.totalChunks, $prev2.data.warning)

Write-Host "=== 7. 创建任务（仅复制模式：绝不删业务数据）===" -ForegroundColor Cyan
$task = JPost "/api/tasks" @{
    name = "告警明细归档(仅复制验证)"; datasourceId = $dsId
    hotSchema = $probeDb; hotTable = "alarm_event_detail"
    coldSchema = "arc_cold"; coldTable = "alarm_event_detail"
    archiveTimeColumn = "CreatedAt"; retentionDays = 90
    pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
    verifyMode = "SET_DIFF"; deleteEnabled = $false; enabled = $true
} $h
$taskId = $task.data.taskId
Write-Host ("  任务 id = {0}  水位线={1}" -f $taskId, $task.data.cutoffTs)

Write-Host "=== 8. 执行归档（需一次性确认令牌）===" -ForegroundColor Cyan
# 400 是预期结果（未带令牌被拒），需要读出响应体而不是让 PowerShell 抛异常
$noTok = $null
try {
    $noTok = Invoke-RestMethod -Uri "$base/api/tasks/$taskId/actions/run" -Method Post -Headers $h
} catch {
    $resp = $_.Exception.Response
    if ($resp) {
        $reader = New-Object System.IO.StreamReader($resp.GetResponseStream())
        $noTok = $reader.ReadToEnd() | ConvertFrom-Json
    } else { throw }
}
Write-Host ("  未带令牌 → success={0} code={1} message={2}" -f $noTok.success, $noTok.code, $noTok.message)

$tok = JPost "/api/confirm-tokens" @{ action = "RUN_TASK"; targetId = $taskId } $h
$run = Invoke-RestMethod -Uri "$base/api/tasks/$taskId/actions/run?token=$($tok.data.token)" -Method Post -Headers $h
Write-Host ("  执行结果：success={0} 搬移={1} 删除={2} 完成分片={3}/{4} message={5}" -f `
    $run.data.success, $run.data.movedRows, $run.data.deletedRows, `
    $run.data.doneChunks, $run.data.totalChunks, $run.data.message)

Write-Host "=== 9. 分片明细 ===" -ForegroundColor Cyan
$chunks = JGet "/api/tasks/$taskId/chunks" $h
foreach ($c in $chunks.data) {
    Write-Host ("    {0} 状态={1} 行数={2} 校验={3}" -f $c.chunkId, $c.state, $c.rowCount, $c.verifyResult)
}

Write-Host "=== 10. 任务最终状态 ===" -ForegroundColor Cyan
$tk = JGet "/api/tasks/$taskId" $h
Write-Host ("  state={0} 搬移={1} 删除={2} 错误={3}" -f `
    $tk.data.state, $tk.data.movedRows, $tk.data.deletedRows, $tk.data.errorMsg)

Write-Host "=== 11. 冷表内容核验（直接查 MySQL）===" -ForegroundColor Cyan
$mysqlJar = "C:\Users\liwl\.m2\repository\com\mysql\mysql-connector-j\9.7.0\mysql-connector-j-9.7.0.jar"
Write-Host "  （由 Java 探针核验，见下一步）"

Write-Host "=== 12. 日志 ===" -ForegroundColor Cyan
$logs = JGet "/api/logs?taskId=$taskId&size=20" $h
foreach ($l in $logs.data.logs) {
    Write-Host ("    [{0}] {1}" -f $l.level, $l.message)
}
