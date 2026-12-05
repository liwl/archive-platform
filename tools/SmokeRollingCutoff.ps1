$ErrorActionPreference = 'Stop'

# ── 滚动水位线 HTTP 端到端验证 ──────────────────────────────────────────────
# 覆盖：建任务（保留期 90）→ 第一次执行（搬走 200 天前的老数据）
#       → 第二次执行（无新数据变老，幂等不重复搬）
#       → 改保留期 90→30（水位线重算）→ 第三次执行（搬走「刚好变老」的 45 天前数据）
#       → 显式传水位线被拒 → plan-preview 透传保留期
$base = 'http://127.0.0.1:8155'
$auth = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes('admin:admin123')) }

function Api($method, $path, $body) {
    $params = @{
        Uri         = "$base$path"
        Method      = $method
        Headers     = $auth
        ContentType = 'application/json; charset=utf-8'
    }
    if ($null -ne $body) {
        $json = $body | ConvertTo-Json -Depth 8 -Compress
        $params.Body = [Text.Encoding]::UTF8.GetBytes($json)
    }
    try {
        return Invoke-RestMethod @params
    } catch {
        $resp = $_.Exception.Response
        if ($null -ne $resp) {
            $reader = New-Object IO.StreamReader($resp.GetResponseStream())
            $txt = $reader.ReadToEnd()
            if ($txt) { return ($txt | ConvertFrom-Json) }
        }
        throw
    }
}

$fail = 0
function Check($name, $cond, $detail) {
    if ($cond) {
        Write-Host ("  [PASS] " + $name)
    } else {
        $script:fail++
        Write-Host ("  [FAIL] " + $name + "  ->  " + $detail) -ForegroundColor Red
    }
}

# 直接查 SQLite 热/冷两侧行数（不经过 HTTP，避免自证）
$sqliteJar = 'C:\Users\liwl\.m2\repository\org\xerial\sqlite-jdbc\3.54.1.0\sqlite-jdbc-3.54.1.0.jar'
$toolsOut = 'E:\Workspace\aaa\archive-platform\tools\out'
function SqlCount($db, $table) {
    $out = & java -cp "$sqliteJar;$toolsOut" CountRows $db $table 2>&1
    if ("$out".Trim() -match '^(\d+)$') { return [int]$Matches[1] }
    return -1
}

$bizDb = 'E:\Workspace\aaa\archive-platform\tools\out\rolling.db'
$coldDb = 'E:\Workspace\aaa\archive-platform\tools\out\rolling.cold.db'

Write-Host "`n=== 0. 准备业务库（100 行老 + 20 行中 + 20 行新）===" -ForegroundColor Cyan
Remove-Item $bizDb, $coldDb -ErrorAction SilentlyContinue
& java -cp "$sqliteJar;E:\Workspace\aaa\archive-platform\tools\out" MakeRollingBizDb $bizDb
$hot0 = SqlCount $bizDb 't_order'
Check "业务库 140 行" ($hot0 -eq 140) "hot=$hot0"

Write-Host "`n=== 1. 健康检查 ===" -ForegroundColor Cyan
$ov = Api 'GET' '/api/overview' $null
Check "服务已启动" ($ov.success -eq $true) "overview 失败"

Write-Host "`n=== 2. 数据源与任务（保留期 90 天）===" -ForegroundColor Cyan
$ds = Api 'POST' '/api/datasources' @{
    name = '滚动水位线冒烟'; dbType = 'sqlite'; jdbcUrl = "jdbc:sqlite:$bizDb"
    username = 'sa'; password = 'sa'; bizSchema = 'main'; coldSchema = 'arc_cold'
}
$dsId = $ds.data.id
Check "数据源已创建" ($null -ne $dsId) ($ds | ConvertTo-Json -Compress)

$task = Api 'POST' '/api/tasks' @{
    name = '滚动水位线任务'; datasourceId = $dsId
    hotSchema = 'main'; hotTable = 't_order'
    coldSchema = 'arc_cold'; coldTable = 't_order'
    archiveTimeColumn = 'created_at'; retentionDays = 90
    pkColumn = 'order_id'; pkType = 'NUMERIC'; columns = @('order_id', 'created_at')
    chunkSize = 20000; verifyMode = 'SET_DIFF'; verifySampleSize = 100
    deleteEnabled = $true; enabled = $true
}
$taskId = $task.data.taskId
Check "任务已创建" ($null -ne $taskId) ($task | ConvertTo-Json -Compress)
Check "初始水位线 ≈ 执行时刻 − 90 天" ($task.data.cutoffTs -ne $null) ("cutoff=" + $task.data.cutoffTs)

Write-Host "`n=== 3. plan-preview：保留期必须透传 ===" -ForegroundColor Cyan
$prev = Api 'POST' '/api/tasks/plan-preview' @{
    datasourceId = $dsId; schema = 'main'; table = 't_order'
    timeColumn = 'created_at'; pkColumn = 'order_id'; pkType = 'NUMERIC'
    chunkSize = 20000; retentionDays = 90
}
Check "预览成功" ($prev.success -eq $true) ($prev | ConvertTo-Json -Compress)
Check "预览回传保留期" ($prev.data.retentionDays -eq 90) ("retentionDays=" + $prev.data.retentionDays)
Check "预览回传水位线" ($prev.data.cutoffTs -ne $null) ("cutoff=" + $prev.data.cutoffTs)
$prev30 = Api 'POST' '/api/tasks/plan-preview' @{
    datasourceId = $dsId; schema = 'main'; table = 't_order'
    timeColumn = 'created_at'; pkColumn = 'order_id'; pkType = 'NUMERIC'
    chunkSize = 20000; retentionDays = 30
}
Check "不同保留期 → 不同水位线" ($prev30.data.cutoffTs -ne $prev.data.cutoffTs) `
    ("30天=" + $prev30.data.cutoffTs + " 90天=" + $prev.data.cutoffTs)

Write-Host "`n=== 4. 第一次执行：搬走 200 天前的老数据 ===" -ForegroundColor Cyan
$tok = Api 'POST' '/api/confirm-tokens' @{ action = 'RUN_TASK'; targetId = $taskId }
$run1 = Api 'POST' "/api/tasks/$taskId/actions/run?token=$($tok.data.token)" $null
Check "第一次执行成功" ($run1.success -eq $true) ($run1 | ConvertTo-Json -Compress)
$hot1 = SqlCount $bizDb 't_order'
$cold1 = SqlCount $coldDb 't_order'
Check "热表剩 40 行（120 中老 + 新…实际应剩 40）" ($hot1 -eq 40) "hot=$hot1"
Check "冷表 100 行" ($cold1 -eq 100) "cold=$cold1"

Write-Host "`n=== 5. 第二次执行：时间未推进 → 幂等，不重复搬 ===" -ForegroundColor Cyan
$tok = Api 'POST' '/api/confirm-tokens' @{ action = 'RUN_TASK'; targetId = $taskId }
$run2 = Api 'POST' "/api/tasks/$taskId/actions/run?token=$($tok.data.token)" $null
Check "第二次执行成功" ($run2.success -eq $true) ($run2 | ConvertTo-Json -Compress)
$hot2 = SqlCount $bizDb 't_order'
$cold2 = SqlCount $coldDb 't_order'
Check "热表行数不变" ($hot2 -eq 40) "hot=$hot2"
Check "冷表行数不变" ($cold2 -eq 100) "cold=$cold2"

Write-Host "`n=== 6. 改保留期 90 → 30：水位线必须重算 ===" -ForegroundColor Cyan
$detail = Api 'GET' "/api/tasks/$taskId" $null
$cutoffBefore = $detail.data.config.cutoffTs
$upd = Api 'PUT' "/api/tasks/$taskId" @{ retentionDays = 30 }
Check "保留期已更新（已执行过也允许改）" ($upd.success -eq $true -and $upd.data.retentionDays -eq 30) `
    ($upd | ConvertTo-Json -Compress)
Check "水位线已重算" ($upd.data.cutoffTs -ne $cutoffBefore) `
    ("新=" + $upd.data.cutoffTs + " 旧=" + $cutoffBefore)
Check "结构性字段仍被锁定" ($detail.data.structuralLocked -eq $true) ("locked=" + $detail.data.structuralLocked)

Write-Host "`n=== 7. 显式传水位线：必须被拒 ===" -ForegroundColor Cyan
$bad = Api 'PUT' "/api/tasks/$taskId" @{ cutoffTs = '2020-01-01T00:00:00' }
Check "显式水位线被拒" ($bad.success -eq $false) "竟然通过了"
Check "错误信息指向保留期" ($bad.message -like '*保留期*') ("message=" + $bad.message)

Write-Host "`n=== 8. 第三次执行：搬走「刚好变老」的 45 天前数据 ===" -ForegroundColor Cyan
$tok = Api 'POST' '/api/confirm-tokens' @{ action = 'RUN_TASK'; targetId = $taskId }
$run3 = Api 'POST' "/api/tasks/$taskId/actions/run?token=$($tok.data.token)" $null
Check "第三次执行成功" ($run3.success -eq $true) ($run3 | ConvertTo-Json -Compress)
$hot3 = SqlCount $bizDb 't_order'
$cold3 = SqlCount $coldDb 't_order'
Check "热表剩 20 行（5 天前的新数据）" ($hot3 -eq 20) "hot=$hot3"
Check "冷表 120 行（100 + 20）" ($cold3 -eq 120) "cold=$cold3"

Write-Host "`n=== 9. 任务详情：水位线已推进到最新一轮 ===" -ForegroundColor Cyan
$detail2 = Api 'GET' "/api/tasks/$taskId" $null
Check "保留期为 30" ($detail2.data.config.retentionDays -eq 30) ("r=" + $detail2.data.config.retentionDays)
Check "水位线已推进" ($detail2.data.config.cutoffTs -ne $cutoffBefore) `
    ("新=" + $detail2.data.config.cutoffTs + " 旧=" + $cutoffBefore)
Check "累计搬移 120 行" ($detail2.data.movedRows -eq 120) ("moved=" + $detail2.data.movedRows)

Write-Host "`n=== 10. 日志：应出现「水位线推进」 ===" -ForegroundColor Cyan
$logs = Api 'GET' "/api/logs?taskId=$taskId&size=200" $null
$advance = @($logs.data.logs | Where-Object { $_.message -like '*水位线推进*' }).Count
Check "存在水位线推进日志" ($advance -ge 1) "count=$advance"

Write-Host "`n=== 清理 ===" -ForegroundColor Cyan
$tok4 = Api 'POST' '/api/confirm-tokens' @{ action = 'DELETE_TASK'; targetId = $taskId }
$null = Api 'DELETE' "/api/tasks/$taskId?token=$($tok4.data.token)" $null
$tok5 = Api 'POST' '/api/confirm-tokens' @{ action = 'DELETE_DATASOURCE'; targetId = $dsId }
$null = Api 'DELETE' "/api/datasources/$dsId?token=$($tok5.data.token)" $null
Write-Host "  已清理任务与数据源"

Write-Host ""
if ($fail -eq 0) {
    Write-Host "全部通过：滚动水位线端到端验证 OK" -ForegroundColor Green
} else {
    Write-Host "$fail 项未通过" -ForegroundColor Red
    exit 1
}
