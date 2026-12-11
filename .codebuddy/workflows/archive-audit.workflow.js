export const meta = {
  name: 'archive-audit',
  description: '多 agent 并行审计归档平台的「不丢失」不变量，交叉复核后输出带文件:行号的报告。',
  whenToUse: '修改归档核心 / 方言 / 存储 / 控制台后，提交前核查「①复制→②校验→③删除」顺序、幂等性与失败恢复是否仍成立。可用 /archive-audit 调用，args 可传入关注点。',
  phases: [
    { title: '分工扫描', detail: '4 个 agent 并行审计 core / 方言 / storage / console' },
    { title: '交叉复核', detail: '每条发现由 2 个独立 agent 复核，2 票确认才保留' },
    { title: '汇总', detail: '合并重复项，按严重度排序，输出文件:行号' },
  ],
}

// 归档平台的核心不变量（来自 README）：
//   允许重复，不允许丢失；顺序固定为 ①复制到冷表 → ②校验通过 → ③删除热表；
//   校验失败时绝不删除热表，任务置 FAILED 等人工修复；不修改原表结构。
const INVARIANT =
  "项目核心不变量：允许重复、不允许丢失。顺序固定为 ①INSERT...SELECT 复制到冷表 → ②校验通过 → ③DELETE 热表。" +
  "校验失败时绝不删除热表；不修改原表结构（无 EXCHANGE PARTITION、无 archived 标记列、无时间索引）。"

const FOCUS = (typeof args === 'string' && args.trim()) ? args.trim() : ''

function extractJSON(text) {
  if (typeof text !== 'string') return null
  for (const pat of [/```json\s*([\s\S]*?)```/, /```\s*([\s\S]*?)```/, /(\{[\s\S]*\})/]) {
    const m = text.match(pat)
    if (m) {
      try { return JSON.parse(m[1].trim()) } catch {}
    }
  }
  return null
}

const AREAS = [
  {
    key: 'core',
    prompt:
      '审计 archive-core 的分片执行链路：engine/ArchiveEngine.java、engine/ChunkExecutor.java、engine/ChunkPlanner.java、model/ArchiveChunk.java。\n' +
      '重点：是否严格保证「复制→校验→删除」顺序；校验失败时是否一定不删除热表；任务/分片状态流转能否在中断后安全重试而不丢数据。\n',
  },
  {
    key: 'dialect',
    prompt:
      '审计 archive-core 的 5+1 家方言实现：dialect/ 目录下 DmDialect、KingbaseDialect、OceanBaseDialect、MySqlDialect、PostgresDialect、OracleFamilyDialect、SqliteDialect。\n' +
      '重点：UpsertStyle 是否按方言正确选择 MERGE / ON CONFLICT / ON DUPLICATE KEY；重复执行是否幂等；是否意外修改了源表结构（违反不修改原表约束）。\n',
  },
  {
    key: 'storage',
    prompt:
      '审计 archive-storage：storage/sqlite/SqliteArchiveStore.java 及相关测试。\n' +
      '重点：任务/分片/日志/审计/确认令牌的状态机是否能让失败任务恢复；删除热表前是否持久化了已完成复制与校验的证据；并发或崩溃后是否会出现「两边都没有」的窗口。\n',
  },
  {
    key: 'console',
    prompt:
      '审计 archive-console：service/ArchiveService.java、scheduler/ArchiveScheduler.java、controller/ArchiveApiController.java、config/SecurityConfig.java。\n' +
      '重点：REST API 与调度器是否存在绕过校验直接删除的路径；同一任务并发重复执行是否有防护；敏感操作是否有确认令牌/权限校验。\n',
  },
]

const SCAN_SCHEMA_HINT =
  '只返回 JSON（不要 markdown 解释），格式：\n' +
  '{"findings":[{"title":"简短标题","severity":"high|medium|low","file":"相对路径:行号","detail":"违反哪条不变量、为什么","suggestion":"修复建议"}]}\n' +
  '最多 2 条，只报真实且可定位的问题；没有则 findings: []。'

phase('分工扫描')
const scans = await parallel(AREAS.map(a => () =>
  agent(
    '你是归档平台的审计员，负责【' + a.key + '】领域。\n' +
    INVARIANT + '\n' + a.prompt + '\n' +
    (FOCUS ? '额外关注点：' + FOCUS + '\n' : '') +
    '请用 Read/Grep/Glob 实际阅读代码后再判断，不要臆测。\n' + SCAN_SCHEMA_HINT,
    { label: 'scan:' + a.key, phase: '分工扫描' }
  ).then(r => {
    const parsed = extractJSON(r)
    const items = parsed && Array.isArray(parsed.findings) ? parsed.findings : []
    log(a.key + ': ' + items.length + ' 条候选')
    return items.slice(0, 2).map(f => ({ ...f, area: a.key }))
  }).catch(e => {
    log(a.key + ' 扫描失败: ' + (e && e.message ? e.message : e))
    return []
  })
))
const findings = scans.flat().filter(f => f && f.title && f.file)
if (findings.length === 0) {
  return '# 归档一致性审计报告\n\n4 个领域扫描完成，未发现违反「不丢失」不变量的可定位问题。'
}

phase('交叉复核')
const confirmed = await parallel(findings.map(f => () =>
  parallel([1, 2].map(v => () =>
    agent(
      '你是独立复核员，请只看代码事实，不要附和原始发现。\n' +
      INVARIANT + '\n' +
      '待复核发现：\n' + JSON.stringify(f, null, 2) + '\n\n' +
      '请打开 ' + f.file + ' 及其上下文，判断这是否是一个真实问题。\n' +
      '只返回 JSON：{"real": true|false, "reason":"依据（引用具体代码行为）"}',
      { label: 'verify' + v + ':' + f.area, phase: '交叉复核' }
    ).then(r => {
      const parsed = extractJSON(r)
      return !!(parsed && parsed.real === true)
    }).catch(() => false)
  )).then(votes => ({ ...f, votes: votes.filter(Boolean).length, real: votes.every(Boolean) }))
))
const kept = confirmed.filter(f => f.real)
const dropped = confirmed.filter(f => !f.real)
log('交叉复核：' + kept.length + '/' + confirmed.length + ' 条确认，' + dropped.length + ' 条判为误报')

phase('汇总')
const rank = { high: 0, medium: 1, low: 2 }
const keptSorted = kept.slice().sort((a, b) => (rank[a.severity] ?? 3) - (rank[b.severity] ?? 3))
const evidence = keptSorted.map(f =>
  '- [' + f.severity + '] ' + f.title + ' @ ' + f.file + '\n  ' + f.detail + '\n  建议：' + f.suggestion
).join('\n')
const droppedText = dropped.map(f => '- ' + f.title + ' @ ' + f.file + '（' + f.votes + '/2 票）').join('\n')

const report = await agent(
  '把下面的审计发现汇总成一份中文 Markdown 报告。\n' +
  INVARIANT + '\n\n' +
  '## 已交叉确认的问题\n' + (evidence || '（无）') + '\n\n' +
  '## 被判为误报的候选\n' + (droppedText || '（无）') + '\n\n' +
  '要求：\n' +
  '1. 开头一段总结，说明是否仍满足「不丢失」不变量。\n' +
  '2. 每个问题保留原始 文件:行号 定位，不要编造新行号。\n' +
  '3. 严重度排序：high > medium > low；给出可执行的最小修复建议。\n' +
  '4. 若有问题，末尾列出建议优先处理的 1-3 项；没有问题则明确说明扫描范围与局限。\n' +
  '直接输出报告正文（Markdown），不要额外解释。',
  { label: 'synthesize', phase: '汇总' }
)
return report
