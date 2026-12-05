$ErrorActionPreference = 'Stop'

# ── 归档任务 编辑/删除 HTTP 端到端验证 ──────────────────────────────────────
# 覆盖：创建任务 → 查看详情 → 改名称 → 改保留期（水位线重算）→ 未带令牌删除被拒
#       → 带令牌删除成功 → 任务消失 → 重复删除给出明确错误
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

Write-Host "`n=== 0. 健康检查 ===" -ForegroundColor Cyan
$ov = Api 'GET' '/api/overview' $null
Check "服务已启动" ($ov.success -eq $true) "overview 失败"

Write-Host "`n=== 1. 准备数据源与任务 ===" -ForegroundColor Cyan
$dsBody = @{
    name = '冒烟数据源'; dbType = 'sqlite'; jdbcUrl = 'jdbc:sqlite:./tools/out/smoke.db'
    username = 'sa'; password = 'sa'; bizSchema = 'main'; coldSchema = 'arc_cold'
}
$ds = Api 'POST' '/api/datasources' $dsBody
$dsId = $ds.data.id
Check "数据源已创建" ($null -ne $dsId) ($ds | ConvertTo-Json -Compress)

$taskBody = @{
    name = '冒烟归档任务'; datasourceId = $dsId
    hotSchema = 'main'; hotTable = 't_order'
    coldSchema = 'arc_cold'; coldTable = 't_order'
    archiveTimeColumn = 'created_at'; retentionDays = 90
    pkColumn = 'id'; pkType = 'NUMERIC'; columns = @('id', 'created_at')
    chunkSize = 20000; verifyMode = 'SET_DIFF'; verifySampleSize = 100
    deleteEnabled = $true; enabled = $true
}
$task = Api 'POST' '/api/tasks' $taskBody
$taskId = $task.data.taskId
Check "任务已创建" ($null -ne $taskId) ($task | ConvertTo-Json -Compress)
$cutoff0 = $task.data.cutoffTs

Write-Host "`n=== 2. 任务详情：结构性字段未锁定 ===" -ForegroundColor Cyan
$detail = Api 'GET' "/api/tasks/$taskId" $null
Check "详情可读" ($detail.success -eq $true) "详情失败"
Check "未执行过 → 结构性字段可改" ($detail.data.structuralLocked -eq $false) ("locked=" + $detail.data.structuralLocked)
Check "返回完整配置" ($detail.data.config.hotTable -eq 't_order') "config 不完整"

Write-Host "`n=== 3. 编辑：只改名称，不应误改其他字段 ===" -ForegroundColor Cyan
$upd = Api 'PUT' "/api/tasks/$taskId" @{ name = '改名后的任务' }
Check "编辑成功" ($upd.success -eq $true) ($upd | ConvertTo-Json -Compress)
Check "名称已更新" ($upd.data.name -eq '改名后的任务') ("name=" + $upd.data.name)
Check "deleteEnabled 未被误改为 false" ($upd.data.deleteEnabled -eq $true) ("deleteEnabled=" + $upd.data.deleteEnabled)
Check "enabled 未被误改为 false" ($upd.data.enabled -eq $true) ("enabled=" + $upd.data.enabled)
Check "保留期未被误改" ($upd.data.retentionDays -eq 90) ("retentionDays=" + $upd.data.retentionDays)

Write-Host "`n=== 4. 编辑：保留期 90 → 30，水位线应重算 ===" -ForegroundColor Cyan
$upd2 = Api 'PUT' "/api/tasks/$taskId" @{ retentionDays = 30; deleteEnabled = $false }
Check "保留期已更新" ($upd2.data.retentionDays -eq 30) ("retentionDays=" + $upd2.data.retentionDays)
Check "水位线已重算" ($upd2.data.cutoffTs -ne $cutoff0) ("cutoff=" + $upd2.data.cutoffTs + " 原=" + $cutoff0)
Check "显式关闭 deleteEnabled 生效" ($upd2.data.deleteEnabled -eq $false) ("deleteEnabled=" + $upd2.data.deleteEnabled)

Write-Host "`n=== 5. 删除：未带令牌必须被拒 ===" -ForegroundColor Cyan
$noTok = Api 'DELETE' "/api/tasks/$taskId" $null
Check "未带令牌被拒绝" ($noTok.success -eq $false) "竟然通过了"
Check "错误码为 CONFIRM_REQUIRED" ($noTok.code -eq 'CONFIRM_REQUIRED') ("code=" + $noTok.code)
$still = Api 'GET' "/api/tasks/$taskId" $null
Check "任务仍在" ($still.success -eq $true) "任务被误删"

Write-Host "`n=== 6. 删除：带一次性令牌 ===" -ForegroundColor Cyan
$tok = Api 'POST' '/api/confirm-tokens' @{ action = 'DELETE_TASK'; targetId = $taskId }
Check "令牌已签发" ($null -ne $tok.data.token) "无令牌"
$del = Api 'DELETE' "/api/tasks/$($taskId)?token=$($tok.data.token)" $null
Check "删除成功" ($del.success -eq $true) ($del | ConvertTo-Json -Compress)

$after = Api 'GET' "/api/tasks/$taskId" $null
Check "任务已不存在" ($after.success -eq $false) "仍然存在"
Check "错误码 TASK_NOT_FOUND" ($after.code -eq 'TASK_NOT_FOUND') ("code=" + $after.code)

$list = Api 'GET' '/api/tasks' $null
$stillThere = @($list.data | Where-Object { $_.taskId -eq $taskId }).Count -gt 0
Check "任务列表中已无该任务" (-not $stillThere) "列表里还在"

Write-Host "`n=== 7. 删除不存在的任务：给出明确错误 ===" -ForegroundColor Cyan
$tok2 = Api 'POST' '/api/confirm-tokens' @{ action = 'DELETE_TASK'; targetId = 'task-not-exist' }
$del2 = Api 'DELETE' "/api/tasks/task-not-exist?token=$($tok2.data.token)" $null
Check "返回失败" ($del2.success -eq $false) "竟然成功了"
Check "错误信息可读" ($del2.message -like '*任务不存在*') ("message=" + $del2.message)

Write-Host "`n=== 8. 令牌一次性：同一令牌不能重复使用 ===" -ForegroundColor Cyan
$tok3 = Api 'POST' '/api/confirm-tokens' @{ action = 'DELETE_TASK'; targetId = 'task-x' }
$first = Api 'DELETE' "/api/tasks/task-x?token=$($tok3.data.token)" $null
Check "首次使用令牌失败（任务不存在）" ($first.success -eq $false) "不该成功"
$second = Api 'DELETE' "/api/tasks/task-x?token=$($tok3.data.token)" $null
Check "令牌已被消费" ($second.code -eq 'CONFIRM_REQUIRED') ("code=" + $second.code)

Write-Host "`n=== 9. 审计留痕 ===" -ForegroundColor Cyan
$aud = Api 'GET' '/api/audits?limit=50' $null
$delAudit = @($aud.data | Where-Object { $_.action -eq 'DELETE_TASK' }).Count
Check "存在 DELETE_TASK 审计" ($delAudit -ge 1) "count=$delAudit"
$updAudit = @($aud.data | Where-Object { $_.action -eq 'UPDATE_TASK' }).Count
Check "存在 UPDATE_TASK 审计" ($updAudit -ge 1) "count=$updAudit"

Write-Host "`n=== 清理 ===" -ForegroundColor Cyan
$tok4 = Api 'POST' '/api/confirm-tokens' @{ action = 'DELETE_DATASOURCE'; targetId = $dsId }
$null = Api 'DELETE' "/api/datasources/$($dsId)?token=$($tok4.data.token)" $null
Write-Host "  数据源已清理"

Write-Host ""
if ($fail -eq 0) {
    Write-Host "全部通过：任务编辑/删除端到端验证 OK" -ForegroundColor Green
} else {
    Write-Host "$fail 项未通过" -ForegroundColor Red
    exit 1
}
