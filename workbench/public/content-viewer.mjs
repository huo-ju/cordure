const PAGE_SIZE = 8192;
const filename = value => value.replace(/[\\/\u0000-\u001f]/g, '_').slice(0, 180) || 'content.txt';

export function downloadText(text, name, type = 'text/plain;charset=utf-8') {
  const url = URL.createObjectURL(new Blob([text], { type }));
  const link = document.createElement('a'); link.href = url; link.download = filename(name); link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export class ContentViewer {
  constructor(dialog) {
    this.dialog = dialog;
    this.element = id => dialog.querySelector(`#content-${id}`);
    this.element('close').onclick = () => this.close();
    dialog.addEventListener('close', () => { if (!dialog.open) this.source = null; });
    this.element('previous').onclick = () => this.load(Math.max(0, this.page.offset - PAGE_SIZE));
    this.element('next').onclick = () => this.load(this.page['next-offset']);
    this.element('retry').onclick = () => this.load(this.offset);
    this.element('copy').onclick = () => this.collect('copy');
    this.element('download').onclick = () => this.collect('download');
  }
  close() { this.source = null; if (this.dialog.open) this.dialog.close(); }
  check() { if (this.source && !this.source.valid()) this.close(); }
  active(source) { return this.source === source && this.dialog.open && source.valid(); }
  async open(source) {
    this.close();
    if (!source.valid()) return;
    this.source = source; this.page = null; this.sha256 = null; this.busy = false;
    this.element('title').textContent = source.title;
    this.element('description').textContent = source.description || '按页查看原文；复制和下载会读取全部内容。';
    this.element('body').textContent = '';
    this.dialog.showModal();
    await this.load(0);
  }
  controls() {
    this.element('previous').disabled = this.busy || !this.page || this.page.offset === 0;
    this.element('next').disabled = this.busy || !this.page || this.page['next-offset'] === null;
    for (const id of ['copy', 'download']) this.element(id).disabled = this.busy || !this.page;
    this.element('retry').disabled = this.busy;
    this.element('body').setAttribute('aria-busy', String(this.busy));
  }
  error(error, source) {
    if (!this.active(source) || error.stale) return;
    this.element('error').textContent = error.code === 'content/changed'
      ? '内容已发生变化。请关闭后重新打开，以读取同一版本的完整内容。' : error.message;
    this.element('error').hidden = false;
    this.element('retry').hidden = error.code === 'content/changed';
  }
  async read(source, offset, sha256 = this.sha256) {
    const page = await source.read({ offset, limit: PAGE_SIZE, ...(sha256 ? { sha256 } : {}) });
    if (!this.active(source)) { const error = new Error('内容查看已关闭'); error.stale = true; throw error; }
    const count = [...page.text].length;
    if (page.offset !== offset || !Number.isSafeInteger(page.total) || page.total < offset + count
        || !/^[a-f0-9]{64}$/.test(page.sha256) || (sha256 && page.sha256 !== sha256)
        || (page['next-offset'] !== null && (page['next-offset'] !== offset + count || count === 0))
        || (page['next-offset'] === null && offset + count !== page.total)) throw new Error('内容分页响应无效，请重新打开。');
    return page;
  }
  async load(offset) {
    const source = this.source;
    if (!source || this.busy) return;
    this.busy = true; this.offset = offset;
    this.element('status').textContent = '正在读取内容…';
    this.element('error').hidden = true; this.element('retry').hidden = true;
    this.controls();
    try {
      const page = await this.read(source, offset);
      this.page = page; this.sha256 = page.sha256;
      this.element('body').textContent = page.text;
      this.element('body').scrollTop = 0;
      this.element('status').textContent = page.total
        ? `字符 ${page.offset + 1}–${page['next-offset'] ?? page.total} / ${page.total}` : '内容为空';
    } catch (error) { this.error(error, source); }
    finally { if (this.active(source)) { this.busy = false; this.controls(); } }
  }
  async collect(kind) {
    const source = this.source;
    if (!source || this.busy || !this.page) return;
    this.busy = true; this.element('error').hidden = true; this.element('retry').hidden = true; this.controls();
    try {
      const chunks = [];
      let offset = 0;
      do {
        const page = await this.read(source, offset);
        chunks.push(page.text);
        offset = page['next-offset'];
        this.element('status').textContent = `正在读取全文：${offset ?? page.total} / ${page.total} · 关闭窗口可取消`;
      } while (offset !== null);
      const text = chunks.join('');
      if (kind === 'copy') {
        try { await navigator.clipboard.writeText(text); }
        catch { throw new Error('无法访问剪贴板，可改用“下载全文”。'); }
      }
      else downloadText(text, source.filename);
      if (this.active(source)) this.element('status').textContent = kind === 'copy' ? '已复制完整内容' : '已下载完整内容';
    } catch (error) { this.error(error, source); }
    finally { if (this.active(source)) { this.busy = false; this.controls(); } }
  }
}
