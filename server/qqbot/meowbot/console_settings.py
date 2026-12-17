"""控制台设置页前端脚本（从 console.py 拆出，便于维护与按页演进）。"""

SETTINGS_JS = r"""
(function(){
const $ = (s) => document.querySelector(s);
let SPECS = [], GLOBAL = {}, GROUPS = [], OVERRIDE = {}, CURRENT = '', GROUP_EFFECTIVE = {};
let META = {owner: '', members: [], whitelisted: true};
let GLOBAL_INIT = {};

const esc = (v) => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const modeLabel = (v) => ({off:'关闭', shadow:'影子', on:'开启'}[v] || v || '-');

function specOf(key){ return SPECS.find(s => s.key === key); }
function groupList(){
  const seen = {};
  const out = [];
  (GROUPS || []).forEach(g => { if (g.group && !seen[g.group]) { seen[g.group] = 1; out.push(g); } });
  return out;
}
function knownGroups(){ return groupList().map(g => g.group); }
function gname(openid){ const g = groupList().find(x => x.group === openid); return g ? (g.name || openid.slice(-6)) : (openid ? openid.slice(-6) : '未命名群'); }

/* ---------- 控件 ---------- */

function segmented(spec, value, disabled){
  const opts = spec.choices.map(c =>
    `<button type="button" data-seg="${esc(c)}" class="${String(value)===String(c)?'active':''}" ${disabled?'disabled':''}>${esc(labelOf(spec, c))}</button>`
  ).join('');
  return `<input type="hidden" data-input value="${esc(value ?? '')}">
    <div class="seg" data-segbox>${opts}</div>`;
}
function labelOf(spec, choice){
  if (spec.key === 'auto_answer' || spec.key === 'welcome_reply') return {off:'关闭',shadow:'影子',on:'开启'}[choice] || choice;
  if (spec.key === 'image_reply') return {always:'总是转图',off:'纯文本'}[choice] || choice;
  return choice;
}
function toggle(value, disabled, onText, offText){
  return `<label class="switch"><input type="checkbox" data-input ${value?'checked':''} ${disabled?'disabled':''}>
    <span class="track"></span><span class="sw-label" data-sw-label>${value ? (onText||'开') : (offText||'关')}</span></label>`;
}
function quietPicker(value, disabled){
  const m = String(value || '').match(/^(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})$/);
  const on = !!m;
  return `<div class="fbody" data-quiet>
    <label class="switch"><input type="checkbox" data-quiet-on ${on?'checked':''} ${disabled?'disabled':''}><span class="track"></span></label>
    <input type="time" data-quiet-start value="${esc(m?m[1]:'23:00')}" ${on&&!disabled?'':'disabled'}>
    <span class="muted">至</span>
    <input type="time" data-quiet-end value="${esc(m?m[2]:'08:00')}" ${on&&!disabled?'':'disabled'}>
  </div>`;
}
function groupPicker(value, disabled){
  const items = String(value || '').split(/[,，]/).map(s => s.trim()).filter(Boolean);
  const known = knownGroups();
  const extra = items.filter(x => !known.includes(x));
  const chips = (known.length ? known : []).map(g =>
    `<label class="chip ${items.includes(g)?'checked':''}"><input type="checkbox" data-gpick value="${esc(g)}" ${items.includes(g)?'checked':''} ${disabled?'disabled':''}>${esc(gname(g))}</label>`
  ).join('');
  return `<div class="fbody col">
    <div class="chips">${chips || '<span class="muted">还没有已知群；先用下面的高级输入填 openid</span>'}</div>
    <details class="adv"><summary>手动填 group_openid（高级）</summary>
      <input type="text" class="txt" data-gextra value="${esc(extra.join(','))}" placeholder="逗号分隔；从日志或问答详情里复制" ${disabled?'disabled':''}>
    </details>
  </div>`;
}
function botPicker(value, disabled, withMembers){
  const known = [...(withMembers ? META.members.map(m => ({id:m.user, label:`${m.alias ? m.alias + ' · ' : ''}${String(m.user).slice(-6)} · 最近 ${m.count} 条`})) : []),
                  {id:'B13DB866C00B9114BFD63E0725E6E0DE', label:'Q群管家（默认）'}];
  const inList = known.some(k => k.id === value);
  const opts = ['<option value="">未设置</option>']
    .concat(known.map(k => `<option value="${esc(k.id)}" ${k.id===value?'selected':''}>${esc(k.label)}</option>`))
    .concat(!inList && value ? [`<option value="${esc(value)}" selected>自定义 · ${esc(String(value).slice(-6))}</option>`] : [])
    .join('');
  return `<div class="fbody col">
    <select data-input ${disabled?'disabled':''}>${opts}</select>
    <details class="adv"><summary>手动填作者 openid（高级）</summary>
      <input type="text" class="txt" data-botraw value="${!inList && value ? esc(value) : ''}" placeholder="从群消息日志里复制" ${disabled?'disabled':''}>
    </details>
  </div>`;
}

function control(spec, value, disabled, scope){
  const wide = ['auto_groups','notify_groups','brief_groups','alert_groups','welcome_text','llm_config','model_routes'].includes(spec.key);
  let inner;
  if (spec.key === 'llm_config') inner = llmEditor(value, disabled);
  else if (spec.key === 'model_routes') inner = routesEditor(value, disabled);
  else if (spec.key === 'auto_groups' || spec.key === 'notify_groups' || spec.key === 'brief_groups' || spec.key === 'alert_groups') inner = groupPicker(value, disabled);
  else if (spec.key === 'welcome_bot') inner = botPicker(value, disabled, scope === 'group');
  else if (spec.key === 'auto_quiet' || spec.key === 'notify_quiet') inner = quietPicker(value, disabled);
  else if (spec.kind === 'enum') inner = segmented(spec, value, disabled);
  else if (spec.kind === 'bool') inner = toggle(value, disabled);
  else if (spec.kind === 'int' || spec.kind === 'float') {
    const step = spec.kind === 'float' ? '0.1' : '1';
    inner = `<input type="number" data-input class="txt" value="${value ?? ''}" step="${step}" ${disabled?'disabled':''}>`;
  } else {
    inner = `<input type="text" data-input class="txt" value="${esc(value ?? '')}" ${disabled?'disabled':''}>`;
  }
  return {inner, wide};
}

function fieldHtml(spec, value, scope, inherited){
  const isGroup = scope === 'group';
  const on = isGroup && Object.prototype.hasOwnProperty.call(OVERRIDE, spec.key);
  const disabled = isGroup && !on;
  const {inner, wide} = control(spec, value, disabled, scope);
  const hint = spec.help ? esc(spec.help) : '';
  const range = (spec.kind === 'int' || spec.kind === 'float') && (spec.min !== null || spec.max !== null)
    ? `范围 ${spec.min ?? 0}–${spec.max ?? '∞'}` : '';
  const hintText = isGroup
    ? `继承值：${fmt(spec, inherited)}${range ? '；' + range : ''}`
    : [range, hint].filter(Boolean).join('；');
  return `<div class="field ${wide?'wide':''} ${isGroup?(on?'on':'is-inherited'):''}" data-key="${esc(spec.key)}">
    <div class="fhead"><label>${esc(spec.label)}</label>
      <button type="button" class="ovr" onclick="resetKey('${esc(spec.key)}')" title="退回上一层默认">复位</button>
      ${isGroup ? `<button type="button" class="ovr" data-ovr>${on?'已覆盖':'继承'}</button>` : ''}
    </div>
    <div class="fbody-wrap">${inner}</div>
    <div class="fhint">${hintText}</div>
  </div>`;
}

function fmt(spec, value){
  if (value === '' || value === null || value === undefined) return '空';
  if (spec.kind === 'bool') return value ? '开' : '关';
  if (spec.kind === 'enum') return labelOf(spec, value);
  if (spec.key === 'auto_groups' || spec.key === 'notify_groups') {
    const n = String(value).split(/[,，]/).filter(Boolean).length;
    return n ? `${n} 个群` : '不限';
  }
  if (spec.key === 'welcome_bot') return String(value).slice(-6) || '未设置';
  return String(value);
}

function sectionChips(name, items, values){
  const chips = [];
  const has = k => items.some(s => s.key === k);
  const val = k => (values[k] ?? '');
  if (has('auto_answer')) chips.push(['模式', modeLabel(val('auto_answer'))]);
  if (has('welcome_reply')) chips.push(['欢迎', modeLabel(val('welcome_reply'))]);
  if (has('notify_enabled')) chips.push(['通知', val('notify_enabled') ? '开' : '关']);
  if (has('image_reply')) chips.push(['形态', labelOf(specOf('image_reply')||{key:'image_reply'}, val('image_reply'))]);
  chips.push(['', `${items.length} 项`]);
  return chips.map(([k,v]) => `<span class="tag">${k ? esc(k) + ' ' : ''}${esc(v)}</span>`).join('');
}

function renderForm(container, scope){
  const group = scope === 'group';
  const src = group ? GROUP_EFFECTIVE : GLOBAL;
  const values = {};
  Object.keys(src).forEach(k => values[k] = src[k].value);
  const byGroup = {};
  const order = [];
  SPECS.forEach(spec => {
    if (group && !spec.per_group) return;
    if (!byGroup[spec.group_label]) { byGroup[spec.group_label] = []; order.push(spec.group_label); }
    byGroup[spec.group_label].push(spec);
  });
  container.innerHTML = order.map((name, idx) => {
    const items = byGroup[name];
    const common = items.filter(s => !s.advanced);
    const advanced = items.filter(s => s.advanced);
    const open = idx === 0 ? 'open' : '';
    const fields = a => a.map(spec => fieldHtml(spec, group ? (OVERRIDE[spec.key] ?? values[spec.key]) : values[spec.key], scope, values[spec.key])).join('');
    return `<details class="sect" ${open}>
      <summary><span class="arrow">▶</span><span class="sname">${esc(name)}</span>
        <span class="schips">${sectionChips(name, items, values)}</span></summary>
      <div class="fields">${fields(common)}</div>
      ${advanced.length ? `<details style="margin:8px 14px 12px"><summary class="muted" style="cursor:pointer;font-size:12px">高级设置（${advanced.length} 项）</summary><div class="fields">${fields(advanced)}</div></details>` : ''}
    </details>`;
  }).join('');
  if (container.querySelector('[data-llm]')) llmRender();
}

/* ---------- 读值 ---------- */

function readControl(field, spec){
  if (field.querySelector('[data-routes]')) {
    routesSync();
    return Object.keys(ROUTES).length ? JSON.stringify(ROUTES) : '';
  }
  if (field.querySelector('[data-llm]')) {
    llmSync();
    const hasModel = (LLM.providers || []).some(p => (p.models || []).some(m => m.name));
    return hasModel ? JSON.stringify(LLM) : '';
  }
  const seg = field.querySelector('[data-segbox]');
  if (seg) {
    const hidden = field.querySelector('input[type=hidden][data-input]');
    return hidden ? hidden.value : '';
  }
  if (field.querySelector('[data-quiet]')) {
    const on = field.querySelector('[data-quiet-on]').checked;
    if (!on) return '';
    const a = field.querySelector('[data-quiet-start]').value || '23:00';
    const b = field.querySelector('[data-quiet-end]').value || '08:00';
    return `${a}-${b}`;
  }
  if (field.querySelector('[data-gpick]') || field.querySelector('[data-gextra]')) {
    const picked = Array.from(field.querySelectorAll('[data-gpick]:checked')).map(x => x.value);
    const extra = field.querySelector('[data-gextra]').value.split(/[,，]/).map(s => s.trim()).filter(Boolean);
    return picked.concat(extra.filter(x => !picked.includes(x))).join(',');
  }
  if (field.querySelector('[data-botraw]')) {
    const raw = field.querySelector('[data-botraw]').value.trim();
    if (raw) return raw;
    return field.querySelector('select[data-input]').value;
  }
  const el = field.querySelector('[data-input]');
  if (!el) return '';
  if (el.type === 'checkbox') return el.checked;
  const raw = String(el.value ?? '').trim();
  if (spec.kind === 'int') return raw === '' ? '' : Number(raw);
  if (spec.kind === 'float') return raw === '' ? '' : Number(raw);
  return raw;
}

function collect(container, scope){
  const set = {}, unset = [];
  container.querySelectorAll('.field').forEach(field => {
    const key = field.dataset.key;
    const spec = specOf(key);
    if (!spec) return;
    if (scope === 'group' && !field.classList.contains('on')) {
      unset.push(key);
      return;
    }
    const value = readControl(field, spec);
    if (value === '' || value === null || value === undefined) {
      /* 清空 = 回到继承/默认，显式 unset，避免残留旧覆盖 */
      unset.push(key);
      return;
    }
    if (spec.kind === 'int' || spec.kind === 'float') {
      if (Number.isNaN(value)) throw new Error(`${spec.label} 不是数字`);
      if (spec.min !== null && value < spec.min) throw new Error(`${spec.label} 不能小于 ${spec.min}`);
      if (spec.max !== null && value > spec.max) throw new Error(`${spec.label} 不能大于 ${spec.max}`);
    }
    set[key] = value;
  });
  return {set, unset};
}

/* ---------- 保存 ---------- */

async function post(body){
  const r = await fetch('/api/settings', {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'X-Requested-With': 'meow'},
    body: JSON.stringify(body)
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || ('HTTP ' + r.status));
  return data;
}

async function saveGlobal(){
  const msg = $('#g-msg');
  msg.textContent = '';
  try {
    const {set, unset} = collect($('#global-form'), 'global');
    const changedSet = {}, changedUnset = [];
    Object.keys(set).forEach(k => {
      const init = GLOBAL_INIT[k];
      if (String(set[k]) !== String(init)) changedSet[k] = set[k];
    });
    unset.forEach(k => { if (GLOBAL_INIT[k] !== '' && GLOBAL_INIT[k] !== undefined) changedUnset.push(k); });
    if (!Object.keys(changedSet).length && !changedUnset.length) { msg.textContent = '没有改动'; return; }
    await post({scope: 'global', set: changedSet, unset: changedUnset});
    msg.textContent = '已保存';
    await loadAll(true);
  } catch (e) { msg.textContent = '失败：' + e.message; }
}

async function saveGroup(){
  const msg = $('#grp-msg');
  msg.textContent = '';
  try {
    const {set, unset} = collect($('#group-form'), 'group');
    if (!CURRENT) return;
    await post({scope: 'group', group: CURRENT, set, unset});
    await pickGroup(CURRENT, true);
    $('#grp-msg').textContent = '已保存';
  } catch (e) { msg.textContent = '失败：' + e.message; }
}

async function clearGroup(){  if (!CURRENT) return;
  if (!confirm('清除本群全部覆盖，回到全局默认？')) return;
  try {
    await post({scope: 'group', group: CURRENT, reset: true});
    $('#grp-msg').textContent = '已清除';
    await pickGroup(CURRENT, true);
  } catch (e) { $('#grp-msg').textContent = '失败：' + e.message; }
}

async function saveOwner(){
  try {
    const owner = $('#owner-sel').value;
    await post({scope: 'owner', group: CURRENT, owner});
    META.owner = owner;
    await loadAll(true);
    $('#owner-msg').textContent = '已保存';
  } catch (e) { $('#owner-msg').textContent = '失败：' + e.message; }
}

async function resetKey(key){
  try {
    await postAction('settings.reset', {key, group: CURRENT || ''});
    toast('已复位 ' + key);
    if (CURRENT) await pickGroup(CURRENT, true); else await loadAll(true);
  } catch(e){ toast('复位失败：' + e.message, true); }
}
let PENDING_IMPORT = null;
async function importConfig(file){
  if (!file) return;
  try {
    const text = await file.text();
    PENDING_IMPORT = JSON.parse(text);
    const d = await postAction('settings.import', {data: PENDING_IMPORT, dry_run: true});
    const rows = (d.changes || []).map(x => `<tr><td>${esc(x.group ? '群 ' + String(x.group).slice(-6) : '全局')}</td><td><b>${esc(x.key)}</b></td><td class="mono-wrap">${esc(String(x.old ?? '').slice(0,80) || '空')}</td><td class="mono-wrap">${esc(String(x.new ?? '').slice(0,80) || '空')}</td></tr>`).join('');
    const skipped = (d.skipped || []).length;
    drawerOpen(`
      <p class="muted">将应用 ${d.applied} 项，实际变化 ${(d.changes || []).length} 项${skipped ? `，跳过 ${skipped} 项` : ''}。确认后立即写入。</p>
      ${rows ? `<table><tr><th>范围</th><th>字段</th><th>当前</th><th>导入后</th></tr>${rows}</table>` : '<p class="muted">没有实际变化。</p>'}
      <div class="row" style="margin-top:12px;display:flex;gap:8px">
        <button class="btn primary" onclick="applyImport()">确认导入</button>
        <button class="btn ghost" onclick="drawerClose()">取消</button>
      </div>`, '导入预览');
  } catch(e){ toast('导入失败：' + e.message, true); }
}
async function applyImport(){
  if (!PENDING_IMPORT) return;
  try {
    const d = await postAction('settings.import', {data: PENDING_IMPORT});
    PENDING_IMPORT = null;
    drawerClose();
    toast(`已导入 ${d.applied} 项` + (d.skipped && d.skipped.length ? `，跳过 ${d.skipped.length}` : ''));
    await loadAll(true);
  } catch(e){ toast('导入失败：' + e.message, true); }
}
async function restoreAudit(id){
  if (!confirm('把这一项恢复成变更前的值？')) return;
  try {
    const d = await postAction('settings.restore', {id});
    toast(d.ok ? '已恢复' : '没有可恢复的旧值', !d.ok);
    await loadAll(true);
    loadAudit();
  } catch(e){ toast('恢复失败：' + e.message, true); }
}
async function loadAudit(){
  const box = document.getElementById('audit-list');
  if (!box) return;
  try {
    const r = await fetch('/api/settings/history?limit=30');
    const rows = await r.json();
    box.innerHTML = rows.length ? rows.map(x => `<div class="row" style="display:flex;gap:8px;font-size:12px;padding:4px 0;border-bottom:1px dashed var(--line);align-items:center">
      <span class="muted">${esc(x.ts_text)}</span>
      <span>${esc(x.group ? '群 ' + String(x.group).slice(-6) : '全局')}</span>
      <b>${esc(x.key)}</b>
      <span class="muted" style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(String(x.old || '空').slice(0,60))} → ${esc(String(x.new || '空').slice(0,60))}</span>
      <span class="muted">${esc(x.by || '-')}</span>
      ${x.old ? `<button class="btn ghost sm" onclick="restoreAudit(${Number(x.id)})">恢复</button>` : ''}
    </div>`).join('') : '<span class="muted">暂无变更记录</span>';
  } catch(e){ box.innerHTML = '<span class="err">读取失败</span>'; }
}
function whitelistList(){
  const raw = String((GLOBAL['auto_groups'] || {}).value || '');
  return raw.split(/[,，]/).map(s => s.trim()).filter(Boolean);
}
async function setWhitelist(list){
  const keep = CURRENT;
  await post({scope: 'global', set: {auto_groups: list.join(',')}});
  await loadAll(true, false);
  if (keep) await pickGroup(keep);
}
async function addWhitelist(){
  try { const list = whitelistList(); if (!list.includes(CURRENT)) list.push(CURRENT); await setWhitelist(list); $('#wl-note').textContent = '已加入白名单'; }
  catch (e) { $('#wl-note').textContent = '失败：' + e.message; }
}
async function removeWhitelist(){
  try { await setWhitelist(whitelistList().filter(g => g !== CURRENT)); $('#wl-note').textContent = '已移出白名单'; }
  catch (e) { $('#wl-note').textContent = '失败：' + e.message; }
}

/* ---------- 加载与交互 ---------- */

async function loadAll(keepGroup, rerenderGroup){
  const r = await fetch('/api/settings');
  const data = await r.json();
  SPECS = data.schema || [];
  GLOBAL = data.global || {};
  GROUPS = data.groups || [];
  GLOBAL_INIT = {};
  Object.keys(GLOBAL).forEach(k => GLOBAL_INIT[k] = GLOBAL[k].value);
  renderForm($('#global-form'), 'global');
  renderGroupList();
  const target = (keepGroup && CURRENT) || (groupList()[0] && groupList()[0].group) || '';
  if (target) await pickGroup(target, rerenderGroup === true);
  loadAudit();
}

function renderGroupList(){
  const list = groupList();
  $('#glist').innerHTML = list.length ? list.map(g => {
    const mode = g.whitelisted === false ? '白名单外' : modeLabel(g.effective || g.mode);
    return `<button type="button" class="gitem ${g.group===CURRENT?'active':''}" data-group="${esc(g.group)}">
      <span class="gname">${esc(g.name || g.group.slice(-6))}</span>
      <span class="gmeta"><span class="badge ${g.whitelisted===false?'muted':'blue'}">${esc(mode)}</span>
      <span>今日 ${g.today_sent ?? 0}</span><span>覆盖 ${g.overrides ?? 0}</span></span>
    </button>`;
  }).join('') : '<p class="muted">还没有已知群。</p>';
}

async function pickGroup(group, force){
  if (!group) return;
  CURRENT = group;
  renderGroupList();
  const r = await fetch('/api/settings?group=' + encodeURIComponent(group));
  const data = await r.json();
  OVERRIDE = data.override || {};
  GROUP_EFFECTIVE = data.group || GLOBAL;
  META = {owner: data.owner || '', members: data.members || [], whitelisted: data.whitelisted !== false};
  const name = gname(group);
  $('#g-title').textContent = name;
  $('#g-openid').textContent = group;
  $('#g-openid').dataset.value = group;
  $('#g-mode').textContent = '模式 ' + modeLabel((GROUP_EFFECTIVE['auto_answer'] || {}).value || 'off');
  $('#g-mode').className = 'pill ' + (((GROUP_EFFECTIVE['auto_answer'] || {}).value) === 'on' ? 'ok' : (((GROUP_EFFECTIVE['auto_answer'] || {}).value) === 'shadow' ? 'warn' : ''));
  $('#g-wl').textContent = META.whitelisted ? '已在白名单' : '不在白名单';
  $('#g-wl').className = 'pill ' + (META.whitelisted ? 'ok' : 'off');
  $('#wl-note').textContent = META.whitelisted
    ? '本群在自动答疑白名单里，下面的模式与阈值生效。'
    : '本群不在白名单：自动答疑不会运行。点「加入白名单」后才开始生效。';
  $('#wl-add').style.display = META.whitelisted ? 'none' : '';
  $('#wl-del').style.display = META.whitelisted ? '' : 'none';
  const sel = $('#owner-sel');
  sel.innerHTML = '<option value="">未设置</option>' + META.members.map(m =>
    `<option value="${esc(m.user)}" ${m.user===META.owner?'selected':''}>${esc((m.alias ? m.alias + ' · ' : '') + String(m.user).slice(-6))} · 最近 ${m.count} 条</option>`
  ).join('') + (META.owner && !META.members.some(m => m.user === META.owner)
    ? `<option value="${esc(META.owner)}" selected>自定义 · ${esc(META.owner.slice(-6))}</option>` : '');
  sel.value = META.owner;
  $('#owner-msg').textContent = '';
  $('#grp-msg').textContent = '';
  renderForm($('#group-form'), 'group');
  if (force) { /* 重新渲染即刷新 */ }
}

/* 覆盖开关 + 分段控件 + 时段开关，事件委托 */
document.addEventListener('click', (e) => {
  const ovr = e.target.closest('[data-ovr]');
  if (ovr) {
    const field = ovr.closest('.field');
    const key = field.dataset.key;
    const spec = specOf(key);
    const on = field.classList.toggle('on');
    field.classList.toggle('is-inherited', !on);
    ovr.textContent = on ? '已覆盖' : '继承';
    if (!on && key in OVERRIDE) {
      fetch('/api/settings', {method:'POST', headers:{'Content-Type':'application/json','X-Requested-With':'meow'},
        body: JSON.stringify({scope:'group', group:CURRENT, unset:[key]})}).then(() => { delete OVERRIDE[key]; });
    }
    field.querySelectorAll('input,select,button').forEach(el => {
      if (el.matches('[data-seg]') || el.hasAttribute('data-ovr')) return;
      el.disabled = !on;
    });
    field.querySelectorAll('[data-seg]').forEach(b => { b.disabled = !on; });
    const quiet = field.querySelector('[data-quiet-on]');
    if (quiet) {
      const start = field.querySelector('[data-quiet-start]');
      const end = field.querySelector('[data-quiet-end]');
      const qon = quiet.checked;
      start.disabled = !on || !qon; end.disabled = !on || !qon;
    }
    return;
  }
  const seg = e.target.closest('[data-seg]');
  if (seg && !seg.disabled) {
    const box = seg.closest('[data-segbox]');
    box.querySelectorAll('[data-seg]').forEach(b => b.classList.remove('active'));
    seg.classList.add('active');
    const hidden = seg.closest('.field').querySelector('input[type=hidden][data-input]');
    if (hidden) hidden.value = seg.dataset.seg;
    return;
  }
  const chip = e.target.closest('.chip');
  if (chip && chip.querySelector('input')) {
    /* label 原生就会切换 checkbox，这里不再手动切，避免双跳 */
    return;
  }
  const copy = e.target.closest('[data-copy]');
  if (copy) { copyText(copy.dataset.copy); return; }
  const gitem = e.target.closest('.gitem');
  if (gitem) { pickGroup(gitem.dataset.group); return; }
});

document.addEventListener('change', (e) => {
  const cb = e.target;
  if (cb.matches('[data-quiet-on]')) {
    const field = cb.closest('.field');
    const on = field.classList.contains('on');
    field.querySelector('[data-quiet-start]').disabled = !on || !cb.checked;
    field.querySelector('[data-quiet-end]').disabled = !on || !cb.checked;
  }
  if (cb.matches('.switch input[type=checkbox]') && cb.dataset.input !== undefined) {
    const label = cb.closest('.switch').querySelector('[data-sw-label]');
    if (label) label.textContent = cb.checked ? '开' : '关';
  }
  if (cb.matches('[data-gpick]')) {
    cb.closest('.chip').classList.toggle('checked', cb.checked);
  }
});

document.addEventListener('DOMContentLoaded', () => {
  if ($('#global-form')) loadAll().catch(e => { $('#global-form').textContent = '加载失败：' + e.message; });
});
if (document.readyState !== 'loading' && $('#global-form')) loadAll().catch(e => { $('#global-form').textContent = '加载失败：' + e.message; });

/* 行内事件只能拿到全局函数，这里显式导出 */
/* ---------- 模型场景路由（结构化编辑） ---------- */
let ROUTES = {chat:'', image:'', judge:'', rewrite:'', gate:''};
function routesNormalize(raw){
  const out = {chat:'', image:'', judge:'', rewrite:'', gate:''};
  let data = {};
  if (raw) { try { data = typeof raw === 'string' ? JSON.parse(raw) : raw; } catch(e) { data = {}; } }
  if (data && typeof data === 'object') {
    Object.keys(data).forEach(k => { if (String(data[k] || '').trim()) out[k] = String(data[k]).trim(); });
  }
  return out;
}
function routesEditor(value, disabled){
  ROUTES = routesNormalize(value);
  const names = [];
  (LLM.providers || []).forEach(p => (p.models || []).forEach(m => { if (m.name && !names.includes(m.name)) names.push(m.name); }));
  const labels = {chat:'日常问答', image:'看图问答', gate:'自动答门卫', judge:'语义复核', rewrite:'查询改写'};
  const opts = names.map(n => `<option value="${esc(n)}"></option>`).join('');
  return `<div class="fbody col" data-routes>
    <datalist id="llm-route-models">${opts}</datalist>
    <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:8px">
      ${Object.keys(labels).map(k => `<label class="muted" style="font-size:12px">${labels[k]}
        <input class="txt" list="llm-route-models" data-route="${k}" value="${esc(ROUTES[k] || '')}" placeholder="留空=按链路顺序" ${disabled?'disabled':''} style="width:100%;margin-top:3px">
      </label>`).join('')}
    </div>
    <span class="muted" style="font-size:11px">只调整该场景的首选模型；不可用时仍按上面的模型降级链路继续。</span>
  </div>`;
}
function routesSync(){
  document.querySelectorAll('[data-route]').forEach(el => {
    const key = el.dataset.route;
    ROUTES[key] = String(el.value || '').trim();
  });
  Object.keys(ROUTES).forEach(k => { if (!ROUTES[k]) delete ROUTES[k]; });
}

/* ---------- LLM 多提供商编辑 ---------- */
let LLM = {strategy:'provider_first', providers:[]};

function llmNormalize(raw){
  let data = {strategy:'provider_first', providers:[]};
  if (raw) {
    try { data = typeof raw === 'string' ? JSON.parse(raw) : raw; } catch(e){ data = {}; }
  }
  data.strategy = data.strategy === 'model_first' ? 'model_first' : 'provider_first';
  data.providers = (data.providers || []).map(p => ({
    name: p.name || '', base_url: p.base_url || '', api_key: p.api_key || '',
    timeout: Number(p.timeout || 60),
    models: (p.models || []).map(m => ({name:m.name || '', max_tokens:Number(m.max_tokens || 2000), enabled:m.enabled !== false}))
  }));
  return data;
}
function llmEditor(value, disabled){
  LLM = llmNormalize(value);
  return `<div class="fbody col" data-llm data-disabled="${disabled?1:0}">
    <div class="frow" style="align-items:center;gap:8px">
      <span class="muted" style="font-size:12px">降级策略</span>
      <select data-llm-strategy ${disabled?'disabled':''} onchange="llmStrategy()">
        <option value="provider_first" ${LLM.strategy==='provider_first'?'selected':''}>先用完一个提供商的所有模型</option>
        <option value="model_first" ${LLM.strategy==='model_first'?'selected':''}>同模型跨提供商轮换</option>
      </select>
      <span class="muted" style="font-size:11px">留空=沿用 .env 单模型</span>
    </div>
    <div id="llm-list"></div>
    <div class="llm-tools">
      <button type="button" class="btn sm" ${disabled?'disabled':''} onclick="llmAddProvider()">+ 提供商</button>
      <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmClear()">清空（回到 .env）</button>
    </div>
  </div>`;
}
function llmRender(){
  const box = document.getElementById('llm-list');
  if (!box) return;
  const disabled = box.closest('[data-llm]').dataset.disabled === '1';
  if (!LLM.providers.length) {
    box.innerHTML = '<p class="muted" style="margin:6px 0">还没有面板配置：当前直接用 .env 的 base_url / key / model。点「+ 提供商」开始。</p>';
    return;
  }
  box.innerHTML = LLM.providers.map((p, pi) => `
    <div class="llm-card">
      <div class="lh">
        <input class="txt" data-llm-p="name" data-i="${pi}" value="${esc(p.name)}" placeholder="名称，如 主站 / 备用" ${disabled?'disabled':''}>
        <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmMove(${pi},-1)">↑</button>
        <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmMove(${pi},1)">↓</button>
        <button type="button" class="btn danger sm" ${disabled?'disabled':''} onclick="llmDelProvider(${pi})">删除</button>
      </div>
      <div class="frow" style="display:flex;gap:6px;flex-wrap:wrap">
        <input class="txt grow" data-llm-p="base_url" data-i="${pi}" value="${esc(p.base_url)}" placeholder="https://api.example.com/v1" ${disabled?'disabled':''} style="flex:1;min-width:220px">
        <input class="txt" type="password" data-llm-p="api_key" data-i="${pi}" value="${esc(p.api_key)}" placeholder="API Key" ${disabled?'disabled':''} style="flex:1;min-width:180px">
        <input class="txt" type="number" data-llm-p="timeout" data-i="${pi}" value="${p.timeout}" title="超时秒" ${disabled?'disabled':''} style="width:74px">
      </div>
      <div style="margin-top:8px">
        ${p.models.map((m, mi) => `
          <div class="llm-model">
            <input class="txt" data-llm-m="name" data-i="${pi}" data-j="${mi}" value="${esc(m.name)}" placeholder="模型名，如 gpt-4o-mini" ${disabled?'disabled':''}>
            <input class="txt" type="number" data-llm-m="max_tokens" data-i="${pi}" data-j="${mi}" value="${m.max_tokens}" title="max_tokens" ${disabled?'disabled':''}>
            <label class="chk"><input type="checkbox" data-llm-m="enabled" data-i="${pi}" data-j="${mi}" ${m.enabled?'checked':''} ${disabled?'disabled':''}>启用</label>
            <button type="button" class="btn danger sm" ${disabled?'disabled':''} onclick="llmDelModel(${pi},${mi})">×</button>
          </div>`).join('')}
        <div class="llm-tools">
          <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmAddModel(${pi})">+ 模型</button>
          <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmTest(${pi},this)">测试连通</button>
          <span class="muted" style="font-size:11px">顺序即降级顺序</span>
        </div>
      </div>
    </div>`).join('');
}
function llmSync(){
  const box = document.getElementById('llm-list');
  if (!box) return;
  box.querySelectorAll('[data-llm-p]').forEach(el => {
    const i = Number(el.dataset.i);
    if (!LLM.providers[i]) return;
    const key = el.dataset.llmP;
    LLM.providers[i][key] = key === 'timeout' ? Number(el.value || 60) : el.value;
  });
  box.querySelectorAll('[data-llm-m]').forEach(el => {
    const i = Number(el.dataset.i), j = Number(el.dataset.j);
    const m = (LLM.providers[i] || {}).models?.[j];
    if (!m) return;
    const key = el.dataset.llmM;
    if (key === 'enabled') m.enabled = el.checked;
    else if (key === 'max_tokens') m.max_tokens = Number(el.value || 2000);
    else m.name = el.value;
  });
}
function llmStrategy(){ llmSync(); LLM.strategy = document.querySelector('[data-llm-strategy]').value; }
function llmAddProvider(){ llmSync(); LLM.providers.push({name:'', base_url:'', api_key:'', timeout:60, models:[{name:'', max_tokens:2000, enabled:true}]}); llmRender(); }
function llmDelProvider(i){ llmSync(); LLM.providers.splice(i,1); llmRender(); }
function llmMove(i, d){ llmSync(); const j=i+d; if(j<0||j>=LLM.providers.length) return; const t=LLM.providers[i]; LLM.providers[i]=LLM.providers[j]; LLM.providers[j]=t; llmRender(); }
function llmAddModel(i){ llmSync(); LLM.providers[i].models.push({name:'', max_tokens:2000, enabled:true}); llmRender(); }
function llmDelModel(i,j){ llmSync(); LLM.providers[i].models.splice(j,1); llmRender(); }
function llmClear(){ if(!confirm('清空面板配置，回到 .env 单模型？')) return; LLM={strategy:'provider_first',providers:[]}; llmRender(); }
async function llmTest(i, btn){
  llmSync();
  const p = LLM.providers[i];
  const model = (p.models.find(m => m.name) || {}).name || '';
  btn.disabled = true; btn.textContent = '测试中…';
  try {
    const d = await postAction('llm.test', {base_url:p.base_url, api_key:p.api_key, model, timeout:8});
    if (!d.ok) throw new Error(d.error || '失败');
    toast(d.models && d.models.length ? `连通，模型 ${d.models.length} 个` : '连通');
  } catch(e){ toast('不通：' + e.message, true); }
  btn.disabled = false; btn.textContent = '测试连通';
}

/* 系统页的附加信息在 PAGE_JS 之后才可用，放到这里避免内联脚本先跑。 */
if (document.getElementById('sys-extra')) sysInfo();

window.saveGlobal = saveGlobal;
window.saveGroup = saveGroup;
window.clearGroup = clearGroup;
window.saveOwner = saveOwner;
window.addWhitelist = addWhitelist;
window.removeWhitelist = removeWhitelist;
/* 生成 HTML 里的 onclick/onchange 只能看到全局函数；IIFE 内的必须显式导出。 */
window.resetKey = resetKey;
window.importConfig = importConfig;
window.applyImport = applyImport;
window.restoreAudit = restoreAudit;
window.loadAudit = loadAudit;
window.llmStrategy = llmStrategy;
window.llmAddProvider = llmAddProvider;
window.llmDelProvider = llmDelProvider;
window.llmMove = llmMove;
window.llmAddModel = llmAddModel;
window.llmDelModel = llmDelModel;
window.llmClear = llmClear;
window.llmTest = llmTest;
})();
"""


