$ErrorActionPreference = 'Stop'
$base = "http://127.0.0.1:8177"

function JPost($path, $obj) {
    $pair = "admin:admin123"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))
    $h = @{ Authorization = "Basic $b64" }
    $json = $obj | ConvertTo-Json -Depth 8 -Compress
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
    Invoke-RestMethod -Uri "$base$path" -Method Post -Headers $h -Body $bytes -ContentType "application/json; charset=utf-8"
}
function JGet($path) {
    $pair = "admin:admin123"
    $b64 = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))
    $h = @{ Authorization = "Basic $b64" }
    Invoke-RestMethod -Uri "$base$path" -Method Get -Headers $h
}

$ds = (JGet "/api/datasources").data | Select-Object -First 1
$dsId = $ds.id

Write-Host "=== 用 365 天保留期覆盖历史数据（生产表内确实有 1 年以上的老数据吗？）===" -ForegroundColor Cyan
$prev = JPost "/api/tasks/plan-preview" @{
    datasourceId = $dsId; schema = "itmsv2alarmforward"; table = "alarm_event_detail"
    timeColumn = "CreatedAt"; pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
} $h
Write-Host ("  90 天保留期：分片数={0} 警告={1}" -f $prev.data.totalChunks, $prev.data.warning)

Write-Host "=== 查生产表的时间跨度（只读）===" -ForegroundColor Cyan
# 通过平台的元数据探测接口间接确认：改用不同的 cutoff 无法直接查，
# 这里改为观察 365 天保留期的计划预览
$prev365 = JPost "/api/tasks/plan-preview" @{
    datasourceId = $dsId; schema = "itmsv2alarmforward"; table = "push_record"
    timeColumn = "CreatedAt"; pkColumn = "Id"; pkType = "NUMERIC"; chunkSize = 5
} $h
Write-Host ("  push_record：分片数={0} 警告={1}" -f $prev365.data.totalChunks, $prev365.data.warning)
