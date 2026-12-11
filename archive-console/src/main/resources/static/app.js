/* 冷热数据归档控制台 —— 前端逻辑（对接 archive-console REST API + SSE） */
'use strict';

// ── 基础工具 ────────────────────────────────────────────────────────────────
const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => Array.from(document.querySelectorAll(sel));

function esc(v) {
  if (v === null || v === undefined) return '';
  return String(v).replace(/[&<>"']/g, (c) =>
    ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function fmtNum(n) {
  if (n === null || n === undefined) return '0';
  return Number(n).toLocaleString('zh-CN');
}

function fmtTime(s) {
  if (!s) return '—';
  const d = new Date(s);
  if (isNaN(d.getTime())) return String(s);
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

function toast(msg, type) {
  const el = document.createElement('div');
  el.className = 'toast ' + (type || '');
  el.textContent = msg;
  $('#toast-layer').appendChild(el);
  setTimeout(() => el.remove(), 3600);
}

function badge(state) {
  return `<span class="badge badge-${esc(state)}">${esc(state)}</span>`;
}

// ── 会话与 API ──────────────────────────────────────────────────────────────
const SESSION_KEY = 'archive.console.session';

function getSession() {
  try { return JSON.parse(sessionStorage.getItem(SESSION_KEY) || 'null'); }
  catch (e) { return null; }
}

function setSession(s) {
  sessionStorage.setItem(SESSION_KEY, JSON.stringify(s));
  if (!s) sessionStorage.removeItem(SESSION_KEY);
}

function authHeader() {
  const s = getSession();
  if (!s) return {};
  return { Authorization: 'Basic ' + btoa(unescape(encodeURIComponent(s.user + ':' + s.pass))) };
}

/**
 * 调用 REST API。返回 data 字段；失败抛 {code, message}。
 */
async function api(path, options) {
  const opt = Object.assign({ method: 'GET', headers: {} }, options || {});
  opt.headers = Object.assign({ 'Content-Type': 'application/json' }, authHeader(), opt.headers || {});
  const res = await fetch(path, opt);
  let body = null;
  try { body = await res.json(); } catch (e) { body = null; }
  if (!res.ok || (body && body.success === false)) {
    const err = { code: (body && body.code) || 'HTTP_' + res.status, message: (body && body.message) || ('请求失败: ' + res.status) };
    if (res.status === 401) { setSession(null); showLogin(); }
    throw err;
  }
  return body ? body.data : null;
}

// ── 登录 ────────────────────────────────────────────────────────────────────
let captchaToken = '';

async function loadCaptcha() {
  try {
    const res = await fetch('/api/auth/captcha', { cache: 'no-store' });
    const body = await res.json();
    if (!res.ok || (body && body.success === false)) throw new Error('验证码加载失败');
    captchaToken = body.data.token;
    $('#login-captcha-img').src = body.data.image;
    $('#login-captcha').value = '';
  } catch (e) {
    $('#login-error').textContent = '验证码加载失败，请刷新页面重试';
  }
}

async function verifyCaptcha(answer) {
  const res = await fetch('/api/auth/captcha/verify', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ token: captchaToken, answer }),
  });
  const body = await res.json();
  if (!res.ok || (body && body.success === false)) {
    throw new Error((body && body.message) || '验证码校验失败');
  }
}

function showLogin() {
  $('#login-layer').classList.remove('hidden');
  $('#shell').classList.add('hidden');
  loadCaptcha();
}

$('#login-captcha-img').addEventListener('click', loadCaptcha);

function showShell(user) {
  $('#login-layer').classList.add('hidden');
  $('#shell').classList.remove('hidden');
  $('#current-user').textContent = user;
}

$('#login-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const user = $('#login-user').value.trim();
  const pass = $('#login-pass').value;
  const answer = $('#login-captcha').value.trim();
  $('#login-error').textContent = '';
  if (!user || !pass) {
    $('#login-error').textContent = '请输入用户名和密码';
    return;
  }
  if (!answer) {
    $('#login-error').textContent = '请输入验证码';
    return;
  }
  try {
    // 验证码一次性消费：先校验，再做 Basic 认证探测
    await verifyCaptcha(answer);
  } catch (err) {
    $('#login-error').textContent = '登录失败：' + err.message;
    loadCaptcha();
    return;
  }
  try {
    setSession({ user, pass });
    const ov = await api('/api/overview');
    showShell(user);
    $('#login-pass').value = '';
    startStream();
    route(ov);
  } catch (err) {
    setSession(null);
    $('#login-error').textContent = '登录失败：' + err.message;
    loadCaptcha();
  }
});

$('#btn-logout').addEventListener('click', () => {
  setSession(null);
  stopStream();
  showLogin();
});

// ── 路由 ────────────────────────────────────────────────────────────────────
const TITLES = {
  overview: '概览', tasks: '归档任务', datasources: '数据源',
  logs: '执行日志', audits: '审计记录', wizard: '新建归档任务',
};

let currentView = 'overview';

function route(prefetched) {
  const hash = (location.hash || '#/overview').replace('#/', '');
  const view = TITLES[hash] ? hash : 'overview';
  currentView = view;
  $('#page-title').textContent = TITLES[view];
  $$('#nav a').forEach((a) => a.classList.toggle('active', a.dataset.view === view));

  const v = $('#view');
  if (view === 'wizard') { renderWizard(); return; }
  v.innerHTML = '<div class="empty">加载中…</div>';
  const p = {
    overview: renderOverview,
    tasks: renderTasks,
    datasources: renderDatasources,
    logs: renderLogs,
    audits: renderAudits,
  }[view](prefetched);
  Promise.resolve(p).then((html) => { if (currentView === view) v.innerHTML = html; })
    .catch((e) => { if (currentView === view) v.innerHTML = `<div class="notice danger">${esc(e.message)}</div>`; });
}

window.addEventListener('hashchange', () => route());

$('#btn-new-task').addEventListener('click', () => {
  location.hash = '#/wizard';
});

// ── 概览 ────────────────────────────────────────────────────────────────────
async function renderOverview(prefetched) {
  const ov = prefetched || await api('/api/overview');
  const running = ov.runningTasks || 0;
  const failed = ov.failedTasks || 0;
  const tasks = ov.tasks || [];

  const cards = `
    <div class="stat-grid">
      <div class="stat"><div class="label">归档任务总数</div><div class="value">${fmtNum(ov.totalTasks)}</div></div>
      <div class="stat ${running ? '' : ''}"><div class="label">正在执行</div><div class="value">${fmtNum(running)}</div></div>
      <div class="stat ${failed ? 'danger' : ''}"><div class="label">失败任务</div><div class="value">${fmtNum(failed)}</div></div>
      <div class="stat"><div class="label">累计搬移行数</div><div class="value">${fmtNum(ov.movedRows)}</div></div>
      <div class="stat"><div class="label">累计删除行数</div><div class="value">${fmtNum(ov.deletedRows)}</div></div>
      <div class="stat"><div class="label">数据源</div><div class="value">${fmtNum(ov.dataSources)}</div></div>
    </div>`;

  const rows = tasks.length ? tasks.map((t) => {
    const pct = t.totalChunks ? Math.round((t.doneChunks / t.totalChunks) * 100) : 0;
    return `<tr data-task="${esc(t.taskId)}" style="cursor:pointer">
      <td><strong>${esc(t.name)}</strong><div class="mono" style="color:var(--text-faint)">${esc(t.taskId)}</div></td>
      <td class="mono">${esc(t.hotTable)} → ${esc(t.coldTable)}</td>
      <td>${badge(t.state)}</td>
      <td style="min-width:140px"><div class="progress"><i style="width:${pct}%"></i></div>
          <div style="font-size:11px;color:var(--text-faint)">${t.doneChunks}/${t.totalChunks} 分片</div></td>
      <td class="mono">${fmtNum(t.movedRows)}</td>
      <td class="mono">${fmtNum(t.deletedRows)}</td>
      <td style="color:var(--text-faint)">${fmtTime(t.updatedAt)}</td>
    </tr>`;
  }).join('') : `<tr><td colspan="7" class="empty">还没有归档任务，点击左下角「新建归档任务」开始</td></tr>`;

  const notice = failed
    ? `<div class="notice danger">有 ${failed} 个任务处于失败状态。失败任务的热表数据不会被删除，需人工确认后在任务详情中「重置失败分片」。</div>`
    : '';

  return `${cards}${notice}
    <div class="card">
      <div class="card-head"><h3>任务状态</h3><span class="sub">点击行查看详情与分片</span></div>
      <table class="grid"><thead><tr>
        <th>任务</th><th>归档路径</th><th>状态</th><th>进度</th><th>搬移行</th><th>删除行</th><th>更新时间</th>
      </tr></thead><tbody>${rows}</tbody></table>
    </div>`;
}

// ── 任务列表 ────────────────────────────────────────────────────────────────
async function renderTasks() {
  const tasks = (await api('/api/tasks')) || [];
  const rows = tasks.length ? tasks.map((t) => {
    const pct = t.totalChunks ? Math.round((t.doneChunks / t.totalChunks) * 100) : 0;
    return `<tr>
      <td><strong>${esc(t.name)}</strong><div class="mono" style="color:var(--text-faint)">${esc(t.taskId)}</div></td>
      <td class="mono">${esc(t.hotTable)} → ${esc(t.coldTable)}</td>
      <td>${badge(t.state)}</td>
      <td style="min-width:140px"><div class="progress"><i style="width:${pct}%"></i></div>
          <div style="font-size:11px;color:var(--text-faint)">${t.doneChunks}/${t.totalChunks}</div></td>
      <td class="mono">${fmtNum(t.movedRows)}</td>
      <td class="mono">${fmtNum(t.deletedRows)}</td>
      <td>${fmtTime(t.cutoffTs)}<div style="font-size:11px;color:var(--text-faint)">保留 ${esc(String(t.retentionDays != null ? t.retentionDays : '-'))} 天</div></td>
      <td style="text-align:right">
        <button class="btn btn-sm" data-act="detail" data-id="${esc(t.taskId)}">详情</button>
        <button class="btn btn-sm" data-act="task-edit" data-id="${esc(t.taskId)}">编辑</button>
        <button class="btn btn-sm btn-primary" data-act="run" data-id="${esc(t.taskId)}" data-name="${esc(t.name)}">执行</button>
        <button class="btn btn-sm btn-danger" data-act="task-del" data-id="${esc(t.taskId)}" data-name="${esc(t.name)}">删除</button>
      </td>
    </tr>`;
  }).join('') : `<tr><td colspan="8" class="empty">暂无任务</td></tr>`;

  return `<div class="card">
    <div class="card-head"><h3>归档任务</h3><span class="sub">共 ${tasks.length} 个</span></div>
    <table class="grid"><thead><tr>
      <th>任务</th><th>归档路径</th><th>状态</th><th>进度</th><th>搬移行</th><th>删除行</th><th>水位线</th><th></th>
    </tr></thead><tbody>${rows}</tbody></table>
  </div>`;
}

// ── 任务详情 ────────────────────────────────────────────────────────────────
async function openTaskDetail(taskId) {
  const t = await api('/api/tasks/' + encodeURIComponent(taskId));
  const chunks = await api('/api/tasks/' + encodeURIComponent(taskId) + '/chunks');
  const cfg = t.config || {};

  const chunkRows = chunks.length ? chunks.map((c) => `<tr>
      <td class="mono">${esc(c.chunkId)}</td>
      <td class="mono">${esc(c.rangeLo || '-')} ~ ${esc(c.rangeHi || '-')}</td>
      <td class="mono">${esc(c.timeLo || '-')} ~ ${esc(c.timeHi || '-')}</td>
      <td>${badge(c.state)}</td>
      <td class="mono">${fmtNum(c.rowCount)}</td>
      <td class="mono">${c.retryCount || 0}</td>
      <td style="color:var(--text-dim);font-size:12px">${esc(c.verifyResult || '')}</td>
    </tr>`).join('') : `<tr><td colspan="7" class="empty">尚未生成分片（任务未执行）</td></tr>`;

  const body = `
    <dl class="kv">
      <dt>任务 ID</dt><dd>${esc(t.taskId)}</dd>
      <dt>状态</dt><dd>${badge(t.state)}</dd>
      <dt>热表</dt><dd>${esc(cfg.hotSchema)}.${esc(cfg.hotTable)}</dd>
      <dt>冷表</dt><dd>${esc(cfg.coldSchema)}.${esc(cfg.coldTable)}</dd>
      <dt>归档时间列</dt><dd>${esc(cfg.archiveTimeColumn)}</dd>
      <dt>保留期</dt><dd>${esc(cfg.retentionDays)} 天（热表只保留最近 ${esc(cfg.retentionDays)} 天的数据）</dd>
      <dt>当前水位线</dt><dd>${esc(cfg.cutoffTs)}<div style="font-size:11px;color:var(--text-faint)">上一轮实际生效的水位线 = 执行时刻 − 保留期；下次执行会重算</div></dd>
      <dt>主键</dt><dd>${esc(cfg.pkColumn)}（${esc(cfg.pkType)}）</dd>
      <dt>分片大小</dt><dd>${fmtNum(cfg.chunkSize)}</dd>
      <dt>校验模式</dt><dd>${esc(cfg.verifyMode)}</dd>
      <dt>删除热表</dt><dd>${cfg.deleteEnabled ? '是' : '否'}</dd>
      <dt>调度表达式</dt><dd>${esc(cfg.cron || '未设置')}</dd>
      <dt>搬移 / 删除</dt><dd>${fmtNum(t.movedRows)} / ${fmtNum(t.deletedRows)}</dd>
      ${t.errorMsg ? `<dt>错误</dt><dd style="color:var(--danger)">${esc(t.errorMsg)}</dd>` : ''}
    </dl>
    <h4 style="margin:22px 0 10px;font-size:13px">分片（${chunks.length}）</h4>
    <table class="grid"><thead><tr>
      <th>分片</th><th>主键区间</th><th>时间窗</th><th>状态</th><th>行数</th><th>重试</th><th>校验结果</th>
    </tr></thead><tbody>${chunkRows}</tbody></table>`;

  openModal('任务详情 · ' + t.name, body, [
    { label: '关闭', cls: 'btn' },
    { label: '编辑', cls: 'btn', keep: true, act: () => openTaskEdit(taskId) },
    { label: '删除', cls: 'btn btn-danger', keep: true, act: () => deleteTask(taskId, t.name) },
    { label: '重置失败分片', cls: 'btn', act: () => taskAction(taskId, 'retry-failed') },
    { label: '立即执行', cls: 'btn btn-primary', act: () => taskAction(taskId, 'run', t.name) },
  ]);
}

// ── 任务操作（危险操作需一次性确认令牌） ────────────────────────────────────
async function taskAction(taskId, action, taskName) {
  if (action === 'run') {
    const ok = await confirmDanger(
      '确认执行归档任务',
      `<p>任务 <strong>${esc(taskName || taskId)}</strong> 将立即执行。</p>
       <p>执行过程为「复制 → 校验 → 删除热表数据」，校验不通过时不会删除热表数据。</p>
       <p class="notice danger" style="margin-top:14px">该操作会在生产库上执行 DELETE，请确认保留期与目标表无误。</p>`);
    if (!ok) return;
  }
  try {
    let path = `/api/tasks/${encodeURIComponent(taskId)}/actions/${action}`;
    if (action === 'run') {
      const t = await api('/api/confirm-tokens', {
        method: 'POST',
        body: JSON.stringify({ action: 'RUN_TASK', targetId: taskId }),
      });
      path += '?token=' + encodeURIComponent(t.token);
    }
    const r = await api(path, { method: 'POST' });
    closeModal();
    toast(action === 'run' ? `执行完成：${r && r.message ? r.message : '已结束'}` : '操作成功', 'ok');
    route();
  } catch (e) {
    toast('操作失败：' + e.message, 'err');
  }
}

// ── 任务编辑与删除 ──────────────────────────────────────────────────────────
const VERIFY_MODES = [
  ['SET_DIFF', '双向集合差（推荐）'],
  ['COUNT', '行数比对'],
  ['SAMPLE', '抽样逐字段比对'],
];

/**
 * 打开任务编辑弹窗。
 *
 * 结构性字段（冷表、归档时间列、主键）在任务已执行过时会被服务端锁定，
 * 这里直接置灰并给出原因，而不是让用户填完再撞一个 400。
 *
 * 保留期<b>不在</b>锁定名单里：它是「相对执行时刻」的归档范围参数，
 * 随时可改，每轮执行按「执行时刻 − 保留期」重算水位线。
 */
async function openTaskEdit(taskId) {
  let t;
  try {
    t = await api('/api/tasks/' + encodeURIComponent(taskId));
  } catch (e) {
    toast('读取任务失败：' + e.message, 'err');
    return;
  }
  const cfg = t.config || {};
  const locked = !!t.structuralLocked;
  const dis = locked ? 'disabled' : '';

  const body = `
    ${locked ? `<div class="notice" style="margin-bottom:14px">${esc(t.lockReason || '结构性字段已锁定')}</div>` : ''}
    <div class="wizard-grid">
      <label class="field"><span>任务名称</span>
        <input id="te-name" value="${esc(cfg.name || '')}" /></label>
      <label class="field"><span>分片大小（行）</span>
        <input id="te-chunk" type="number" min="1" value="${esc(String(cfg.chunkSize || 20000))}" /></label>
      <label class="field"><span>保留期（天）</span>
        <input id="te-retention" type="number" min="1" value="${esc(String(cfg.retentionDays || ''))}" />
        <small class="hint">随时可改；下次执行按「执行时刻 − 保留期」重算水位线</small></label>
      <label class="field"><span>校验模式</span>
        <select id="te-verify">
          ${VERIFY_MODES.map(([v, label]) => `<option value="${v}" ${v === cfg.verifyMode ? 'selected' : ''}>${label}</option>`).join('')}
        </select></label>
      <label class="field"><span>冷表 Schema</span>
        <input id="te-coldschema" value="${esc(cfg.coldSchema || '')}" ${dis} /></label>
      <label class="field"><span>冷表名</span>
        <input id="te-coldtable" value="${esc(cfg.coldTable || '')}" ${dis} /></label>
      <label class="field"><span>归档时间列</span>
        <input id="te-timecol" value="${esc(cfg.archiveTimeColumn || '')}" ${dis} /></label>
      <label class="field"><span>主键列</span>
        <input id="te-pk" value="${esc(cfg.pkColumn || '')}" ${dis} /></label>
      <label class="field full"><span>调度表达式（cron，留空表示仅手动执行）</span>
        <input id="te-cron" value="${esc(cfg.cron || '')}" placeholder="0 0 2 * * ?" /></label>
      <div class="full" style="display:flex;gap:18px">
        <label class="chk"><input type="checkbox" id="te-delete" ${cfg.deleteEnabled ? 'checked' : ''} />校验通过后删除热表数据</label>
        <label class="chk"><input type="checkbox" id="te-enabled" ${cfg.enabled ? 'checked' : ''} />启用任务</label>
      </div>
    </div>
    <dl class="kv" style="margin-top:16px">
      <dt>源表</dt><dd>${esc(cfg.hotSchema)}.${esc(cfg.hotTable)}</dd>
      <dt>当前水位线</dt><dd>${esc(cfg.cutoffTs || '')}<div style="font-size:11px;color:var(--text-faint)">上一轮实际生效的水位线 = 执行时刻 − 保留期；下次执行会重算</div></dd>
      <dt>已搬移 / 删除</dt><dd>${fmtNum(cfg.movedRows)} / ${fmtNum(cfg.deletedRows)}</dd>
    </dl>`;

  openModal('编辑任务 · ' + (cfg.name || taskId), body, [
    { label: '取消', cls: 'btn' },
    { label: '保存', cls: 'btn btn-primary', keep: true, act: async () => {
      await saveTaskEdit(taskId, locked);
    } },
  ]);
}

async function saveTaskEdit(taskId, locked) {
  const payload = {
    name: $('#te-name').value.trim(),
    chunkSize: parseInt($('#te-chunk').value, 10) || null,
    verifyMode: $('#te-verify').value,
    cron: $('#te-cron').value.trim(),
    deleteEnabled: $('#te-delete').checked,
    enabled: $('#te-enabled').checked,
  };
  // 保留期始终提交：它是运营类字段，任何时候都可改。
  // 服务端会按「执行时刻 − 保留期」重算水位线；
  // 若当前还有在途分片，服务端保持水位线不动，等本轮分片跑完再生效。
  const ret = parseInt($('#te-retention').value, 10);
  payload.retentionDays = ret > 0 ? ret : null;
  // 结构性字段只在未执行过时提交：已执行过时服务端会直接拒绝，
  // 不下发避免把整个保存请求打成 400。
  if (!locked) {
    payload.coldSchema = $('#te-coldschema').value.trim();
    payload.coldTable = $('#te-coldtable').value.trim();
    payload.archiveTimeColumn = $('#te-timecol').value.trim();
    payload.pkColumn = $('#te-pk').value.trim();
  }
  await api('/api/tasks/' + encodeURIComponent(taskId), {
    method: 'PUT', body: JSON.stringify(payload),
  });
  toast('已保存', 'ok');
  closeModal();
  route();
}

/** 删除任务：危险操作，需一次性确认令牌。只删本地元数据，不动业务库。 */
async function deleteTask(taskId, name) {
  const ok = await confirmDanger('确认删除归档任务',
    `<p>即将删除归档任务 <strong>${esc(name || taskId)}</strong>。</p>
     <ul style="margin:10px 0 0 18px;color:var(--text-dim);font-size:12.5px;line-height:1.9">
       <li>删除本地元数据：任务配置、分片记录、执行日志</li>
       <li>不触碰业务库：热表数据保持不变</li>
       <li>已归档到冷表的数据不受影响，仍可正常查询</li>
     </ul>
     <p class="notice danger" style="margin-top:14px">删除不可撤销。任务若已搬移过数据，
     冷表中的历史数据仍会保留，但该任务将无法再续跑、重试或定时调度。</p>`);
  if (!ok) return;
  try {
    const t = await api('/api/confirm-tokens', {
      method: 'POST', body: JSON.stringify({ action: 'DELETE_TASK', targetId: taskId }),
    });
    await api(`/api/tasks/${encodeURIComponent(taskId)}?token=${encodeURIComponent(t.token)}`,
      { method: 'DELETE' });
    toast('任务已删除', 'ok');
    route();
  } catch (e) {
    toast('删除失败：' + e.message, 'err');
  }
}

// ── 数据源 ──────────────────────────────────────────────────────────────────
async function renderDatasources() {
  const list = await api('/api/datasources');
  // passwordReadable=false：本地密钥与元数据库不匹配，密码读不出来。
  // 必须显式标出来，否则用户只会看到一条误导性的「密码错误」
  const rows = list.length ? list.map((d) => `<tr>
      <td><strong>${esc(d.name)}</strong><div class="mono" style="color:var(--text-faint)">${esc(d.id)}</div></td>
      <td class="mono">${esc(d.dbType)}</td>
      <td class="mono">${esc(d.jdbcUrl)}</td>
      <td class="mono">${esc(d.bizSchema)}</td>
      <td class="mono">${esc(d.coldSchema)}</td>
      <td class="mono">${esc(d.username || '')}
        ${d.passwordReadable === false
          ? '<div><span class="badge badge-FAILED" title="本地密钥与元数据库不匹配，已存密码无法解密">⚠ 密码不可用</span></div>'
          : ''}</td>
      <td style="text-align:right">
        <button class="btn btn-sm" data-act="ds-edit" data-id="${esc(d.id)}">编辑</button>
        <button class="btn btn-sm" data-act="ds-test" data-id="${esc(d.id)}">测试连接</button>
        <button class="btn btn-sm btn-danger" data-act="ds-del" data-id="${esc(d.id)}" data-name="${esc(d.name)}">删除</button>
      </td>
    </tr>`).join('') : `<tr><td colspan="7" class="empty">暂无数据源，先添加一个目标库连接</td></tr>`;

  return `<div class="card">
    <div class="card-head"><h3>数据源</h3>
      <button class="btn btn-primary btn-sm" data-act="ds-new">＋ 新增数据源</button></div>
    <table class="grid"><thead><tr>
      <th>名称</th><th>类型</th><th>JDBC URL</th><th>业务 Schema</th><th>冷 Schema</th><th>账号</th><th></th>
    </tr></thead><tbody>${rows}</tbody></table>
  </div>`;
}

const DB_TYPES = [
  ['dm', '达梦 DM8'], ['kingbase', '人大金仓 KingbaseES V9'], ['oceanbase', 'OceanBase'],
  ['mysql', 'MySQL 8'], ['postgresql', 'PostgreSQL'], ['sqlite', 'SQLite 3（试运行）'],
];

/**
 * 各数据库类型的填写说明。
 *
 * 关键差异：**「业务 Schema」在 MySQL 里指的是 database（库名），不是 PG/Oracle 那种 schema**。
 * MySQL 的 JDBC 连接串里已经带了库名，业务 Schema 必须与之一致，否则元数据探测会找不到表。
 */
const DB_HINTS = {
  dm: {
    url: 'jdbc:dm://host:5236/BIZDB',
    schema: '业务 Schema 填模式名（达梦下即用户名），如 ITMSV2',
    cold: '冷 Schema 填新建的模式名，如 ARC_COLD',
  },
  kingbase: {
    url: 'jdbc:kingbase8://host:54321/BIZDB',
    schema: '业务 Schema 填模式名，如 public 或 ITMSV2',
    cold: '冷 Schema 填新建的模式名，如 ARC_COLD',
  },
  oceanbase: {
    url: 'jdbc:oceanbase://host:2881/BIZDB',
    schema: '业务 Schema：MySQL 模式填库名，Oracle 模式填用户名',
    cold: '冷 Schema：MySQL 模式填库名，Oracle 模式填用户名',
  },
  mysql: {
    url: 'jdbc:mysql://host:3306/BIZDB?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai',
    schema: '业务 Schema 填「数据库名」（MySQL 的 schema 即 database），须与 JDBC URL 中的库名一致',
    cold: '冷 Schema 填归档目标库名，如 arc_cold（不存在会自动创建）',
  },
  postgresql: {
    url: 'jdbc:postgresql://host:5432/BIZDB',
    schema: '业务 Schema 填模式名，如 public',
    cold: '冷 Schema 填新建的模式名，如 arc_cold',
  },
  sqlite: {
    url: 'jdbc:sqlite:/path/to/biz.db',
    schema: '业务 Schema 填 main（SQLite 主库固定为 main）',
    cold: '冷 Schema 填冷库名，如 arc_cold',
  },
};

function openDataSourceForm(ds) {
  const d = ds || { id: '', name: '', dbType: 'dm', jdbcUrl: '', username: '', password: '', bizSchema: '', coldSchema: 'ARC_COLD' };
  // 旧密码读不出来（密钥不匹配）时，必须重新填写密码才能保存
  const mustRetype = !!(d.id && d.passwordReadable === false);
  const body = `
    ${mustRetype ? `<div class="notice danger" style="margin-bottom:14px">
        已保存的密码<b>无法解密</b>：本地加密密钥与元数据库不匹配（常见于服务重启后密钥变化、
        或元数据库来自其他环境）。请重新填写数据库密码并保存，保存后即可正常连接。</div>` : ''}
    <div class="wizard-grid">
      <label class="field"><span>名称 *</span><input id="ds-name" value="${esc(d.name)}" /></label>
      <label class="field"><span>数据库类型 *</span><select id="ds-type">
        ${DB_TYPES.map(([v, t]) => `<option value="${v}" ${v === d.dbType ? 'selected' : ''}>${t}</option>`).join('')}
      </select></label>
      <label class="field full"><span>JDBC URL *</span><input id="ds-url" value="${esc(d.jdbcUrl)}"
        placeholder="jdbc:dm://host:5236/BIZDB" />
        <small class="hint" id="ds-url-hint"></small></label>
      <label class="field"><span>用户名</span><input id="ds-user" value="${esc(d.username || '')}" /></label>
      <label class="field"><span>密码${mustRetype ? ' *（必须重新填写）' : (d.id ? '（留空则不修改）' : '')}</span>
        <input id="ds-pass" type="password" value="" />
        ${mustRetype ? '<small class="hint" style="color:var(--danger)">旧密码不可用，留空无法保存</small>' : ''}</label>
      <label class="field"><span>业务 Schema</span><input id="ds-biz" value="${esc(d.bizSchema || '')}" />
        <small class="hint" id="ds-biz-hint"></small></label>
      <label class="field"><span>冷 Schema（归档目标）</span><input id="ds-cold" value="${esc(d.coldSchema || 'ARC_COLD')}" />
        <small class="hint" id="ds-cold-hint"></small></label>
    </div>`;

  openModal(d.id ? '编辑数据源' : '新增数据源', body, [
    { label: '取消', cls: 'btn' },
    { label: '保存', cls: 'btn btn-primary', keep: true, act: async () => {
      const payload = {
        id: d.id || undefined,
        name: $('#ds-name').value.trim(),
        dbType: $('#ds-type').value,
        jdbcUrl: $('#ds-url').value.trim(),
        username: $('#ds-user').value.trim(),
        password: $('#ds-pass').value,
        bizSchema: $('#ds-biz').value.trim(),
        coldSchema: $('#ds-cold').value.trim(),
      };
      if (!payload.name || !payload.jdbcUrl) { toast('名称与 JDBC URL 必填', 'err'); return false; }
      if (mustRetype && !payload.password) {
        toast('原密码不可用，必须重新填写密码后才能保存', 'err');
        return false;
      }
      await api('/api/datasources', { method: 'POST', body: JSON.stringify(payload) });
      toast('已保存', 'ok');
      closeModal();
      route();
    } },
  ]);

  // 按数据库类型给出填写指引（MySQL 的 schema 概念与国产库不同，最容易填错）
  const applyHint = () => {
    const t = $('#ds-type').value;
    const h = DB_HINTS[t] || {};
    const urlEl = $('#ds-url');
    if (urlEl) urlEl.placeholder = h.url || '';
    const uh = $('#ds-url-hint');
    if (uh) uh.textContent = t === 'mysql'
      ? '注意：URL 中的库名要与下方「业务 Schema」一致。密码若含 @ : / 等特殊字符，直接填写即可，不要 URL 编码。'
      : '';
    const bh = $('#ds-biz-hint');
    if (bh) bh.textContent = h.schema || '';
    const ch = $('#ds-cold-hint');
    if (ch) ch.textContent = h.cold || '';
  };
  $('#ds-type').addEventListener('change', applyHint);
  applyHint();
}

async function testDataSource(ds) {
  try {
    const r = await api('/api/datasources/test', {
      method: 'POST',
      body: JSON.stringify({
        // 必须带上 id：列表页拿不到真实密码（已脱敏），
        // 后端会依据 id 从存储中取回真实密码，否则测试连接必然失败
        id: ds.id,
        name: ds.name, dbType: ds.dbType, jdbcUrl: ds.jdbcUrl,
        username: ds.username, password: ds.password,
        bizSchema: ds.bizSchema, coldSchema: ds.coldSchema,
      }),
    });
    if (!r.success) { toast('连接失败：' + (r.message || ''), 'err'); return; }
    openModal('连接测试成功', `<dl class="kv">
        <dt>数据库</dt><dd>${esc(r.product)} ${esc(r.version)}</dd>
        <dt>识别方言</dt><dd>${esc(r.displayName)}（${esc(r.dialect)}）</dd>
        <dt>UPSERT 风格</dt><dd>${esc(r.upsertStyle)}</dd>
        <dt>集合差语法</dt><dd>${esc(r.setDifferenceSyntax)}</dd>
        <dt>冷端概念</dt><dd>${esc(r.schemaConcept)}</dd>
        <dt>SKIP LOCKED</dt><dd>${r.supportsSkipLocked ? '支持' : '不支持'}</dd>
        ${r.compatMode ? `<dt>兼容模式</dt><dd>${esc(r.compatMode)}</dd>` : ''}
      </dl>`, [{ label: '关闭', cls: 'btn' }]);
  } catch (e) {
    toast('连接失败：' + e.message, 'err');
  }
}

async function deleteDataSource(id, name) {
  const ok = await confirmDanger('确认删除数据源',
    `<p>即将删除数据源 <strong>${esc(name || id)}</strong>。</p>
     <p class="notice danger" style="margin-top:14px">删除后该数据源上的归档任务将无法执行，已归档数据不受影响。</p>`);
  if (!ok) return;
  try {
    const t = await api('/api/confirm-tokens', {
      method: 'POST', body: JSON.stringify({ action: 'DELETE_DATASOURCE', targetId: id }),
    });
    await api(`/api/datasources/${encodeURIComponent(id)}?token=${encodeURIComponent(t.token)}`, { method: 'DELETE' });
    toast('已删除', 'ok');
    route();
  } catch (e) {
    toast('删除失败：' + e.message, 'err');
  }
}

// ── 日志 ────────────────────────────────────────────────────────────────────
const logState = { taskId: '', level: '', keyword: '', page: 1, size: 50, follow: true };

async function renderLogs() {
  const tasks = (await api('/api/tasks')) || [];
  const opts = ['<option value="">全部任务</option>']
    .concat(tasks.map((t) => `<option value="${esc(t.taskId)}" ${logState.taskId === t.taskId ? 'selected' : ''}>${esc(t.name)}</option>`))
    .join('');

  const body = `
    <div class="toolbar">
      <select class="input" id="log-task">${opts}</select>
      <select class="input" id="log-level">
        ${['', 'INFO', 'WARN', 'ERROR'].map((l) => `<option value="${l}" ${logState.level === l ? 'selected' : ''}>${l || '全部级别'}</option>`).join('')}
      </select>
      <input class="input" id="log-kw" placeholder="关键字" value="${esc(logState.keyword)}" />
      <button class="btn" id="log-search">查询</button>
      <button class="btn btn-ghost" id="log-purge">清理历史</button>
      <span class="spacer"></span>
      <label class="chk"><input type="checkbox" id="log-follow" ${logState.follow ? 'checked' : ''} />实时跟随</label>
    </div>
    <div class="log-box" id="log-box"></div>`;

  setTimeout(async () => {
    await loadLogPage();
    if (logState.follow) {
      startStream(logState.taskId);
      const latest = await api('/api/logs/latest-id');
      logState.sinceId = latest.sinceId;
    }
  }, 0);
  return body;
}

async function loadLogPage() {
  const params = new URLSearchParams({
    page: String(logState.page), size: String(logState.size),
  });
  if (logState.taskId) params.set('taskId', logState.taskId);
  if (logState.level) params.set('level', logState.level);
  if (logState.keyword) params.set('keyword', logState.keyword);

  const data = await api('/api/logs?' + params.toString());
  const box = $('#log-box');
  if (!box) return;
  const lines = (data.logs || []).map((l) => logLineHtml(l)).join('');
  box.innerHTML = lines || '<div class="empty">没有匹配的日志</div>';
  box.scrollTop = box.scrollHeight;
  $('#log-page-info') && ($('#log-page-info').textContent = `共 ${data.total} 条 · 第 ${data.page} 页`);
}

function logLineHtml(l) {
  const ts = fmtTime(l.createdAt);
  return `<div class="log-line log-${esc(l.level)}">
    <span class="ts">${ts}</span><span class="lv">${esc(l.level)}</span><span class="msg">${esc(l.message)}</span>
  </div>`;
}

// ── SSE 实时日志 ────────────────────────────────────────────────────────────
let streamAbort = null;

function stopStream() {
  if (streamAbort) { streamAbort.abort(); streamAbort = null; }
  $('#sse-dot').className = 'dot';
  $('#sse-state').textContent = '日志流未连接';
}

/**
 * 用 fetch + ReadableStream 消费 SSE。
 * 原因：EventSource 无法携带 Authorization 头，而接口使用 Basic 鉴权。
 */
async function startStream(taskId) {
  stopStream();
  const ctrl = new AbortController();
  streamAbort = ctrl;
  $('#sse-dot').className = 'dot dot-live';
  $('#sse-state').textContent = '日志流已连接';

  let url = '/api/logs/stream';
  if (taskId) url += '?taskId=' + encodeURIComponent(taskId);
  if (logState.sinceId) url += (url.includes('?') ? '&' : '?') + 'sinceId=' + encodeURIComponent(logState.sinceId);

  try {
    const res = await fetch(url, { headers: authHeader(), signal: ctrl.signal });
    if (!res.ok || !res.body) throw new Error('SSE 连接失败: ' + res.status);
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const blocks = buffer.split('\n\n');
      buffer = blocks.pop();
      for (const block of blocks) handleSseBlock(block);
    }
  } catch (e) {
    if (e.name !== 'AbortError') {
      $('#sse-dot').className = 'dot dot-dead';
      $('#sse-state').textContent = '日志流已断开';
    }
  }
}

function handleSseBlock(block) {
  if (!block.trim()) return;
  let name = 'message';
  const dataLines = [];
  block.split('\n').forEach((line) => {
    if (line.startsWith('event:')) name = line.slice(6).trim();
    else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim());
  });
  if (name !== 'log' || !dataLines.length) return;
  let payload;
  try { payload = JSON.parse(dataLines.join('\n')); } catch (e) { return; }
  if (payload.logId) logState.sinceId = payload.logId;
  if (!logState.follow) return;
  if (logState.level && payload.level !== logState.level) return;
  if (logState.taskId && payload.taskId && payload.taskId !== logState.taskId) return;
  if (logState.keyword && !(payload.message || '').includes(logState.keyword)) return;

  const box = $('#log-box');
  if (!box) return;
  if (box.querySelector('.empty')) box.innerHTML = '';
  box.insertAdjacentHTML('beforeend', logLineHtml(payload));
  box.scrollTop = box.scrollHeight;
}

// ── 审计 ────────────────────────────────────────────────────────────────────
async function renderAudits() {
  const list = await api('/api/audits?limit=200');
  const rows = list.length ? list.map((a) => `<tr>
      <td class="mono" style="color:var(--text-faint)">${fmtTime(a.createdAt)}</td>
      <td>${esc(a.operator)}</td>
      <td class="mono">${esc(a.action)}</td>
      <td class="mono">${esc(a.targetId || '')}</td>
      <td style="color:var(--text-dim)">${esc(a.detail || '')}</td>
      <td>${a.result === 'true' || a.result === 'SUCCESS' ? badge('SUCCESS') : badge('FAILED')}</td>
    </tr>`).join('') : `<tr><td colspan="6" class="empty">暂无审计记录</td></tr>`;

  return `<div class="card">
    <div class="card-head"><h3>审计记录</h3><span class="sub">最近 ${list.length} 条</span></div>
    <table class="grid"><thead><tr>
      <th>时间</th><th>操作人</th><th>动作</th><th>对象</th><th>详情</th><th>结果</th>
    </tr></thead><tbody>${rows}</tbody></table>
  </div>`;
}

// ── 新建任务向导 ────────────────────────────────────────────────────────────
const wizard = {
  step: 1, dsId: '', schema: '', table: '', tables: [],
  timeColumn: '', pkColumn: '', pkType: 'NUMERIC', columns: [],
  retentionDays: 90, chunkSize: 20000, verifyMode: 'SET_DIFF',
  verifySampleSize: 100, cron: '', deleteEnabled: true, enabled: true, name: '',
  coldSchema: '', coldTable: '', preview: null,
};

async function renderWizard() {
  const host = $('#view');
  host.innerHTML = '<div class="empty">加载中…</div>';
  const dsList = (await api('/api/datasources')) || [];
  wizard.dsList = dsList;
  if (!wizard.dsId && dsList.length) wizard.dsId = dsList[0].id;
  const ds = dsList.find((d) => d.id === wizard.dsId);
  if (ds && !wizard.coldSchema) { wizard.coldSchema = ds.coldSchema; wizard.schema = ds.bizSchema; }
  if (ds) wizard.coldTable = wizard.coldTable || '';

  const stepNames = ['选择数据源', '选择源表', '归档列配置', '策略与调度', '计划预览', '确认创建'];
  const steps = stepNames.map((n, i) => {
    const no = i + 1;
    const cls = no === wizard.step ? 'active' : (no < wizard.step ? 'done' : '');
    return `<div class="step ${cls}"><span class="no">${no < wizard.step ? '✓' : no}</span><span class="txt">${n}</span></div>`
      + (no < stepNames.length ? '<span class="step-line"></span>' : '');
  }).join('');

  let body = '';
  if (wizard.step === 1) body = step1(dsList);
  else if (wizard.step === 2) body = step2(ds);
  else if (wizard.step === 3) body = step3();
  else if (wizard.step === 4) body = step4();
  else if (wizard.step === 5) body = step5();
  else body = step6();

  const canNext = canGoNext(wizard.step, dsList);
  host.innerHTML = `
    <div class="steps">${steps}</div>
    <div class="card">${body}
      <div class="wizard-foot">
        ${wizard.step > 1 ? '<button class="btn" id="wiz-prev">上一步</button>' : ''}
        ${wizard.step < 6 ? `<button class="btn btn-primary" id="wiz-next" ${canNext ? '' : 'disabled'}>下一步</button>`
                          : '<button class="btn btn-primary" id="wiz-create">创建任务</button>'}
      </div>
    </div>`;

  $('#wiz-prev') && $('#wiz-prev').addEventListener('click', () => { wizard.step--; renderWizard(); });
  $('#wiz-next') && $('#wiz-next').addEventListener('click', () => nextStep());
  $('#wiz-create') && $('#wiz-create').addEventListener('click', createTask);
  bindWizardEvents();
}

function canGoNext(step, dsList) {
  if (step === 1) return !!wizard.dsId;
  if (step === 2) return !!wizard.table;
  if (step === 3) return !!wizard.timeColumn && !!wizard.pkColumn && wizard.columns.length > 0;
  return true;
}

function step1(dsList) {
  if (!dsList.length) {
    return `<div class="notice danger">尚未配置数据源。请先到「数据源」页面新增一个目标库连接。</div>`;
  }
  return `<div class="card-head"><h3>选择数据源</h3></div>
    <div class="pick-list">${dsList.map((d) => `
      <div class="pick ${d.id === wizard.dsId ? 'selected' : ''}" data-wiz="ds" data-id="${esc(d.id)}">
        <div><div class="nm">${esc(d.name)}</div><div class="mt">${esc(d.jdbcUrl)}</div></div>
        <div class="mt">${esc(d.dbType)}</div>
      </div>`).join('')}</div>`;
}

function step2(ds) {
  const list = wizard.tables;
  return `<div class="card-head"><h3>选择源表</h3><span class="sub">Schema：${esc(wizard.schema || (ds ? ds.bizSchema : ''))}</span></div>
    ${list.length ? `<div class="pick-list">${list.map((t) => `
      <div class="pick ${t.table === wizard.table ? 'selected' : ''}" data-wiz="table"
           data-name="${esc(t.table)}" data-cols="${esc(JSON.stringify(t.columns))}"
           data-pks="${esc(JSON.stringify(t.primaryKeys))}"
           data-ctypes="${esc(JSON.stringify(t.columnTypes || {}))}"
           data-ctime="${esc(JSON.stringify(t.columnIsTime || {}))}">
        <div><div class="nm">${esc(t.table)}</div>
             <div class="mt">${(t.columns || []).length} 列 · 主键 ${esc((t.primaryKeys || []).join(', ') || '无')}</div></div>
        ${t.partitioned ? '<div class="mt">分区表</div>' : ''}
      </div>`).join('')}</div>`
      : '<div class="empty">点击下方按钮加载表清单</div>'}
    <div style="margin-top:14px"><button class="btn" id="wiz-load-tables">加载表清单</button></div>`;
}

function step3() {
  const cols = wizard.tableMeta ? wizard.tableMeta.columns : [];
  const pks = wizard.tableMeta ? wizard.tableMeta.primaryKeys : [];
  // 列类型信息：优先列出 datetime 类型，并标注字符类型列的风险
  const colTypes = (wizard.tableMeta && wizard.tableMeta.columnTypes) || {};
  const colIsTime = (wizard.tableMeta && wizard.tableMeta.columnIsTime) || {};
  const timeCandidates = cols.filter((c) => colIsTime[c]);
  return `<div class="card-head"><h3>归档列配置</h3><span class="sub">源表：${esc(wizard.schema)}.${esc(wizard.table)}</span></div>
    <div class="wizard-grid">
      <label class="field"><span>归档时间列 *（判定数据是否过期）</span>
        <select id="wiz-time">${cols.map((c) => {
          const isTime = colIsTime[c];
          const tag = isTime ? ' ★时间类型' : '';
          return `<option value="${esc(c)}" ${c === wizard.timeColumn ? 'selected' : ''}>${esc(c)}${tag}</option>`;
        }).join('')}</select>
        <small class="hint">★ 标记的是 datetime 类型列，优先选用。字符类型列的时间比较是字典序比较，格式不匹配时会静默搬 0 行。</small></label>
      <label class="field"><span>主键列 *（分片与幂等依据）</span>
        <select id="wiz-pk">${pks.map((c) => `<option value="${esc(c)}" ${c === wizard.pkColumn ? 'selected' : ''}>${esc(c)}</option>`).join('')}</select></label>
      <label class="field"><span>主键类型</span>
        <select id="wiz-pktype">
          <option value="NUMERIC" ${wizard.pkType === 'NUMERIC' ? 'selected' : ''}>数值型</option>
          <option value="STRING" ${wizard.pkType === 'STRING' ? 'selected' : ''}>字符串型</option>
        </select></label>
      <label class="field"><span>参与归档的列</span>
        <input class="input" value="（下方勾选，共 ${wizard.columns.length} 列）" readonly /></label>
      <div class="full">
        <div class="pick-list" style="max-height:260px">${cols.map((c) => `
          <label class="pick" style="cursor:pointer">
            <span class="chk"><input type="checkbox" data-wiz-col="${esc(c)}" ${wizard.columns.includes(c) ? 'checked' : ''} /> ${esc(c)}</span>
            <span class="mt">${esc(colTypes[c] || '')}</span>
          </label>`).join('')}</div>
      </div>
    </div>`;
}

function step4() {
  return `<div class="card-head"><h3>策略与调度</h3></div>
    <div class="wizard-grid">
      <label class="field"><span>任务名称</span><input id="wiz-name" value="${esc(wizard.name)}" placeholder="${esc(wizard.table)} 归档" /></label>
      <label class="field"><span>保留期（天）*</span><input id="wiz-retention" type="number" min="1" value="${wizard.retentionDays}" /></label>
      <label class="field"><span>分片大小（行）*</span><input id="wiz-chunk" type="number" min="1" value="${wizard.chunkSize}" /></label>
      <label class="field"><span>校验模式</span>
        <select id="wiz-verify">
          <option value="SET_DIFF" ${wizard.verifyMode === 'SET_DIFF' ? 'selected' : ''}>双向集合差（推荐）</option>
          <option value="COUNT" ${wizard.verifyMode === 'COUNT' ? 'selected' : ''}>行数比对</option>
          <option value="SAMPLE" ${wizard.verifyMode === 'SAMPLE' ? 'selected' : ''}>抽样逐字段比对</option>
        </select></label>
      <label class="field"><span>冷表 Schema</span><input id="wiz-coldschema" value="${esc(wizard.coldSchema)}" /></label>
      <label class="field"><span>冷表名</span><input id="wiz-coldtable" value="${esc(wizard.coldTable || wizard.table)}" /></label>
      <label class="field full"><span>调度表达式（cron，留空表示仅手动执行）</span>
        <input id="wiz-cron" value="${esc(wizard.cron)}" placeholder="0 0 2 * * ?" /></label>
      <div class="full" style="display:flex;gap:18px">
        <label class="chk"><input type="checkbox" id="wiz-delete" ${wizard.deleteEnabled ? 'checked' : ''} />校验通过后删除热表数据</label>
        <label class="chk"><input type="checkbox" id="wiz-enabled" ${wizard.enabled ? 'checked' : ''} />启用任务</label>
      </div>
    </div>`;
}

function step5() {
  const p = wizard.preview;
  if (!p) return '<div class="empty">正在计算计划…</div>';
  if (p.error) return `<div class="notice danger">计划计算失败：${esc(p.error)}</div>`;
  // 时间列是字符类型时，必须给出醒目告警：
  // 这是「静默搬 0 行」的高发点，不提示就无从察觉
  const strWarn = p.timeColumnIsString
    ? `<div class="notice danger" style="margin-bottom:12px">
         归档时间列 <strong>${esc(wizard.timeColumn)}</strong> 是字符类型（${esc(p.timeColumnType || 'VARCHAR')}）。
         时间比较会退化为字典序比较，格式不匹配时归档会<b>静默搬 0 行</b>（不报错）。
         ${(p.timeColumnCandidates || []).length
            ? '本表可用的时间类型列：' + p.timeColumnCandidates.map(esc).join('、') + '，建议优先选用。'
            : '本表未探测到 datetime 类型的列，请人工确认该列的时间格式。'}
       </div>`
    : '';
  return `<div class="card-head"><h3>计划预览</h3></div>
    ${strWarn}
    ${p.warning ? `<div class="notice">${esc(p.warning)}</div>` : ''}
    ${p.totalChunks === 0 && !p.error
      ? `<div class="notice" style="margin-bottom:12px">
           计划分片数为 <strong>0</strong>：当前保留期（${esc(String(wizard.retentionDays))} 天）内没有数据超过水位线。
           这通常是正常的（数据都还比较新），任务执行会正常结束且不搬移任何行。
         </div>` : ''}
    <dl class="kv">
      <dt>分片方式</dt><dd>${esc(p.shardKeyType)}</dd>
      <dt>分片数量</dt><dd>${fmtNum(p.totalChunks)}</dd>
      <dt>主键</dt><dd>${esc((p.primaryKeys || []).join(', '))}</dd>
      <dt>归档时间列</dt><dd>${esc(wizard.timeColumn)}（${esc(p.timeColumnType || '未知类型')}）</dd>
      <dt>时间列有索引</dt><dd>${p.hasIndexOnTimeColumn ? '是（可按时间分片）' : '否（按主键区间分片）'}</dd>
      <dt>源表为分区表</dt><dd>${p.partitioned ? '是' : '否'}</dd>
      <dt>归档列数</dt><dd>${(p.columns || []).length}</dd>
      <dt>保留期</dt><dd>${esc(String(p.retentionDays != null ? p.retentionDays : wizard.retentionDays))} 天</dd>
      <dt>本次水位线</dt><dd>${esc(p.cutoffTs || '')}（执行时刻 − 保留期）</dd>
    </dl>`;
}

function step6() {
  const ds = (wizard.dsList || []).find((d) => d.id === wizard.dsId);
  return `<div class="card-head"><h3>确认创建</h3></div>
    <dl class="kv">
      <dt>任务名称</dt><dd>${esc(wizard.name || (wizard.table + ' 归档'))}</dd>
      <dt>数据源</dt><dd>${esc(ds ? ds.name : wizard.dsId)}</dd>
      <dt>热表</dt><dd>${esc(wizard.schema)}.${esc(wizard.table)}</dd>
      <dt>冷表</dt><dd>${esc(wizard.coldSchema)}.${esc(wizard.coldTable || wizard.table)}</dd>
      <dt>归档时间列</dt><dd>${esc(wizard.timeColumn)}</dd>
      <dt>主键</dt><dd>${esc(wizard.pkColumn)}（${esc(wizard.pkType)}）</dd>
      <dt>保留期</dt><dd>${wizard.retentionDays} 天（热表只保留最近 ${wizard.retentionDays} 天的数据，更早的搬到冷表）</dd>
      <dt>分片大小</dt><dd>${fmtNum(wizard.chunkSize)} 行</dd>
      <dt>校验模式</dt><dd>${esc(wizard.verifyMode)}</dd>
      <dt>删除热表</dt><dd>${wizard.deleteEnabled ? '是（校验通过后删除）' : '否（仅复制）'}</dd>
      <dt>调度</dt><dd>${esc(wizard.cron || '仅手动执行')}</dd>
    </dl>
    <div class="notice info" style="margin-top:16px">
      冷表结构 = 源表业务列 + ARCHIVE_BATCH_ID + ARCHIVED_AT，主键与源表一致。<br>
      原表结构不会被修改：不使用分区交换、不加标记列、不加时间索引。
    </div>`;
}

function bindWizardEvents() {
  const dsPick = $('[data-wiz="ds"]');
  if (dsPick) {
    $$('[data-wiz="ds"]').forEach((el) => el.addEventListener('click', () => {
      wizard.dsId = el.dataset.id;
      const d = wizard.dsList.find((x) => x.id === wizard.dsId);
      wizard.schema = d.bizSchema;
      wizard.coldSchema = d.coldSchema;
      wizard.tables = [];
      wizard.table = '';
      wizard.tableMeta = null;
      renderWizard();
    }));
  }

  const loadBtn = $('#wiz-load-tables');
  if (loadBtn) loadBtn.addEventListener('click', async () => {
    loadBtn.disabled = true;
    try {
      const list = await api(`/api/datasources/${encodeURIComponent(wizard.dsId)}/tables?schema=${encodeURIComponent(wizard.schema)}`);
      wizard.tables = list;
      renderWizard();
    } catch (e) {
      toast('加载表清单失败：' + e.message, 'err');
      loadBtn.disabled = false;
    }
  });

  $$('[data-wiz="table"]').forEach((el) => el.addEventListener('click', () => {
    wizard.table = el.dataset.name;
    wizard.tableMeta = {
      columns: JSON.parse(el.dataset.cols),
      primaryKeys: JSON.parse(el.dataset.pks),
      columnTypes: JSON.parse(el.dataset.ctypes || '{}'),
      columnIsTime: JSON.parse(el.dataset.ctime || '{}'),
    };
    // 默认选中第一个时间类型列：字符类型列做时间比较是字典序，
    // 选错会静默搬 0 行，优先给 datetime 列
    const timeCols = wizard.tableMeta.columns.filter((c) => wizard.tableMeta.columnIsTime[c]);
    wizard.timeColumn = (timeCols[0] || wizard.tableMeta.columns[0] || '');
    wizard.pkColumn = (wizard.tableMeta.primaryKeys[0]) || wizard.tableMeta.columns[0] || '';
    wizard.columns = wizard.tableMeta.columns.slice();
    wizard.name = '';
    renderWizard();
  }));

  const timeSel = $('#wiz-time');
  if (timeSel) timeSel.addEventListener('change', () => { wizard.timeColumn = timeSel.value; });
  const pkSel = $('#wiz-pk');
  if (pkSel) pkSel.addEventListener('change', () => { wizard.pkColumn = pkSel.value; });
  const pkTypeSel = $('#wiz-pktype');
  if (pkTypeSel) pkTypeSel.addEventListener('change', () => { wizard.pkType = pkTypeSel.value; });

  $$('[data-wiz-col]').forEach((cb) => cb.addEventListener('change', () => {
    const col = cb.dataset.wizCol;
    if (cb.checked) { if (!wizard.columns.includes(col)) wizard.columns.push(col); }
    else wizard.columns = wizard.columns.filter((c) => c !== col);
  }));

  const bind = (sel, key, cast) => {
    const el = $(sel);
    if (el) el.addEventListener('change', () => { wizard[key] = cast ? cast(el.value) : el.value; });
  };
  bind('#wiz-name', 'name');
  bind('#wiz-retention', 'retentionDays', (v) => parseInt(v || '90', 10));
  bind('#wiz-chunk', 'chunkSize', (v) => parseInt(v || '20000', 10));
  bind('#wiz-verify', 'verifyMode');
  bind('#wiz-coldschema', 'coldSchema');
  bind('#wiz-coldtable', 'coldTable');
  bind('#wiz-cron', 'cron');
  const del = $('#wiz-delete');
  if (del) del.addEventListener('change', () => { wizard.deleteEnabled = del.checked; });
  const en = $('#wiz-enabled');
  if (en) en.addEventListener('change', () => { wizard.enabled = en.checked; });
}

async function nextStep() {
  if (wizard.step === 3) {
    wizard.timeColumn = $('#wiz-time').value;
    wizard.pkColumn = $('#wiz-pk').value;
    wizard.pkType = $('#wiz-pktype').value;
    wizard.columns = $$('[data-wiz-col]').filter((c) => c.checked).map((c) => c.dataset.wizCol);
  }
  if (wizard.step === 4) {
    wizard.name = $('#wiz-name').value.trim();
    wizard.retentionDays = parseInt($('#wiz-retention').value || '90', 10);
    wizard.chunkSize = parseInt($('#wiz-chunk').value || '20000', 10);
    wizard.verifyMode = $('#wiz-verify').value;
    wizard.coldSchema = $('#wiz-coldschema').value.trim();
    wizard.coldTable = $('#wiz-coldtable').value.trim();
    wizard.cron = $('#wiz-cron').value.trim();
    wizard.deleteEnabled = $('#wiz-delete').checked;
    wizard.enabled = $('#wiz-enabled').checked;
  }
  if (wizard.step === 5) {
    await loadPreview();
  }
  wizard.step++;
  renderWizard();
}

async function loadPreview() {
  try {
    wizard.preview = await api('/api/tasks/plan-preview', {
      method: 'POST',
      body: JSON.stringify({
        datasourceId: wizard.dsId, schema: wizard.schema, table: wizard.table,
        timeColumn: wizard.timeColumn, pkColumn: wizard.pkColumn,
        pkType: wizard.pkType, chunkSize: wizard.chunkSize,
        // 预览必须带上用户实际选的保留期，否则预览的分片数
        // 与「建完任务真正执行时的分片数」对不上
        retentionDays: wizard.retentionDays,
      }),
    });
  } catch (e) {
    wizard.preview = { error: e.message };
  }
}

async function createTask() {
  try {
    const task = await api('/api/tasks', {
      method: 'POST',
      body: JSON.stringify({
        name: wizard.name || (wizard.table + ' 归档'),
        datasourceId: wizard.dsId,
        hotSchema: wizard.schema,
        hotTable: wizard.table,
        coldSchema: wizard.coldSchema,
        coldTable: wizard.coldTable || wizard.table,
        archiveTimeColumn: wizard.timeColumn,
        retentionDays: wizard.retentionDays,
        pkColumn: wizard.pkColumn,
        pkType: wizard.pkType,
        columns: wizard.columns,
        shardKeyType: 'AUTO',
        chunkSize: wizard.chunkSize,
        verifyMode: wizard.verifyMode,
        verifySampleSize: wizard.verifySampleSize,
        cron: wizard.cron || null,
        deleteEnabled: wizard.deleteEnabled,
        enabled: wizard.enabled,
      }),
    });
    toast('任务已创建：' + task.taskId, 'ok');
    location.hash = '#/tasks';
  } catch (e) {
    toast('创建失败：' + e.message, 'err');
  }
}

// ── 模态与确认 ──────────────────────────────────────────────────────────────
function openModal(title, bodyHtml, buttons) {
  $('#modal-title').textContent = title;
  $('#modal-body').innerHTML = bodyHtml;
  const foot = $('#modal-foot');
  foot.innerHTML = '';
  (buttons || [{ label: '关闭', cls: 'btn' }]).forEach((b) => {
    const btn = document.createElement('button');
    btn.className = b.cls || 'btn';
    btn.textContent = b.label;
    btn.addEventListener('click', async () => {
      if (b.act) {
        let r;
        try {
          r = await b.act();
        } catch (err) {
          // 动作失败必须让用户看见，不能静默吞掉
          toast('操作失败：' + ((err && err.message) || err), 'err');
          return;
        }
        if (r === false) return;
      }
      if (!b.keep) closeModal();
    });
    foot.appendChild(btn);
  });
  $('#modal-layer').classList.remove('hidden');
}

function closeModal() {
  $('#modal-layer').classList.add('hidden');
  $('#modal-body').innerHTML = '';
}

$('#modal-close').addEventListener('click', closeModal);
$('#modal-layer').addEventListener('click', (e) => { if (e.target.id === 'modal-layer') closeModal(); });

/** 危险操作二次确认：必须显式点击确认按钮。 */
function confirmDanger(title, html) {
  return new Promise((resolve) => {
    openModal(title, html, [
      { label: '取消', cls: 'btn', act: () => resolve(false) },
      { label: '我已确认，继续', cls: 'btn btn-danger', act: () => resolve(true) },
    ]);
  });
}

// ── 全局事件委托 ────────────────────────────────────────────────────────────
document.addEventListener('click', async (e) => {
  const btn = e.target.closest('[data-act]');
  if (btn) {
    const act = btn.dataset.act;
    if (act === 'detail') { openTaskDetail(btn.dataset.id); return; }
    if (act === 'task-edit') { openTaskEdit(btn.dataset.id); return; }
    if (act === 'task-del') { deleteTask(btn.dataset.id, btn.dataset.name); return; }
    if (act === 'run') { taskAction(btn.dataset.id, 'run', btn.dataset.name); return; }
    if (act === 'ds-new') { openDataSourceForm(null); return; }
    if (act === 'ds-edit') {
      const ds = (wizard.dsList || []);
      const list = await api('/api/datasources');
      const one = list.find((d) => d.id === btn.dataset.id);
      if (one) openDataSourceForm(one);
      return;
    }
    if (act === 'ds-test') {
      const list = await api('/api/datasources');
      const one = list.find((d) => d.id === btn.dataset.id);
      if (one) testDataSource(one);
      return;
    }
    if (act === 'ds-del') { deleteDataSource(btn.dataset.id, btn.dataset.name); return; }
  }

  const row = e.target.closest('tr[data-task]');
  if (row) { openTaskDetail(row.dataset.task); return; }

  if (e.target.id === 'log-search') {
    logState.taskId = $('#log-task').value;
    logState.level = $('#log-level').value;
    logState.keyword = $('#log-kw').value.trim();
    logState.page = 1;
    await loadLogPage();
    startStream(logState.taskId);
    return;
  }
  if (e.target.id === 'log-purge') {
    const ok = await confirmDanger('清理历史日志',
      '<p>将删除超过保留期的历史日志记录，该操作不可撤销。</p>');
    if (!ok) return;
    try {
      const r = await api('/api/logs/purge', { method: 'POST' });
      toast('已清理 ' + r.deleted + ' 条', 'ok');
      await loadLogPage();
    } catch (err) { toast('清理失败：' + err.message, 'err'); }
    return;
  }
  if (e.target.id === 'log-follow') {
    logState.follow = e.target.checked;
    if (logState.follow) startStream(logState.taskId); else stopStream();
  }
});

// ── 全局错误可见化 ──────────────────────────────────────────────────────────
// 任何未捕获的 JS 异常都要让用户看见：静默失败会让人以为「按钮没反应」。
window.addEventListener('unhandledrejection', (e) => {
  console.error(e.reason);
  const msg = (e.reason && e.reason.message) || String(e.reason || '');
  toast('操作失败：' + msg, 'err');
});
window.addEventListener('error', (e) => {
  console.error(e.error || e.message);
  toast('页面异常：' + ((e.error && e.error.message) || e.message), 'err');
});

// ── 启动 ────────────────────────────────────────────────────────────────────
(function boot() {
  const session = getSession();
  if (!session) { showLogin(); return; }
  api('/api/overview')
    .then((ov) => { showShell(session.user); startStream(); route(ov); })
    .catch(() => { setSession(null); showLogin(); });

  setInterval(() => {
    const d = new Date();
    const p = (n) => String(n).padStart(2, '0');
    $('#clock').textContent = `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
  }, 1000);
})();
