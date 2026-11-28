const $ = id => document.getElementById(id);
const state = {
  view: sessionStorage.getItem('cordure.view') || 'chat',
  session: sessionStorage.getItem('cordure.session'), sessions: [], sessionCursor: null,
  host: null, connected: false, generation: null, transcript: null, entries: [], before: null,
  cursor: 0, jobs: [], jobCursor: null, job: null, outputOffset: 1, outputNext: null,
  platform: null, runtime: null, posting: false, stream: null, draft: '', draftRequest: null,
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
const controlSession = () => state.session === 'workbench-control';
const uid = prefix => `${prefix}-${crypto.randomUUID()}`;
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const pretty = value => typeof value === 'string' ? value : JSON.stringify(value, null, 2);

function node(tag, className, text) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}
function action(text, handler, className = 'quiet-button') {
  const button = node('button', className, text);
  button.type = 'button';
  button.addEventListener('click', () => guard(handler));
  return button;
}
function notice(message, error = false) {
  $('notice').textContent = message;
  $('notice').className = `notice${error ? ' error' : ''}`;
  $('notice').hidden = !message;
}
async function guard(fn) {
  try { return await fn(); } catch (error) { notice(error.message, true); }
}
async function api(path, value) {
  const response = await fetch(`/api/${path}`, {
    method: value === undefined ? 'GET' : 'POST',
    headers: { Authorization: `Bearer ${token}`, ...(value === undefined ? {} : { 'Content-Type': 'application/json' }) },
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
async function rpc(method, params = {}) {
  const value = await api('rpc', { jsonrpc: '2.0', id: uid('request'), method, params });
  if (value.error) {
    const error = new Error(value.error.data?.code ? `${value.error.message} · ${value.error.data.code}` : value.error.message);
    error.code = value.error.data?.code;
    throw error;
  }
  return value.result;
}
function pendingRequest(value) {
  if (value) sessionStorage.setItem('cordure.pending-request', JSON.stringify(value));
  else sessionStorage.removeItem('cordure.pending-request');
  $('uncertain').hidden = !sessionStorage.getItem('cordure.pending-request');
}
async function mutation(method, params, existing = null) {
  if (!existing && sessionStorage.getItem('cordure.pending-request')) {
    throw new Error('请先核对上一项未确认的请求。');
  }
  const request = existing || { method, params: { ...params,
    ...(['session.run', 'session.resume', 'tool.invoke'].includes(method) ? { 'operation-id': uid('operation') } : {}),
    ...(method === 'session.enqueue' ? { 'input-id': uid('input') } : {}),
  } };
  pendingRequest(request);
  try {
    const result = await rpc(request.method, request.params);
    pendingRequest(null);
    return result;
  } catch (error) {
    // Explicit protocol errors are definitive. A disconnected HTTP request may
    // already have been accepted; retain exactly the same retry identity.
    if (!error.uncertain && !(error instanceof TypeError)) pendingRequest(null);
    throw error;
  }
}
async function retryPending() {
  const request = JSON.parse(sessionStorage.getItem('cordure.pending-request') || 'null');
  if (!request) return;
  const id = request.params['operation-id'];
  if (id) {
    try {
      const receipt = await rpc('operation.get', { 'operation-id': id });
      pendingRequest(null);
      notice(`已找到原操作：${label(receipt.status)}。`);
      await refreshCurrent();
      return;
    } catch (error) {
      if (!error.message.includes('Operation not found')) throw error;
    }
  }
  await mutation(request.method, request.params, request);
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
  const draft = JSON.parse(sessionStorage.getItem('cordure.draft-session') || 'null');
  return state.transcript?.metadata?.title
    || state.sessions.find(item => item['session/id'] === state.session)?.title
    || (draft?.id === state.session && draft.title) || (controlSession() ? '工作台操作' : state.session) || '新会话';
}
function controls() {
  const ready = running() && state.connected;
  $('send').disabled = !ready || state.posting || controlSession();
  $('message').disabled = controlSession();
  $('input-mode').disabled = controlSession();
  $('send').textContent = state.posting ? '提交中…' : '发送';
  $('resume-session').disabled = !ready || !state.session || state.posting;
  $('cancel-session').disabled = !ready || !state.session;
  for (const id of ['rename-session', 'fork-session', 'archive-session', 'export-session']) $(id).disabled = !ready || !state.transcript;
  $('start-host').disabled = ['running', 'starting', 'stopping'].includes(state.host?.state);
  $('stop-host').disabled = !running();
  $('start-job').disabled = !ready || !state.platform?.enabled;
}
function showView(view) {
  if (!['chat', 'plugins', 'jobs', 'system'].includes(view)) view = 'chat';
  state.view = view;
  sessionStorage.setItem('cordure.view', view);
  document.querySelectorAll('.view').forEach(element => { element.hidden = element.id !== `view-${view}`; });
  document.querySelectorAll('[data-view]').forEach(button => {
    if (button.dataset.view === view) button.setAttribute('aria-current', 'page'); else button.removeAttribute('aria-current');
  });
  $('breadcrumb').replaceChildren(document.createTextNode('工作空间 '), node('span', null, '/'), document.createTextNode({ chat: '对话', plugins: '插件', jobs: '任务与服务', system: '运行状态' }[view]));
  $('sidebar').classList.remove('open');
  $('menu-toggle').setAttribute('aria-expanded', 'false');
  if (running()) guard(refreshCurrent);
}

async function sessions(more = false) {
  const page = await rpc('session.list', { after: more ? state.sessionCursor : '', limit: 50, 'include-archived': $('show-archived').checked });
  state.sessions = more ? [...state.sessions, ...page.sessions] : page.sessions;
  state.sessionCursor = page['next-cursor'];
  $('more-sessions').hidden = !state.sessionCursor;
  $('sessions').replaceChildren();
  for (const item of state.sessions) {
    const button = action(item.title || (item['session/id'] === 'workbench-control' ? '工作台操作' : item['session/id']), () => selectSession(item['session/id']), 'session-item');
    button.setAttribute('aria-current', String(item['session/id'] === state.session));
    if (item.archived) button.append(node('small', null, '已归档'));
    $('sessions').append(button);
  }
  if (!$('sessions').childElementCount) $('sessions').append(node('p', 'sidebar-muted', '还没有会话。开始一项任务即可保存。'));
  $('session-title').textContent = title();
}
async function selectSession(id) {
  state.session = id;
  sessionStorage.setItem('cordure.session', id);
  state.entries = []; state.transcript = null; state.cursor = 0; state.before = null; state.draft = ''; state.draftRequest = null;
  renderTranscript();
  showView('chat');
}
async function newSession() {
  const value = await form('新建会话', '第一条消息提交后，会话将保存到本机。', [{ name: 'title', label: '会话名称', value: '新的工作', maxLength: 256 }], '创建会话');
  if (!value) return;
  const id = uid('session');
  sessionStorage.setItem('cordure.draft-session', JSON.stringify({ id, title: value.title.trim() || '新的工作' }));
  await selectSession(id);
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
  $('welcome').hidden = controlSession() || state.entries.length > 0 || Boolean(state.draft);
  $('control-info').hidden = !controlSession();
  $('older-messages').hidden = state.before === null || state.before === undefined;
  const messages = document.createDocumentFragment();
  for (const entry of state.entries) {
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
    if (entry['truncated?']) article.append(node('p', 'preview-note', '内容较长，当前显示预览；完整内容保存在会话导出中。'));
    messages.append(article);
  }
  $('messages').replaceChildren(messages);
  $('live-message').hidden = !state.draft;
  $('live-text').textContent = state.draft;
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
  const session = state.session;
  let page;
  try { page = await rpc('session.transcript', { session, limit: 40, ...(older ? { before: state.before } : {}) }); }
  catch (error) {
    if (error.code === 'session/not-found') { if (state.session === session) { state.transcript = null; renderTranscript(); } return; }
    throw error;
  }
  if (state.session !== session) return;
  state.transcript = page;
  if (state.draftRequest && state.draftRequest !== page['model-request/id']) {
    state.draft = ''; state.draftRequest = null;
  }
  // If a disconnected page missed more than one display page, start from the
  // newest contiguous page. Earlier messages remain reachable through before.
  const gap = !older && state.entries.length && page.entries[0]?.index > state.entries.at(-1).index + 1;
  const entries = new Map((gap ? [] : state.entries).map(entry => [entry.index, entry]));
  for (const entry of page.entries) entries.set(entry.index, entry);
  state.entries = [...entries.values()].sort((a, b) => a.index - b.index);
  state.before = state.entries[0]?.index > 0 ? state.entries[0].index : null;
  state.cursor = Math.max(state.cursor, page['event/seq']);
  const draft = JSON.parse(sessionStorage.getItem('cordure.draft-session') || 'null');
  if (draft?.id === session) {
    await rpc('session.update', { session, title: draft.title });
    sessionStorage.removeItem('cordure.draft-session');
    await sessions();
  }
  renderTranscript();
  const receipts = await rpc('operation.list', { session, limit: 12 });
  if (state.session !== session) return;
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
async function managed(tool, args) {
  const receipt = await mutation('tool.invoke', { session: 'workbench-control', tool, arguments: args });
  notice('操作已提交，正在等待结果。');
  let current = receipt;
  while (['queued', 'running'].includes(current.status) && running()) {
    await delay(400);
    current = await rpc('operation.get', { 'operation-id': receipt['operation/id'] });
  }
  if (current.status !== 'completed') throw new Error(`操作${label(current.status)}：${current.error?.code || current.result?.result?.error?.code || current.result?.reason || '请查看运行记录'}`);
  notice('操作已完成。');
  await refreshCurrent();
  return current.result?.result;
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
      buttons.append(action('回退', async () => {
        const formValue = await form('回退插件', `为 ${name} 选择一个仍安装着该插件的历史版本。宿主将重新验证。`, [{ name: 'revision', label: '目标安装版本', type: 'number' }], '验证并回退');
        if (formValue) await managed('plugin_manager', { action: 'rollback', 'plugin-id': tool['plugin-id'], 'target-revision': Number(formValue.revision), 'expected-revision': value.active.revision });
      }));
      buttons.append(action('卸载', async () => {
        const confirmed = await form('卸载插件', `从当前安装移除 ${name}。正在执行的任务继续使用原版本；历史包和记录会保留。`, [], '卸载插件');
        if (confirmed) await managed('plugin_manager', { action: 'uninstall', 'plugin-id': tool['plugin-id'], 'expected-revision': value.active.revision });
      }, 'quiet-button danger-button'));
    }
    card.append(buttons);
    $(tool['package-id'] ? 'plugins' : 'builtin-tools').append(card);
  }
  if (!$('plugins').childElementCount) empty($('plugins'), '还没有安装插件。可以在对话中让 Agent 创建、验证并安装一个可复用工具。');
}
async function jobs(more = false) {
  const [platform, page] = await Promise.all([rpc('platform.info'), rpc('job.list', { after: more ? state.jobCursor : 0, limit: 100 })]);
  state.platform = platform;
  state.jobs = more ? [...state.jobs, ...page.jobs] : page.jobs;
  state.jobCursor = page['next-cursor'];
  $('more-jobs').hidden = !state.jobCursor;
  $('platform-empty').hidden = platform.enabled;
  $('services').replaceChildren();
  for (const service of platform.services || []) {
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
  if (state.job) await selectJob(state.job['job/id'], false);
  controls();
}
async function selectJob(id, reset = true) {
  const job = await rpc('job.get', { 'job-id': id });
  state.job = job;
  $('job-detail').hidden = false;
  $('job-title').textContent = job.profile || '任务详情';
  definitions($('job-facts'), [['状态', label(job.status)], ['任务类型', job.kind === 'agent' ? '子 Agent' : '后台命令'], ['所属会话', job['session/id']], ['执行次数', job.attempt], ['任务 ID', id]]);
  $('job-result').textContent = pretty(job.result || job.reason || '尚无结果');
  $('cancel-job').disabled = !['queued', 'running'].includes(job.status);
  $('resume-job').hidden = job.kind !== 'agent' || !['interrupted', 'unknown'].includes(job.status);
  $('job-artifacts').replaceChildren();
  for (const artifact of job.result?.files || []) {
    $('job-artifacts').append(action(artifact.path, async () => {
      const page = await rpc('job.artifact', { 'job-id': id, path: artifact.path, offset: 1, limit: 200 });
      await inspectJson(artifact.path, page);
    }, 'text-button'));
  }
  if (reset) { state.outputOffset = 1; $('job-stream').value = job.kind === 'agent' ? 'reply' : 'stdout'; }
  await output();
}
async function output() {
  if (!state.job) return;
  const value = await rpc('job.output', { 'job-id': state.job['job/id'], stream: $('job-stream').value, offset: state.outputOffset, limit: 200 });
  $('job-output').textContent = value.available ? value.lines.map(line => line.text).join('\n') : '尚无此项输出。';
  state.outputNext = value['next-offset'];
  $('more-output').hidden = !state.outputNext;
}
async function startJob() {
  const commands = Object.keys(state.platform?.['command-profiles'] || {});
  const agents = Object.keys(state.platform?.['agent-profiles'] || {});
  if (!commands.length && !agents.length) throw new Error('当前配置没有可用的命令或子 Agent profile。');
  const value = await form('启动后台任务', '任务使用宿主中预先配置的工作区和权限。子 Agent 的输出需由父工作区明确采用。', [
    { name: 'profile', label: '任务配置', options: [...commands.map(name => [`command:${name}`, `命令 · ${name}`]), ...agents.map(name => [`agent:${name}`, `子 Agent · ${name}`])] },
    { name: 'task', label: '子 Agent 任务说明（命令任务可留空）', type: 'textarea', required: false },
  ], '启动任务');
  if (!value) return;
  const [kind, profile] = value.profile.split(':');
  if (kind === 'agent' && !value.task.trim()) throw new Error('请输入子 Agent 的任务说明。');
  const result = await managed(kind === 'agent' ? 'agent_start' : 'job_manager', kind === 'agent'
    ? { profile, task: value.task, job_id: uid('job') } : { action: 'start', profile, job_id: uid('job') });
  if (result?.['job/id']) await selectJob(result['job/id']);
}

function renderHost() {
  const host = state.host;
  $('connection-dot').className = `connection-dot${state.connected && running() ? ' online' : host?.state === 'failed' ? ' failed' : ''}`;
  $('connection-label').textContent = !state.connected ? '正在连接工作台' : running() ? '宿主已连接' : label(host?.state);
  $('connection-detail').textContent = location.host;
  const installation = host?.info?.['active-installation'];
  definitions($('host-facts'), [['宿主', label(host?.state)], ['连接', state.connected ? '已连接' : '重连中'], ['当前安装', installation?.revision], ['宿主构建', installation?.['host-build-id']], ['Worker 构建', installation?.['worker-runtime-id']], ['协议版本', host?.info?.['api-version']]]);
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
  if (!running()) { renderHost(); return; }
  if (refreshing) { dirty = true; return; }
  refreshing = true;
  try {
    do {
      dirty = false;
      await sessions();
      if (state.view === 'chat') await transcript();
      if (state.view === 'plugins') await plugins();
      if (state.view === 'jobs') await jobs();
      if (state.view === 'system') { state.host = { ...state.host, info: await rpc('system.info') }; renderHost(); }
    } while (dirty && running());
  } finally { refreshing = false; }
}
function hostEvent(host) {
  const fresh = host.generation !== state.generation;
  state.host = host;
  state.generation = host.generation;
  renderHost();
  if (running()) {
    if (fresh) { state.draft = ''; state.draftRequest = null; }
    scheduleRefresh();
  }
}
function rpcEvent(message) {
  if (message.generation !== state.generation || message.method !== 'harness.event') return;
  const params = message.params, event = params?.event;
  if (!event) return;
  if (event['event/type'] === 'operation/settled') {
    const receipt = event.operation;
    if (receipt?.status === 'failed') notice(`操作失败：${receipt.result?.result?.error?.code || receipt.error?.code || receipt.result?.reason || '请查看会话详情'}`, true);
    scheduleRefresh();
  }
  if (params['session/id'] !== state.session) return;
  if (event['event/type'] === 'model/delta' && event.purpose !== 'context/summary') {
    const nearBottom = $('conversation').scrollHeight - $('conversation').scrollTop - $('conversation').clientHeight < 160;
    if (event['request/id'] !== state.draftRequest) { state.draftRequest = event['request/id']; state.draft = ''; }
    state.draft += event.delta?.content || '';
    $('live-message').hidden = !state.draft;
    $('live-text').textContent = state.draft;
    $('welcome').hidden = true;
    if (nearBottom) $('conversation').scrollTop = $('conversation').scrollHeight;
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
  let backoff = 750;
  while (!controller.signal.aborted) {
    try {
      const response = await fetch('/api/events', { headers: { Authorization: `Bearer ${token}` }, signal: controller.signal });
      if (response.status === 401) { notice('连接密钥已失效，请重新打开终端打印的连接链接。', true); break; }
      if (!response.ok) throw new Error('事件连接暂不可用');
      state.connected = true; renderHost();
      backoff = 750;
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      let pending = '';
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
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
    state.connected = false; renderHost();
    await delay(backoff); backoff = Math.min(backoff * 2, 10_000);
  }
  if (state.stream === controller) { state.connected = false; renderHost(); }
}

$('composer').addEventListener('submit', event => { event.preventDefault(); guard(async () => {
  const content = $('message').value.trim();
  if (!content || state.posting) return;
  if (new TextEncoder().encode(content).length > 262144) throw new Error('输入超过 256 KiB，请拆分任务或使用工作区文件。');
  if (!state.session) {
    const id = uid('session');
    sessionStorage.setItem('cordure.draft-session', JSON.stringify({ id, title: content.slice(0, 32) }));
    state.session = id; sessionStorage.setItem('cordure.session', id);
  }
  const session = state.session;
  state.posting = true; controls();
  try {
    const mode = $('input-mode').value;
    const snapshot = state.transcript?.state;
    const active = snapshot && snapshot.phase !== 'idle';
    const queued = Boolean(state.transcript?.pending?.length);
    if (mode === 'auto' && !active && !queued && !snapshot?.['paused?']) await mutation('session.run', { session, content });
    else await mutation('session.enqueue', { session, content, mode: mode === 'auto' ? active ? 'steer' : 'follow-up' : mode });
    $('message').value = '';
    notice('');
    await refreshCurrent();
    $('conversation').scrollTop = $('conversation').scrollHeight;
  } finally { state.posting = false; controls(); }
}); });
$('message').addEventListener('keydown', event => { if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) { event.preventDefault(); $('composer').requestSubmit(); } });
$('new-session').onclick = () => guard(newSession);
$('refresh').onclick = () => guard(refreshCurrent);
$('retry-pending').onclick = () => guard(retryPending);
$('more-sessions').onclick = () => guard(() => sessions(true));
$('show-archived').onchange = () => guard(sessions);
$('older-messages').onclick = () => guard(() => transcript(true));
$('cancel-session').onclick = () => guard(async () => { await rpc('session.cancel', { session: state.session }); await refreshCurrent(); });
$('resume-session').onclick = () => guard(async () => { await mutation('session.resume', { session: state.session }); await refreshCurrent(); });
$('rename-session').onclick = () => guard(async () => {
  const value = await form('重命名会话', '', [{ name: 'title', label: '会话名称', value: title(), maxLength: 256 }]);
  if (value) { await rpc('session.update', { session: state.session, title: value.title }); await refreshCurrent(); }
});
$('archive-session').onclick = () => guard(async () => { const archived = state.transcript?.metadata?.archived; await rpc('session.update', { session: state.session, archived: !archived }); await refreshCurrent(); });
$('fork-session').onclick = () => guard(async () => {
  const value = await form('创建会话分支', '从最近已关闭的 turn 接续对话。分支共享工作区，使用当前安装。', [{ name: 'title', label: '新会话名称', value: `${title()} · 分支`, maxLength: 256 }], '创建分支');
  if (value) { const target = uid('session'); await rpc('session.fork', { source: state.session, target }); await rpc('session.update', { session: target, title: value.title }); await selectSession(target); }
});
function sessionDetails(open) {
  $('session-details').hidden = !open;
  $('session-details-toggle').setAttribute('aria-expanded', String(open));
}
$('session-details-toggle').onclick = () => sessionDetails($('session-details').hidden);
$('close-session-details').onclick = () => { sessionDetails(false); $('session-details-toggle').focus(); };
$('start-job').onclick = () => guard(startJob);
$('more-jobs').onclick = () => guard(() => jobs(true));
$('close-job').onclick = () => { state.job = null; $('job-detail').hidden = true; };
$('job-stream').onchange = () => guard(async () => { state.outputOffset = 1; await output(); });
$('more-output').onclick = () => guard(async () => { state.outputOffset = state.outputNext; await output(); });
$('cancel-job').onclick = () => guard(async () => { await rpc('job.cancel', { 'job-id': state.job['job/id'] }); await jobs(); });
$('resume-job').onclick = () => guard(() => managed('job_manager', { action: 'resume', job_id: state.job['job/id'] }));
$('start-host').onclick = () => guard(async () => hostEvent(await api('host/start', {})));
$('stop-host').onclick = () => guard(async () => { if (await form('停止宿主', '停止接受新工作，并等待已发出的操作结算。之后可以重新启动，显式恢复未完成的会话。', [], '停止宿主')) hostEvent(await api('host/stop', {})); });
$('export-session').onclick = () => guard(async () => {
  const archive = await rpc('session.export', { session: state.session });
  const url = URL.createObjectURL(new Blob([JSON.stringify(archive)], { type: 'application/json' }));
  const link = node('a'); link.href = url; link.download = `${state.session}.json`; link.click(); setTimeout(() => URL.revokeObjectURL(url), 1000);
});
$('import-session').onclick = () => $('import-file').click();
$('import-file').onchange = () => guard(async () => {
  const file = $('import-file').files[0]; $('import-file').value = '';
  if (!file) return;
  if (file.size > 15 * 1024 * 1024) throw new Error('浏览器导入上限为 15 MiB。更大的档案请使用本机 RPC 的 path 导入。');
  const archive = JSON.parse(await file.text());
  const value = await form('导入会话', '导入已关闭边界的对话，并保留来源档案。', [{ name: 'title', label: '会话名称', value: file.name.replace(/\.json$/, '').slice(0, 256), maxLength: 256 }], '导入');
  if (value) { const session = uid('session'); await rpc('session.import', { session, archive }); await rpc('session.update', { session, title: value.title }); await selectSession(session); }
});
$('menu-toggle').onclick = () => { const open = $('sidebar').classList.toggle('open'); $('menu-toggle').setAttribute('aria-expanded', String(open)); };
document.querySelectorAll('[data-view]').forEach(button => { button.onclick = () => showView(button.dataset.view); });
document.querySelectorAll('[data-prompt]').forEach(button => { button.onclick = () => { $('message').value = button.dataset.prompt; $('message').focus(); }; });
document.addEventListener('keydown', event => { if (event.key.toLowerCase() === 'n' && !event.ctrlKey && !event.metaKey && !event.altKey && !['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement.tagName) && !$('form-dialog').open) guard(newSession); });
setInterval(() => { if (running() && state.connected && state.view === 'jobs' && !document.hidden) scheduleRefresh(); }, 3000);
showView(state.view);
pendingRequest(JSON.parse(sessionStorage.getItem('cordure.pending-request') || 'null'));
if (!token) {
  const value = await form('连接本地工作台', '使用终端打印的完整链接打开工作台，或填写该链接 #connect= 后的连接密钥。', [{ name: 'token', label: '连接密钥', type: 'password' }], '连接');
  if (value) { token = value.token.trim(); sessionStorage.setItem('cordure.connection', token); }
}
if (token) observe();
else { notice('尚未连接。请使用终端打印的完整链接。'); state.connected = false; renderHost(); }
