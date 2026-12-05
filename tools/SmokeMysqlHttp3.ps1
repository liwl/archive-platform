$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:9301"

# 真机库凭据一律从环境变量读取，源码里不保留明文口令。
if ([string]::IsNullOrWhiteSpace($env:ARCHIVE_PROBE_PWD)) {
    Write-Host "缺少环境变量 ARCHIVE_PROBE_PWD（真机库口令）" -ForegroundColor Red
    exit 1
}
$probeDb = if ($env:ARCHIVE_PROBE_DB) { $env:ARCHIVE_PROBE_DB } else { "itmsv2alarmforward" }
$probeUrl = "jdbc:mysql://$($env:ARCHIVE_PROBE_HOST):3306/$probeDb`?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false"

function Get-AuthH() {
    $pair = "admin:admin123"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))
    return @{ Authorization = "Basic $b64" }
}
function JPost($path, $obj) {
    $json = $obj | ConvertTo-Json -Depth 8 -Compress
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
    Invoke-RestMethod -Uri "$base$path" -Method Post -Headers (Get-AuthH) -Body $bytes -ContentType "application/json; charset=utf-8"
}
function JGet($path) { Invoke-RestMethod -Uri "$base$path" -Method Get -Headers (Get-AuthH) }

# 1. 数据源
$ds = JPost "/api/datasources" @{
    name = "ITMS告警库"; dbType = "mysql"
    jdbcUrl = $probeUrl
    username = $env:ARCHIVE_PROBE_USER; password = $env:ARCHIVE_PROBE_PWD
    bizSchema = $probeDb; coldSchema = "arc_cold_final"
} $null
$dsId = $ds.data.id
Write-Host "数据源: $($dsId)" -ForegroundColor Cyan

# 2. 表清单（含新增的列类型信息）
$tables = JGet "/api/datasources/$dsId/tables?schema=$probeDb" $h
foreach ($tb in $tables.data) {
    Write-Host "  表 $($tb.table) 列数=$($tb.columns.Count)"
    $timeCols = @()
    foreach ($k in $tb.columnIsTime.PSObject.Properties) { if ($k.Value) { $timeCols += $k.Name } }
    Write-Host "    时间类型列: $($timeCols -join ', ')"
    Write-Host "    CreatedAt 类型: $($tb.columnTypes['CreatedAt'])  AlarmTime 类型: $($tb.columnTypes['AlarmTime'])"
}

# 3. 计划预览
$prev = JPost "/api/tasks/plan-preview" @{
    datasourceId = $dsId; schema = $probeDb; table = "alarm_event_detail"
    timeColumn = "CreatedAt"; pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
} $h
Write-Host "计划预览(90天): 分片=$($prev.data.totalChunks) 警告=$($prev.data.warning)" -ForegroundColor Cyan
Write-Host "  时间列类型=$($prev.data.timeColumnType) 是字符串=$($prev.data.timeColumnIsString) 候选=$($prev.data.timeColumnCandidates -join ',')"

# 4. 选 AlarmTime（varchar）看告警
$prevStr = JPost "/api/tasks/plan-preview" @{
    datasourceId = $dsId; schema = $probeDb; table = "alarm_event_detail"
    timeColumn = "AlarmTime"; pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
} $h
Write-Host "计划预览(AlarmTime/varchar): 警告=$($prevStr.data.warning)" -ForegroundColor Yellow
Write-Host "  是字符串=$($prevStr.data.timeColumnIsString)"

# 5. 创建任务：保留期 1 天（覆盖 11-04 的老数据），仅复制模式
$task = JPost "/api/tasks" @{
    name = "告警明细归档-真机验证"; datasourceId = $dsId
    hotSchema = $probeDb; hotTable = "alarm_event_detail"
    coldSchema = "arc_cold_final"; coldTable = "alarm_event_detail"
    archiveTimeColumn = "CreatedAt"; retentionDays = 1
    pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
    verifyMode = "SET_DIFF"; deleteEnabled = $false; enabled = $true
} $h
$taskId = $task.data.taskId
Write-Host "任务: $taskId  水位线=$($task.data.cutoffTs)" -ForegroundColor Cyan

# 6. 执行
$tok = JPost "/api/confirm-tokens" @{ action = "RUN_TASK"; targetId = $taskId } $h
$run = Invoke-RestMethod -Uri "$base/api/tasks/$taskId/actions/run?token=$($tok.data.token)" -Method Post -Headers (Get-AuthH)
Write-Host "执行: success=$($run.data.success) 搬移=$($run.data.movedRows) 删除=$($run.data.deletedRows) 分片=$($run.data.doneChunks)/$($run.data.totalChunks) msg=$($run.data.message)" -ForegroundColor Cyan

# 7. 分片明细
$chunks = JGet "/api/tasks/$taskId/chunks" $h
foreach ($c in $chunks.data) {
    Write-Host "  分片 $($c.chunkId) 状态=$($c.state) 行数=$($c.rowCount) 校验=$($c.verifyResult)"
}

# 8. 日志
$logs = JGet "/api/logs?taskId=$taskId&size=30" $h
foreach ($l in $logs.data.logs) { Write-Host "  [$($l.level)] $($l.message)" }
