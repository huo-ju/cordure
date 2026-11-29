import { Drafts } from './drafts.mjs';
import { ContentViewer, downloadText } from './content-viewer.mjs';

const $ = id => document.getElementById(id);
const state = {
  view: sessionStorage.getItem('cordure.view') || 'chat',
  store: null, epoch: 0, session: null, sessions: [], sessionCursor: null, sessionEnd: null,
  host: null, connected: false, generation: null, transcript: null, entries: [], before: null,
  cursor: 0, jobs: [], jobCursor: null, jobPages: 1, job: null, jobId: null, outputOffset: 1, outputNext: null,
  platform: null, runtime: null, posting: false, stream: null, draft: '', draftRequest: null, outputAvailable: false,
};
const fragment = new URLSearchParams(location.hash.slice(1));
let token = fragment.get('connect') || sessionStorage.getItem('cordure.connection');
if (fragment.has('connect')) {
  sessionStorage.setItem('cordure.connection', token);
  history.replaceState(null, '', location.pathname);
}
const labels = {
  running: '运行中', starting: '正在启动', stopping: '正在停止', stopped: '已停止', failed: '失败',
  completed: '已完成', cancelled: '已取消', interrupted: '已中断', unknown: '结果未知', queued: '等待执行',
  idle: '空闲', 'awaiting-model': '等待模型', 'awaiting-tool': '执行工具', 'ready-model': '准备模型请求',
  'ready-tool': '准备工具调用', finishing: '正在结算', incomplete: '未完成', paused: '已暂停',
};
const label = value => labels[value] || value || '—';
const running = () => state.host?.state === 'running';
const recordsMode = () => state.host?.mode === 'records' || state.host?.info?.mode === 'records';
const ready = () => running() && state.connected && (recordsMode() || Boolean(state.store)) && (state.host?.info?.['store/id'] || null) === state.store;
const writable = () => ready() && !recordsMode();
const controlSession = () => state.session === 'workbench-control';
const uid = prefix => `${prefix}-${crypto.randomUUID()}`;
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const pretty = value => typeof value === 'string' ? value : JSON.stringify(value, null, 2);
const context = () => ({ store: state.store, epoch: state.epoch, generation: state.generation });
const current = scope => scope.store === state.store && scope.epoch === state.epoch;
function assertCurrent(scope) {
  if (!current(scope)) { const error = new Error('连接已变更。'); error.stale = true; throw error; }
}
function stored(name, store = state.store) { return store ? sessionStorage.getItem(`cordure.${store}.${name}`) : null; }
function save(name, value, store = state.store) {
  if (!store) throw new Error('尚未取得数据目录身份。');
  const key = `cordure.${store}.${name}`;
  if (value === null) sessionStorage.removeItem(key); else sessionStorage.setItem(key, value);
}
const savedJson = (name, store = state.store) => JSON.parse(stored(name, store) || 'null');
const legacyPending = () => JSON.parse(sessionStorage.getItem('cordure.pending-request') || 'null');
const contentViewer = new ContentViewer($('content-dialog'));
let draftStatus = 'unbound';
const drafts = new Drafts(model => {
  draftStatus = model.status;
  if ($('message').value !== model.value.text) $('message').value = model.value.text;
  $('input-mode').value = model.value.mode;
  $('draft-status').textContent = {
    unbound: '连接后可编辑草稿',
    conflict: '另一标签页已更改此草稿。当前文字已保留，请选择使用哪份。',
    'tab-only': '浏览器未能长期保存草稿；目前仅保存在此标签页。',
    unsaved: '草稿尚未保存，请复制文字备份后重试。',
    saved: model.value.text ? '草稿已保存在此浏览器' : '草稿按会话自动保存',
  }[model.status];
  $('draft-status').classList.toggle('draft-warning', ['conflict', 'tab-only', 'unsaved'].includes(model.status));
  $('draft-conflict').hidden = model.status !== 'conflict';
  $('retry-draft').hidden = !['tab-only', 'unsaved'].includes(model.status);
  $('discard-draft').hidden = !model.value.text && !model.value.title;
  controls();
}, () => renderDrafts());
function acknowledgeDraft(request) { drafts.acknowledge(request.store, request.params.session, request.draftRevision); }

const renderedLists = new WeakMap();
function reconcileList(element, items, key, signature, create, update = () => {}, scope = `${state.epoch}:${sessionVersion}`) {
  const previous = renderedLists.get(element);
  const old = previous?.scope === scope ? previous.items : new Map(), next = new Map();
  const nodes = [];
  for (const item of items) {
    const id = key(item), value = signature(item), cached = old.get(id);
    const child = cached?.value === value ? cached.node : create(item, cached?.node);
    update(child, item);
    if (cached?.node !== child && cached?.node.parentNode === element) cached.node.replaceWith(child);
    nodes.push(child);
    next.set(id, { value, node: child });
  }
  const keep = new Set(nodes);
  for (const child of [...element.childNodes]) if (!keep.has(child)) child.remove();
  let cursor = element.firstChild;
  for (const child of nodes) {
    if (child === cursor) cursor = cursor.nextSibling; else element.insertBefore(child, cursor);
  }
  renderedLists.set(element, { scope, items: next });
}
function renderDrafts() {
  const items = state.store && !recordsMode() ? drafts.list(state.store) : [];
  $('draft-section').hidden = !items.length;
  reconcileList($('draft-sessions'), items, item => item.session, item => item.title,
    item => action(`草稿 · ${item.title}`, () => selectSession(item.session), 'session-item'),
    (button, item) => { const active = String(item.session === state.session); if (button.getAttribute('aria-current') !== active) button.setAttribute('aria-current', active); }, String(state.epoch));
}

function node(tag, className, text) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}
function action(text, handler, className = 'quiet-button') {
  const scope = context();
  const button = node('button', className, text);
  button.type = 'button';
  button.addEventListener('click', () => guard(() => { assertCurrent(scope); return handler(scope); }));
  return button;
}
function notice(message, error = false) {
  $('notice').textContent = message;
  $('notice').className = `notice${error ? ' error' : ''}`;
  $('notice').hidden = !message;
}
async function guard(fn) {
  try { return await fn(); } catch (error) { if (!error.stale) notice(error.message, true); }
}
async function api(path, value, scope = context()) {
  const response = await fetch(`/api/${path}`, {
    method: value === undefined ? 'GET' : 'POST',
    headers: { Authorization: `Bearer ${token}`, ...(scope.store ? { 'X-Cordure-Store': scope.store } : {}), ...(scope.generation ? { 'X-Cordure-Host': scope.generation } : {}), ...(value === undefined ? {} : { 'Content-Type': 'application/json' }) },
    ...(value === undefined ? {} : { body: JSON.stringify(value) }),
  });
  const result = await response.json();
  if (!response.ok) {
    const error = new Error(result.error?.message || `请求失败 (${response.status})`);
    error.code = result.error?.code;
    error.uncertain = response.status >= 500;
    throw error;
  }
  return result;
}
async function rpc(method, params = {}, scope = context()) {
  assertCurrent(scope);
  if (!ready()) throw new Error('请先连接宿主。');
  let value;
  try { value = await api('rpc', { jsonrpc: '2.0', id: uid('request'), method, params }, scope); }
  catch (error) { assertCurrent(scope); throw error; }
  assertCurrent(scope);
  if (value.error) {
    const error = new Error(value.error.data?.code ? `${value.error.message} · ${value.error.data.code}` : value.error.message);
    error.code = value.error.data?.code;
    error.rpcCode = value.error.code;
    throw error;
  }
  return value.result;
}
function renderPending() {
  const request = savedJson('pending-request'), legacy = legacyPending();
  $('uncertain').hidden = !request && !legacy;
  $('uncertain-text').textContent = request && recordsMode()
    ? '只读模式不会重试未确认请求。可查看原请求，并在会话详情中核对操作记录。' : request
    ? '当前数据目录有一项请求尚未确认。先核对收据，再决定是否重试。'
    : '旧版请求未记录所属数据目录。请查看原请求并核对原会话的操作记录。';
  $('retry-pending').textContent = request ? recordsMode() ? '查看未确认请求' : '核对并重试' : '查看旧请求';
  $('retry-pending').disabled = Boolean(request) && !ready();
}
function pendingRequest(value, store = state.store) {
  save('pending-request', value ? JSON.stringify(value) : null, store);
  renderPending();
}
async function mutation(method, params, existing = null, scope = context(), draftRevision = null) {
  assertCurrent(scope);
  if (!writable()) throw new Error('当前连接不能执行操作，请使用执行模式。');
  if (existing && existing.store !== scope.store) throw new Error('该请求属于另一数据目录，请连接原工作区后核对。');
  if (!existing && stored('pending-request')) {
    throw new Error('请先核对上一项未确认的请求。');
  }
  const request = existing || { store: scope.store, method, ...(draftRevision ? { draftRevision } : {}), params: { ...params,
    ...(['session.run', 'session.resume', 'tool.invoke'].includes(method) ? { 'operation-id': uid('operation') } : {}),
    ...(method === 'session.enqueue' ? { 'input-id': uid('input') } : {}),
  } };
  pendingRequest(request, scope.store);
  try {
    const result = await rpc(request.method, request.params, scope);
    acknowledgeDraft(request);
    pendingRequest(null, scope.store);
    return result;
  } catch (error) {
    // Explicit protocol errors are definitive. A disconnected HTTP request may
    // already have been accepted; retain exactly the same retry identity.
    if (!error.stale && !error.code?.startsWith('request/store-') && !error.uncertain && !(error instanceof TypeError)) pendingRequest(null, scope.store);
    throw error;
  }
}
async function retryPending() {
  const scope = context(), request = savedJson('pending-request');
  if (!request) { if (legacyPending()) await inspectJson('旧版未确认请求：仅供核对，不会重发', legacyPending()); return; }
  if (recordsMode()) { await inspectJson('未确认请求 · 只读查看', request); return; }
  if (request.store !== scope.store) throw new Error('请求的数据目录身份不一致，请核对原始操作记录。');
  const id = request.params['operation-id'];
  if (id) {
    try {
      const receipt = await rpc('operation.get', { 'operation-id': id }, scope);
      acknowledgeDraft(request);
      pendingRequest(null, scope.store);
      notice(`已找到原操作：${label(receipt.status)}。`);
      await refreshCurrent();
      return;
    } catch (error) {
      if (error.rpcCode !== -32004) throw error;
    }
  }
  await mutation(request.method, request.params, request, scope);
  notice('已使用原请求身份提交，宿主会检查是否重复。');
  await refreshCurrent();
}

let dialogResolve = null;
function form(title, description, fields = [], submit = '确定') {
  if ($('form-dialog').open) $('form-dialog').close();
  $('dialog-title').textContent = title;
  $('dialog-description').textContent = description;
  $('dialog-submit').textContent = submit;
  $('dialog-fields').replaceChildren();
  for (const field of fields) {
    const wrapper = node('div', 'field');
    const label = node('label', null, field.label);
    let control;
    if (field.options) {
      control = node('select');
      for (const [value, text] of field.options) { const option = node('option', null, text); option.value = value; control.append(option); }
    } else if (field.type === 'textarea') control = node('textarea');
    else { control = node('input'); control.type = field.type || 'text'; }
    control.name = field.name;
    control.id = `dialog-field-${field.name}`;
    label.htmlFor = control.id;
    control.required = field.required !== false;
    if (field.value !== undefined) control.value = field.value;
    if (field.maxLength) control.maxLength = field.maxLength;
    wrapper.append(label, control);
    $('dialog-fields').append(wrapper);
  }
  $('form-dialog').showModal();
  return new Promise(resolve => { dialogResolve = resolve; });
}
$('dialog-form').addEventListener('submit', event => {
  event.preventDefault();
  const value = Object.fromEntries(new FormData(event.currentTarget));
  const resolve = dialogResolve;
  dialogResolve = null;
  $('form-dialog').close();
  resolve?.(value);
});
$('form-dialog').addEventListener('close', () => { dialogResolve?.(null); dialogResolve = null; });
for (const id of ['dialog-close', 'dialog-cancel']) $(id).onclick = () => $('form-dialog').close();

function title() {
  const draft = savedJson('draft-session');
  return state.transcript?.metadata?.title
    || state.sessions.find(item => item['session/id'] === state.session)?.title
    || (draft?.id === state.session && draft.title) || drafts.snapshot()?.title || (controlSession() ? '工作台操作' : state.session) || '新会话';
}
function controls() {
  const enabled = writable(), reader = recordsMode();
  $('new-session').disabled = !enabled;
  $('import-session').disabled = !enabled;
  $('send').disabled = !enabled || state.posting || controlSession() || draftStatus === 'conflict';
  $('message').disabled = !state.store || controlSession() || reader;
  $('input-mode').disabled = !state.store || controlSession() || reader;
  $('composer').hidden = reader;
  if (reader) $('control-info').hidden = true;
  $('send').textContent = state.posting ? '提交中…' : '发送';
  $('resume-session').disabled = !enabled || !state.session || state.posting;
  $('cancel-session').disabled = !enabled || !state.session;
  for (const id of ['rename-session', 'fork-session', 'archive-session']) { $(id).disabled = !enabled || !state.transcript; $(id).hidden = reader; }
  $('export-session').disabled = !ready() || !state.transcript;
  $('start-host').disabled = !state.connected || ['running', 'starting', 'stopping'].includes(state.host?.state);
  $('stop-host').disabled = !ready();
  $('start-host').textContent = reader ? '打开只读连接' : '启动宿主';
  $('stop-host').textContent = reader ? '关闭只读连接' : '停止宿主';
  for (const id of ['new-session', 'import-session', 'start-job', 'cancel-job']) $(id).hidden = reader;
  document.querySelector('[data-view=plugins]').hidden = reader;
  $('readonly-banner').hidden = !reader;
  $('local-mode').textContent = reader ? '只读' : 'LOCAL';
  $('start-job').disabled = !enabled || !state.platform?.enabled;
  $('cancel-job').disabled = !enabled || !['queued', 'running'].includes(state.job?.status);
  $('resume-job').disabled = !enabled || !state.job;
  if (reader) $('resume-job').hidden = true;
  $('view-output').disabled = !ready() || !state.job || !state.outputAvailable;
  renderPending();
}
function showView(view) {
  if (!['chat', 'plugins', 'jobs', 'system'].includes(view)) view = 'chat';
  state.view = view;
  document.querySelector('.workspace').classList.toggle('chat-workspace', view === 'chat');
  sessionStorage.setItem('cordure.view', view);
  document.querySelectorAll('.view').forEach(element => { element.hidden = element.id !== `view-${view}`; });
  document.querySelectorAll('[data-view]').forEach(button => {
    if (button.dataset.view === view) button.setAttribute('aria-current', 'page'); else button.removeAttribute('aria-current');
  });
  $('breadcrumb').replaceChildren(document.createTextNode('工作空间 '), node('span', null, '/'), document.createTextNode({ chat: '对话', plugins: '插件', jobs: '任务与服务', system: '运行状态' }[view]));
  $('sidebar').classList.remove('open');
  $('menu-toggle').setAttribute('aria-expanded', 'false');
  if (ready()) guard(refreshCurrent);
}

let sessionLoad = null, sessionVersion = 0, transcriptRequest = 0, sessionFilterVersion = 0;
function atOrAfter(left, right) {
  // Match SQLite's UTF-8 binary ordering, including non-BMP session ids.
  const a = new TextEncoder().encode(left), b = new TextEncoder().encode(right);
  for (let i = 0; i < Math.min(a.length, b.length); i++) if (a[i] !== b[i]) return a[i] > b[i];
  return a.length >= b.length;
}
async function sessions(more = false) {
  const scope = context(), archived = $('show-archived').checked, filterVersion = sessionFilterVersion;
  const key = `${scope.epoch}:${filterVersion}`;
  if (sessionLoad?.key === key) {
    if (!more) return sessionLoad.promise;
    await sessionLoad.promise;
    assertCurrent(scope);
    if (filterVersion !== sessionFilterVersion) return;
  }
  if (more && !state.sessionCursor) return;
  const load = { key };
  sessionLoad = load;
  $('more-sessions').disabled = true;
  load.promise = (async () => {
    const end = state.sessionEnd;
    let after = more ? state.sessionCursor : '', items = [];
    do {
      const page = await rpc('session.list', { after, limit: 50, 'include-archived': archived }, scope);
      if (filterVersion !== sessionFilterVersion) return;
      items.push(...page.sessions);
      after = page['next-cursor'];
      // Sessions are ordered by id. Retain the entire already loaded range,
      // including when the previous last item has been archived or removed.
      if (more || !end || (items.length && atOrAfter(items.at(-1)['session/id'], end))) break;
    } while (after);
    state.sessions = [...new Map((more ? [...state.sessions, ...items] : items).map(item => [item['session/id'], item])).values()];
    state.sessionCursor = after;
    state.sessionEnd = state.sessions.at(-1)?.['session/id'] || null;
    renderSessions();
  })();
  try { await load.promise; }
  finally { if (sessionLoad === load) { sessionLoad = null; $('more-sessions').disabled = false; } }
}
function renderSessions() {
  $('more-sessions').hidden = !state.sessionCursor;
  reconcileList($('sessions'), state.sessions.length ? state.sessions : [{ empty: true }], item => item['session/id'], item => JSON.stringify([item.title, item.archived, recordsMode()]), item => {
    if (item.empty) return node('p', 'sidebar-muted', recordsMode() ? '此目录没有会话记录。' : '还没有会话。开始一项任务即可保存。');
    const button = action(item.title || (item['session/id'] === 'workbench-control' ? '工作台操作' : item['session/id']), () => selectSession(item['session/id']), 'session-item');
    if (item.archived) button.append(node('small', null, '已归档'));
    return button;
  }, (button, item) => {
    if (!item.empty) { const active = String(item['session/id'] === state.session); if (button.getAttribute('aria-current') !== active) button.setAttribute('aria-current', active); }
  }, String(state.epoch));
  $('session-title').textContent = title();
}
async function selectSession(id) {
  contentViewer.close();
  sessionVersion++;
  state.session = id;
  if (state.store) save('session', id);
  drafts.select(state.store, id);
  state.entries = []; state.transcript = null; state.cursor = 0; state.before = null; state.draft = ''; state.draftRequest = null;
  renderTranscript();
  showView('chat');
}
async function newSession() {
  if (!writable()) return;
  const scope = context();
  const value = await form('新建会话', '第一条消息提交后，会话将保存到本机。', [{ name: 'title', label: '会话名称', value: '新的工作', maxLength: 256 }], '创建会话');
  if (!value) return;
  assertCurrent(scope);
  const id = uid('session');
  save('draft-session', JSON.stringify({ id, title: value.title.trim() || '新的工作' }));
  await selectSession(id);
  drafts.edit('', 'auto', value.title.trim() || '新的工作');
  $('message').focus();
}
function definitions(element, pairs) {
  element.replaceChildren();
  for (const [name, value] of pairs) element.append(node('dt', null, name), node('dd', null, value == null ? '—' : String(value)));
}
function prose(element, text) {
  const chunks = String(text || '').split(/```[^\n]*\n([\s\S]*?)```/g);
  chunks.forEach((chunk, index) => {
    if (index % 2) element.append(node('pre', null, chunk));
    else if (chunk) element.append(node('p', null, chunk.trim()));
  });
}
function renderTranscript() {
  const nearBottom = $('conversation').scrollHeight - $('conversation').scrollTop - $('conversation').clientHeight < 160;
  $('session-title').textContent = title();
  $('session-subtitle').textContent = state.transcript ? (state.transcript.state['paused?'] ? '已暂停 · 待处理输入会保留' : `${label(state.transcript.state.phase)} · ${state.transcript.total} 条消息`) : '从当前工作区开始';
  $('welcome').hidden = recordsMode() || controlSession() || state.entries.length > 0 || Boolean(state.draft);
  $('readonly-empty').hidden = !recordsMode() || state.entries.length > 0;
  $('readonly-empty-title').textContent = state.session ? '此会话没有对话消息。' : '查看已保存的工作。';
  $('readonly-empty-description').textContent = state.session ? '可以在“会话详情”中查看状态和操作记录。' : '从侧栏选择会话，或打开“任务与服务”查看日志和封存文件。这里不会运行模型或恢复任务。';
  $('control-info').hidden = !controlSession();
  $('older-messages').hidden = state.before === null || state.before === undefined;
  reconcileList($('messages'), state.entries, entry => entry.index, JSON.stringify, entry => {
    const article = node('article', `message ${entry.role}`);
    article.dataset.index = entry.index;
    const body = node('div', 'message-body');
    if (entry.role === 'tool') {
      const details = node('details');
      details.append(node('summary', null, entry.tool || '工具结果'));
      body.append(node('pre', null, entry.text));
      details.append(body); article.append(details);
    } else {
      article.append(node('div', 'message-author', entry.role === 'user' ? '你' : 'Cordure'));
      prose(body, entry.text); article.append(body);
      if (entry.tools?.length) article.append(node('p', 'subtle', `调用工具：${entry.tools.join('、')}`));
    }
    const session = state.session, version = sessionVersion;
    const openContent = (part, scope) => contentViewer.open({
      title: part === 'tool-calls' ? '工具调用参数' : `消息原文 · ${entry.index + 1}`,
      filename: `${session}-message-${entry.index + 1}${part === 'tool-calls' ? '-tools.edn' : '.txt'}`,
      valid: () => current(scope) && state.session === session && sessionVersion === version,
      read: page => rpc('session.message', { session, index: entry.index, part, ...page }, scope),
    });
    const actions = node('div', 'message-actions');
    actions.append(action(entry['truncated?'] ? '查看全文' : '查看原文', scope => openContent('content', scope), 'text-button'));
    if (entry.tools?.length) actions.append(action('调用参数', scope => openContent('tool-calls', scope), 'text-button'));
    if (entry['truncated?']) actions.prepend(node('span', 'preview-note', '当前显示预览'));
    article.append(actions);
    return article;
  });
  $('live-message').hidden = !state.draft;
  if ($('live-text').textContent !== state.draft) $('live-text').textContent = state.draft;
  if (nearBottom) $('conversation').scrollTop = $('conversation').scrollHeight;
  const snapshot = state.transcript?.state;
  definitions($('session-state'), [['状态', snapshot?.['paused?'] ? '已暂停' : label(snapshot?.phase)], ['最近结果', label(snapshot?.['last-status'])], ['模型请求', snapshot?.['model-requests']], ['候选包', snapshot?.['candidate-count']]]);
  $('pending-inputs').replaceChildren();
  for (const item of state.transcript?.pending || []) {
    const element = node('div', 'compact-item');
    element.append(node('strong', null, item.mode === 'steer' ? '补充说明' : '下一项任务'), node('div', null, item.text));
    $('pending-inputs').append(element);
  }
  if (!$('pending-inputs').childElementCount) $('pending-inputs').append(node('p', null, '没有待处理输入'));
  const archived = state.transcript?.metadata?.archived;
  $('archive-session').textContent = archived ? '取消归档' : '归档';
  controls();
}
async function transcript(older = false) {
  if (!state.session) { renderTranscript(); return; }
  const session = state.session, scope = context(), version = sessionVersion, request = ++transcriptRequest;
  const selected = () => state.session === session && sessionVersion === version;
  let page;
  try { page = await rpc('session.transcript', { session, limit: 40, ...(older ? { before: state.before } : {}) }, scope); }
  catch (error) {
    if (error.code === 'session/not-found') { if (selected() && request === transcriptRequest) { state.transcript = null; renderTranscript(); } return; }
    throw error;
  }
  if (!selected()) return;
  const newest = request === transcriptRequest && page['event/seq'] >= (state.transcript?.['event/seq'] || 0);
  if (newest) {
    state.transcript = page;
    if (state.draftRequest && state.draftRequest !== page['model-request/id']) {
      state.draft = ''; state.draftRequest = null;
    }
  }
  // If a disconnected page missed more than one display page, start from the
  // newest contiguous page. Earlier messages remain reachable through before.
  const gap = newest && !older && state.entries.length && page.entries[0]?.index > state.entries.at(-1).index + 1;
  const entries = new Map((gap ? [] : state.entries).map(entry => [entry.index, entry]));
  for (const entry of page.entries) entries.set(entry.index, entry);
  state.entries = [...entries.values()].sort((a, b) => a.index - b.index);
  state.before = state.entries[0]?.index > 0 ? state.entries[0].index : null;
  state.cursor = Math.max(state.cursor, page['event/seq']);
  const draft = savedJson('draft-session');
  if (newest && writable() && draft?.id === session) {
    await rpc('session.update', { session, title: draft.title }, scope);
    save('draft-session', null, scope.store);
    if (!selected()) return;
    await sessions();
  }
  assertCurrent(scope);
  if (!selected()) return;
  renderTranscript();
  if (!newest) return;
  const receipts = await rpc('operation.list', { session, limit: 12 }, scope);
  if (!selected() || request !== transcriptRequest) return;
  $('operations').replaceChildren(...receipts.map(receipt => {
    const details = node('details', 'compact-item');
    details.append(node('summary', null, `${label(receipt.status)} · ${receipt['operation/type']}`), node('pre', null, pretty(receipt)));
    return details;
  }));
  if (!receipts.length) $('operations').append(node('p', null, '暂无操作记录'));
}

function pill(status) { return node('span', `pill${['completed', 'running'].includes(status) ? ' good' : ['failed', 'unknown', 'interrupted'].includes(status) ? ' bad' : ''}`, label(status)); }
function empty(element, message) { element.replaceChildren(node('p', 'empty-text', message)); }
async function inspectJson(title, value) {
  const completion = form(title, '', [], '关闭');
  $('dialog-fields').append(node('pre', 'code-output dialog-json', pretty(value)));
  await completion;
}
async function managed(tool, args, scope = context()) {
  const receipt = await mutation('tool.invoke', { session: 'workbench-control', tool, arguments: args }, null, scope);
  notice('操作已提交，正在等待结果。');
  let result = receipt;
  while (['queued', 'running'].includes(result.status) && ready()) {
    await delay(400);
    result = await rpc('operation.get', { 'operation-id': receipt['operation/id'] }, scope);
  }
  assertCurrent(scope);
  if (result.status !== 'completed') throw new Error(`操作${label(result.status)}：${result.error?.code || result.result?.result?.error?.code || result.result?.reason || '请查看运行记录'}`);
  notice('操作已完成。');
  await refreshCurrent();
  assertCurrent(scope);
  return result.result?.result;
}
async function plugins() {
  const value = await rpc('runtime.inspect', { section: 'runtime' });
  state.runtime = value;
  $('plugin-revision').textContent = `版本 ${value.active.revision}`;
  $('plugins').replaceChildren(); $('builtin-tools').replaceChildren();
  for (const [name, tool] of Object.entries(value.tools || {})) {
    const card = node('article', 'card');
    const head = node('div', 'card-head');
    head.append(node('span', 'card-icon', tool['package-id'] ? '◇' : '⌘'), node('span', 'pill', { 'pure-tool': '纯工具', 'pure-checker': '检查器', 'effect-tool': '效果工具' }[tool.kind] || '宿主工具'));
    card.append(head, node('h2', null, name), node('p', null, tool.description), node('div', 'card-meta', tool['plugin-id'] || '宿主内置'));
    const buttons = node('div', 'inline-actions');
    buttons.append(action('查看合同', async () => inspectJson(name, await rpc('runtime.inspect', { 'tool-name': name }))));
    if (tool['package-id']) {
      buttons.append(action('回退', async scope => {
        const formValue = await form('回退插件', `为 ${name} 选择一个仍安装着该插件的历史版本。宿主将重新验证。`, [{ name: 'revision', label: '目标安装版本', type: 'number' }], '验证并回退');
        if (formValue) await managed('plugin_manager', { action: 'rollback', 'plugin-id': tool['plugin-id'], 'target-revision': Number(formValue.revision), 'expected-revision': value.active.revision }, scope);
      }));
      buttons.append(action('卸载', async scope => {
        const confirmed = await form('卸载插件', `从当前安装移除 ${name}。正在执行的任务继续使用原版本；历史包和记录会保留。`, [], '卸载插件');
        if (confirmed) await managed('plugin_manager', { action: 'uninstall', 'plugin-id': tool['plugin-id'], 'expected-revision': value.active.revision }, scope);
      }, 'quiet-button danger-button'));
    }
    card.append(buttons);
    $(tool['package-id'] ? 'plugins' : 'builtin-tools').append(card);
  }
  if (!$('plugins').childElementCount) empty($('plugins'), '还没有安装插件。可以在对话中让 Agent 创建、验证并安装一个可复用工具。');
}
let jobLoad = null, jobVersion = 0, jobRequest = 0, outputRequest = 0;
async function jobs(more = false) {
  const scope = context(), key = scope.epoch;
  if (jobLoad?.key === key) {
    if (!more) return jobLoad.promise;
    await jobLoad.promise;
    assertCurrent(scope);
  }
  if (more && !state.jobCursor) return;
  const load = { key };
  jobLoad = load;
  $('more-jobs').disabled = true;
  load.promise = (async () => {
    const platform = recordsMode() ? { enabled: false, services: [] } : await rpc('platform.info', {}, scope);
    let after = more ? state.jobCursor : 0, items = [], count = 0;
    do {
      const page = await rpc('job.list', { after, limit: 100 }, scope);
      items.push(...page.jobs);
      after = page['next-cursor'];
      count++;
    } while (!more && after && count < state.jobPages);
    state.platform = platform;
    state.jobs = [...new Map((more ? [...state.jobs, ...items] : items).map(item => [item['job/id'], item])).values()];
    state.jobCursor = after;
    state.jobPages = more ? state.jobPages + count : count;
    renderJobs();
    if (state.jobId) await selectJob(state.jobId, false);
    controls();
  })();
  try { await load.promise; }
  finally { if (jobLoad === load) { jobLoad = null; $('more-jobs').disabled = false; } }
}
function renderJobs() {
  const platform = state.platform;
  $('more-jobs').hidden = !state.jobCursor;
  $('platform-empty').hidden = Boolean(platform?.enabled);
  $('platform-empty').textContent = recordsMode() ? '只读模式：可查看已保存的任务、日志和封存文件。' : '当前配置尚未启用服务平台。已有任务记录仍可查看。';
  $('services-title').hidden = recordsMode(); $('services').hidden = recordsMode();
  $('services').replaceChildren();
  for (const service of platform?.services || []) {
    const card = node('article', 'card');
    const head = node('div', 'card-head');
    head.append(node('span', 'card-icon', '≋'), pill(service.status));
    card.append(head, node('h2', null, service.id), node('p', null, `${service.type} · ${service['grant-count'] || 0} 项已授权工具`));
    const buttons = node('div', 'inline-actions');
    buttons.append(action(service.status === 'running' ? '停止' : '启动', () => managed('service_manager', { action: service.status === 'running' ? 'stop' : 'start', service: service.id })));
    buttons.append(action('工具目录', async () => inspectJson(service.id, await managed('service_manager', { action: 'tools', service: service.id }))));
    card.append(buttons); $('services').append(card);
  }
  if (!$('services').childElementCount) empty($('services'), '没有配置外部服务。');
  $('jobs').replaceChildren();
  for (const job of [...state.jobs].reverse()) {
    const row = action('', () => selectJob(job['job/id']), 'job-row');
    const description = node('div');
    description.append(node('strong', null, job.profile || job['job/id']), node('small', null, `${job.kind === 'agent' ? '子 Agent' : '后台命令'} · ${job['session/id']}`));
    row.append(description, pill(job.status)); $('jobs').append(row);
  }
  if (!state.jobs.length) empty($('jobs'), '还没有后台任务。启动一个已配置的任务，或在对话中交给 Agent 安排。');
}
async function selectJob(id, reset = true) {
  if (reset) {
    contentViewer.close();
    jobVersion++;
    state.jobId = id;
    state.job = null;
    state.outputOffset = 1;
    clearJob('正在加载任务…');
  }
  if (state.jobId !== id) return;
  const scope = context(), version = jobVersion, request = ++jobRequest;
  const selected = () => state.jobId === id && jobVersion === version && jobRequest === request;
  let job;
  try { job = await rpc('job.get', { 'job-id': id }, scope); }
  catch (error) { if (!selected()) return; throw error; }
  if (!selected()) return;
  if (!state.job) $('job-stream').value = job.kind === 'agent' ? 'reply' : 'stdout';
  if (state.job?.attempt !== job.attempt) resetOutput();
  state.job = job;
  contentViewer.check();
  $('job-detail').hidden = false;
  $('job-title').textContent = job.profile || '任务详情';
  definitions($('job-facts'), [['状态', label(job.status)], ['任务类型', job.kind === 'agent' ? '子 Agent' : '后台命令'], ['所属会话', job['session/id']], ['执行次数', job.attempt], ['任务 ID', id]]);
  $('job-result').textContent = pretty(job.result || job.reason || '尚无结果');
  $('cancel-job').disabled = !writable() || !['queued', 'running'].includes(job.status);
  $('resume-job').hidden = recordsMode() || job.kind !== 'agent' || !['interrupted', 'unknown'].includes(job.status);
  $('job-artifacts').replaceChildren();
  for (const artifact of job.result?.files || []) {
    $('job-artifacts').append(action(artifact.path, async scope => {
      const selected = () => state.jobId === id && jobVersion === version && state.job?.attempt === job.attempt;
      await contentViewer.open({
        title: artifact.path, filename: artifact.path,
        valid: () => current(scope) && selected(),
        read: page => rpc('job.artifact-content', { 'job-id': id, path: artifact.path, attempt: job.attempt, ...page }, scope),
      });
    }, 'text-button'));
  }
  controls();
  await output();
}
function resetOutput() {
  outputRequest++;
  state.outputOffset = 1; state.outputNext = null;
  state.outputAvailable = false; $('view-output').disabled = true;
  $('job-output').textContent = '';
  $('more-output').hidden = true;
}
function clearJob(message = '') {
  resetOutput();
  $('job-detail').hidden = !state.jobId;
  $('job-title').textContent = message;
  $('job-facts').replaceChildren();
  $('job-result').textContent = '';
  $('job-artifacts').replaceChildren();
  $('cancel-job').disabled = true;
  $('view-output').disabled = true;
  $('resume-job').hidden = true;
}
async function output() {
  if (!state.job) return;
  const scope = context(), id = state.jobId, version = jobVersion, attempt = state.job.attempt;
  const stream = $('job-stream').value, offset = state.outputOffset, request = ++outputRequest;
  const selected = () => state.jobId === id && jobVersion === version && state.job?.attempt === attempt
    && $('job-stream').value === stream && state.outputOffset === offset && outputRequest === request;
  let value;
  try { value = await rpc('job.output', { 'job-id': id, stream, offset, limit: 200, ...(attempt ? { attempt } : {}) }, scope); }
  catch (error) {
    if (!selected()) return;
    if (error.code === 'workspace/line-limit') {
      $('job-output').textContent = '此输出包含超长单行。请用“查看完整输出”读取。';
      state.outputAvailable = true; controls();
      state.outputNext = null; $('more-output').hidden = true; return;
    }
    throw error;
  }
  if (!selected()) return;
  state.outputAvailable = Boolean(value.available); controls();
  $('job-output').textContent = value.available ? value.lines.map(line => line.text).join('\n') : '尚无此项输出。';
  state.outputNext = value['next-offset'];
  $('more-output').hidden = !state.outputNext;
}
async function startJob() {
  const scope = context();
  const commands = Object.keys(state.platform?.['command-profiles'] || {});
  const agents = Object.keys(state.platform?.['agent-profiles'] || {});
  if (!commands.length && !agents.length) throw new Error('当前配置没有可用的命令或子 Agent profile。');
  const value = await form('启动后台任务', '任务使用宿主中预先配置的工作区和权限。子 Agent 的输出需由父工作区明确采用。', [
    { name: 'profile', label: '任务配置', options: [...commands.map(name => [`command:${name}`, `命令 · ${name}`]), ...agents.map(name => [`agent:${name}`, `子 Agent · ${name}`])] },
    { name: 'task', label: '子 Agent 任务说明（命令任务可留空）', type: 'textarea', required: false },
  ], '启动任务');
  if (!value) return;
  assertCurrent(scope);
  const [kind, profile] = value.profile.split(':');
  if (kind === 'agent' && !value.task.trim()) throw new Error('请输入子 Agent 的任务说明。');
  const result = await managed(kind === 'agent' ? 'agent_start' : 'job_manager', kind === 'agent'
    ? { profile, task: value.task, job_id: uid('job') } : { action: 'start', profile, job_id: uid('job') }, scope);
  if (result?.['job/id']) await selectJob(result['job/id']);
}

function renderHost() {
  const host = state.host;
  $('connection-dot').className = `connection-dot${state.connected && running() ? ' online' : host?.state === 'failed' ? ' failed' : ''}`;
  $('connection-label').textContent = !state.connected ? '正在连接工作台' : running() ? recordsMode() ? '只读浏览已连接' : '宿主已连接' : label(host?.state);
  $('connection-detail').textContent = location.host;
  $('system-subtitle').textContent = recordsMode() ? '只读连接仅浏览已保存的记录。重新打开不会执行或恢复任务。' : '页面连接与宿主执行独立。重启后，未完成的任务需要显式恢复。';
  $('archive-title').textContent = recordsMode() ? '导出会话记录' : '跨版本接续对话';
  $('archive-description').textContent = recordsMode() ? '选择会话后可下载完整档案，用于备份或在执行模式中导入。' : '导出保留来源记录；导入从已关闭的会话边界接续对话。工作区、已安装包和未完成命令由目标宿主管理。';
  const installation = host?.info?.['active-installation'];
  definitions($('host-facts'), [['模式', recordsMode() ? '只读历史浏览' : '执行与管理'], ['宿主', label(host?.state)], ['连接', state.connected ? '已连接' : '重连中'], ['当前安装', installation?.revision], ['宿主构建', installation?.['host-build-id']], ['Worker 构建', installation?.['worker-runtime-id']], ['协议版本', host?.info?.['api-version']]]);
  if (recordsMode() && state.view === 'plugins') showView('chat');
  $('diagnostics').textContent = host?.diagnostics || host?.error?.message || '暂无启动错误。';
  if (!running()) $('activity').textContent = host?.state === 'starting' ? '正在启动宿主并检查运行环境…' : '宿主未运行。可以在“运行状态”中查看诊断并启动。';
  else if (!state.transcript) $('activity').textContent = 'Enter 换行 · Ctrl/⌘ + Enter 发送';
  controls();
}
let refreshTimer = null, refreshing = false, dirty = false;
function scheduleRefresh() {
  dirty = true;
  if (!refreshTimer && !refreshing) refreshTimer = setTimeout(() => { refreshTimer = null; guard(refreshCurrent); }, 300);
}
async function refreshCurrent() {
  if (!ready()) { renderHost(); return; }
  if (refreshing) { dirty = true; return; }
  const scope = context();
  refreshing = true;
  try {
    do {
      dirty = false;
      await sessions();
      assertCurrent(scope);
      if (state.view === 'chat') await transcript();
      if (state.view === 'plugins' && !recordsMode()) await plugins();
      if (state.view === 'jobs') await jobs();
      if (state.view === 'system') {
        const info = await rpc('system.info', {}, scope);
        state.host = { ...state.host, info };
        renderHost();
      }
      assertCurrent(scope);
    } while (dirty && ready());
  } finally { refreshing = false; if (dirty && ready()) scheduleRefresh(); }
}
function bindStore(id) {
  const previous = state.store || sessionStorage.getItem('cordure.store');
  state.store = id;
  state.session = stored('session');
  if (id) sessionStorage.setItem('cordure.store', id); else sessionStorage.removeItem('cordure.store');
  state.sessions = []; state.sessionCursor = null; state.sessionEnd = null;
  state.transcript = null; state.entries = []; state.before = null; state.cursor = 0;
  state.jobs = []; state.jobCursor = null; state.jobPages = 1; state.job = null; state.jobId = null;
  state.outputOffset = 1; state.platform = null; state.runtime = null;
  sessionVersion++; jobVersion++;
  drafts.select(id, state.session);
  $('operations').replaceChildren();
  $('plugins').replaceChildren(); $('builtin-tools').replaceChildren();
  $('plugin-revision').textContent = '';
  clearJob(); renderSessions(); renderJobs(); renderTranscript();
  notice(previous && previous !== id && savedJson('pending-request', previous)
    ? '已连接另一数据目录。原目录的未确认请求已保留，重新连接原工作区后可继续核对。' : '');
}
function hostEvent(host) {
  const fresh = host.generation !== state.generation;
  const id = host.state === 'running' ? host.info?.['store/id'] || null : null;
  const readable = host.state === 'running' && (id || host.info?.mode === 'records');
  const changed = readable && (id !== state.store || (!id && fresh));
  if (fresh || changed) {
    state.epoch++;
    state.draft = ''; state.draftRequest = null; state.posting = false;
    if ($('form-dialog').open) $('form-dialog').close();
    contentViewer.close();
  }
  state.host = host;
  state.generation = host.generation;
  if (changed) bindStore(id);
  renderHost();
  renderDrafts();
  if (ready()) scheduleRefresh();
}
let streamFrame = null;
function paintStream() {
  streamFrame = null;
  const nearBottom = $('conversation').scrollHeight - $('conversation').scrollTop - $('conversation').clientHeight < 160;
  $('live-message').hidden = !state.draft;
  if ($('live-text').textContent !== state.draft) $('live-text').textContent = state.draft;
  if (state.draft) $('welcome').hidden = true;
  if (nearBottom) $('conversation').scrollTop = $('conversation').scrollHeight;
}
function rpcEvent(message) {
  if (!ready() || message.generation !== state.generation || message.method !== 'harness.event') return;
  const params = message.params, event = params?.event;
  if (!event) return;
  if (event['event/type'] === 'operation/settled') {
    const receipt = event.operation;
    if (receipt?.status === 'failed') notice(`操作失败：${receipt.result?.result?.error?.code || receipt.error?.code || receipt.result?.reason || '请查看会话详情'}`, true);
    scheduleRefresh();
  }
  if (params['session/id'] !== state.session) return;
  if (event['event/type'] === 'model/delta' && event.purpose !== 'context/summary') {
    if (event['request/id'] !== state.draftRequest) { state.draftRequest = event['request/id']; state.draft = ''; }
    state.draft += event.delta?.content || '';
    if (streamFrame === null) streamFrame = requestAnimationFrame(paintStream);
    return;
  }
  if (event['durable?']) {
    const seq = event['event/seq'];
    if (seq <= state.cursor) return;
    state.cursor = seq;
    if (['model/result', 'model/failed', 'turn/end'].includes(event['event/type'])) { state.draft = ''; state.draftRequest = null; }
    if (event['event/type'] === 'tool/requested') $('activity').textContent = `正在执行 ${event.command?.tool || '工具'}…`;
    else if (event['event/type'] === 'model/requested') $('activity').textContent = '正在等待模型回复…';
    else if (event['event/type'] === 'turn/end') $('activity').textContent = `${label(event.status)}${event.reason && event.reason !== 'complete' ? ` · ${event.reason}` : ''}`;
    scheduleRefresh();
  }
}
async function observe() {
  state.stream?.abort();
  const controller = new AbortController();
  state.stream = controller;
  const connectionToken = token;
  let backoff = 750;
  while (!controller.signal.aborted) {
    try {
      const response = await fetch('/api/events', { headers: { Authorization: `Bearer ${connectionToken}` }, signal: controller.signal });
      if (state.stream !== controller) break;
      if (response.status === 401) { notice('连接密钥已失效，请重新打开终端打印的连接链接。', true); break; }
      if (!response.ok) throw new Error('事件连接暂不可用');
      state.connected = true; renderHost();
      backoff = 750;
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      let pending = '';
      while (true) {
        const { done, value } = await reader.read();
        if (done || state.stream !== controller) break;
        pending += value;
        if (pending.length > 16 * 1024 * 1024) throw new Error('事件超过显示上限');
        let boundary;
        while ((boundary = pending.indexOf('\n\n')) >= 0) {
          const frame = pending.slice(0, boundary); pending = pending.slice(boundary + 2);
          const event = frame.split('\n').find(line => line.startsWith('event: '))?.slice(7);
          const data = frame.split('\n').filter(line => line.startsWith('data: ')).map(line => line.slice(6)).join('\n');
          if (data && event === 'host') hostEvent(JSON.parse(data));
          if (data && event === 'rpc') rpcEvent(JSON.parse(data));
        }
      }
    } catch (error) { if (controller.signal.aborted) break; }
    if (state.stream !== controller) break;
    state.connected = false; renderHost();
    await delay(backoff); backoff = Math.min(backoff * 2, 10_000);
  }
  if (state.stream === controller) { state.connected = false; renderHost(); }
}
window.addEventListener('hashchange', () => {
  const connection = new URLSearchParams(location.hash.slice(1));
  if (!connection.has('connect')) return;
  token = connection.get('connect');
  sessionStorage.setItem('cordure.connection', token);
  history.replaceState(null, '', location.pathname);
  state.epoch++;
  state.connected = false; state.host = null; state.generation = null; state.posting = false;
  if ($('form-dialog').open) $('form-dialog').close();
  contentViewer.close();
  renderHost();
  observe();
});
window.addEventListener('offline', () => {
  state.stream?.abort();
  state.connected = false;
  renderHost();
});
window.addEventListener('online', () => { if (token) observe(); });

$('composer').addEventListener('submit', event => { event.preventDefault(); guard(async () => {
  const scope = context();
  const content = $('message').value.trim();
  if (!content || state.posting || !writable() || draftStatus === 'conflict' || controlSession()) return;
  if (new TextEncoder().encode(content).length > 262144) throw new Error('输入超过 256 KiB，请拆分任务或使用工作区文件。');
  if (!state.session) {
    const id = uid('session');
    save('draft-session', JSON.stringify({ id, title: content.slice(0, 32) }));
    state.session = id; save('session', id); sessionVersion++;
    drafts.move(scope.store, null, id);
  }
  const session = state.session, draftRevision = drafts.snapshot()?.revision;
  if (!state.transcript && drafts.snapshot()?.title) save('draft-session', JSON.stringify({ id: session, title: drafts.snapshot().title }));
  state.posting = true; controls();
  try {
    const mode = $('input-mode').value;
    const snapshot = state.transcript?.state;
    const active = snapshot && snapshot.phase !== 'idle';
    const queued = Boolean(state.transcript?.pending?.length);
    if (mode === 'auto' && !active && !queued && !snapshot?.['paused?']) await mutation('session.run', { session, content }, null, scope, draftRevision);
    else await mutation('session.enqueue', { session, content, mode: mode === 'auto' ? active ? 'steer' : 'follow-up' : mode }, null, scope, draftRevision);
    notice('');
    await refreshCurrent();
    $('conversation').scrollTop = $('conversation').scrollHeight;
  } finally { if (current(scope)) { state.posting = false; controls(); } }
}); });
$('message').addEventListener('keydown', event => { if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) { event.preventDefault(); $('composer').requestSubmit(); } });
$('message').addEventListener('input', () => drafts.edit($('message').value, $('input-mode').value));
$('input-mode').addEventListener('change', () => drafts.edit($('message').value, $('input-mode').value));
$('use-remote-draft').onclick = () => drafts.resolve(true);
$('keep-local-draft').onclick = () => drafts.resolve(false);
$('retry-draft').onclick = () => drafts.retry();
$('discard-draft').onclick = () => guard(async () => {
  const scope = context(), session = state.session, revision = drafts.snapshot()?.revision;
  if (await form('清空当前草稿', '清除浏览器中这份未发送的草稿。已提交或结果未知的请求仍保留在原会话中。', [], '清空草稿')) {
    assertCurrent(scope);
    drafts.acknowledge(scope.store, session, revision);
  }
});
window.addEventListener('storage', event => drafts.storageEvent(event));
$('new-session').onclick = () => guard(newSession);
$('refresh').onclick = () => guard(refreshCurrent);
$('retry-pending').onclick = () => guard(retryPending);
$('more-sessions').onclick = () => guard(() => sessions(true));
$('show-archived').onchange = () => {
  sessionFilterVersion++;
  state.sessions = []; state.sessionCursor = null; state.sessionEnd = null;
  renderSessions();
  guard(sessions);
};
$('older-messages').onclick = () => guard(() => transcript(true));
$('cancel-session').onclick = () => guard(async () => { await rpc('session.cancel', { session: state.session }); await refreshCurrent(); });
$('resume-session').onclick = () => guard(async () => { await mutation('session.resume', { session: state.session }); await refreshCurrent(); });
$('rename-session').onclick = () => guard(async () => {
  const scope = context(), session = state.session;
  const value = await form('重命名会话', '', [{ name: 'title', label: '会话名称', value: title(), maxLength: 256 }]);
  if (value) { await rpc('session.update', { session, title: value.title }, scope); await refreshCurrent(); }
});
$('archive-session').onclick = () => guard(async () => { const archived = state.transcript?.metadata?.archived; await rpc('session.update', { session: state.session, archived: !archived }); await refreshCurrent(); });
$('fork-session').onclick = () => guard(async () => {
  const scope = context(), source = state.session;
  const value = await form('创建会话分支', '从最近已关闭的 turn 接续对话。分支共享工作区，使用当前安装。', [{ name: 'title', label: '新会话名称', value: `${title()} · 分支`, maxLength: 256 }], '创建分支');
  if (value) { const target = uid('session'); await rpc('session.fork', { source, target }, scope); await rpc('session.update', { session: target, title: value.title }, scope); await selectSession(target); }
});
function sessionDetails(open) {
  $('session-details').hidden = !open;
  $('session-details-toggle').setAttribute('aria-expanded', String(open));
}
$('session-details-toggle').onclick = () => sessionDetails($('session-details').hidden);
$('close-session-details').onclick = () => { sessionDetails(false); $('session-details-toggle').focus(); };
$('start-job').onclick = () => guard(startJob);
$('more-jobs').onclick = () => guard(() => jobs(true));
$('close-job').onclick = () => { jobVersion++; state.jobId = null; state.job = null; clearJob(); };
$('job-stream').onchange = () => guard(async () => { resetOutput(); await output(); });
$('more-output').onclick = () => guard(async () => {
  if (!state.outputNext) return;
  state.outputOffset = state.outputNext; state.outputNext = null; $('more-output').hidden = true;
  await output();
});
$('view-output').onclick = () => guard(async () => {
  if (!state.job) return;
  const scope = context(), id = state.jobId, version = jobVersion, attempt = state.job.attempt, stream = $('job-stream').value;
  await contentViewer.open({
    title: `${state.job.profile || id} · ${$('job-stream').selectedOptions[0].textContent}`,
    filename: `${id}-${stream}-${attempt}.txt`,
    description: '按页查看原始输出；复制和下载读取全文。运行中的输出若发生变化，需要重新打开。',
    valid: () => current(scope) && state.jobId === id && jobVersion === version && state.job?.attempt === attempt,
    read: page => rpc('job.output-content', { 'job-id': id, stream, attempt, ...page }, scope),
  });
});
$('cancel-job').onclick = () => guard(async () => { await rpc('job.cancel', { 'job-id': state.job['job/id'] }); await jobs(); });
$('resume-job').onclick = () => guard(() => managed('job_manager', { action: 'resume', job_id: state.job['job/id'] }));
$('start-host').onclick = () => guard(() => api('host/start', {}));
$('stop-host').onclick = () => guard(async () => {
  const scope = context();
  if (recordsMode() || await form('停止宿主', '停止接受新工作，并等待已发出的操作结算。之后可以重新启动，显式恢复未完成的会话。', [], '停止宿主')) {
    assertCurrent(scope);
    await api('host/stop', {}, scope);
  }
});
$('export-session').onclick = () => guard(async () => {
  const session = state.session;
  const archive = await rpc('session.export', { session });
  downloadText(JSON.stringify(archive), `${session}.json`, 'application/json');
});
$('import-session').onclick = () => $('import-file').click();
$('import-file').onchange = () => guard(async () => {
  const scope = context();
  const file = $('import-file').files[0]; $('import-file').value = '';
  if (!file) return;
  if (file.size > 15 * 1024 * 1024) throw new Error('浏览器导入上限为 15 MiB。更大的档案请使用本机 RPC 的 path 导入。');
  const archive = JSON.parse(await file.text());
  assertCurrent(scope);
  const value = await form('导入会话', '导入已关闭边界的对话，并保留来源档案。', [{ name: 'title', label: '会话名称', value: file.name.replace(/\.json$/, '').slice(0, 256), maxLength: 256 }], '导入');
  if (value) { const session = uid('session'); await rpc('session.import', { session, archive }, scope); await rpc('session.update', { session, title: value.title }, scope); await selectSession(session); }
});
$('menu-toggle').onclick = () => { const open = $('sidebar').classList.toggle('open'); $('menu-toggle').setAttribute('aria-expanded', String(open)); };
document.querySelectorAll('[data-view]').forEach(button => { button.onclick = () => showView(button.dataset.view); });
document.querySelectorAll('[data-prompt]').forEach(button => { button.onclick = () => { if (state.store) drafts.edit(button.dataset.prompt, $('input-mode').value); $('message').focus(); }; });
document.addEventListener('keydown', event => { if (event.key.toLowerCase() === 'n' && !event.ctrlKey && !event.metaKey && !event.altKey && !['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement.tagName) && !document.querySelector('dialog[open]')) guard(newSession); });
setInterval(() => { if (ready() && state.view === 'jobs' && !document.hidden) scheduleRefresh(); }, 3000);
showView(state.view);
renderPending();
if (!token) {
  const value = await form('连接本地工作台', '使用终端打印的完整链接打开工作台，或填写该链接 #connect= 后的连接密钥。', [{ name: 'token', label: '连接密钥', type: 'password' }], '连接');
  if (value) { token = value.token.trim(); sessionStorage.setItem('cordure.connection', token); }
}
if (token) observe();
else { notice('尚未连接。请使用终端打印的完整链接。'); state.connected = false; renderHost(); }
