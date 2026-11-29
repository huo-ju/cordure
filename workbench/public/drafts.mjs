const empty = () => ({ text: '', mode: 'auto', revision: null });
const keyFor = (store, session) => `cordure.draft.${JSON.stringify([store, session])}`;
const decode = value => {
  if (!value) return empty();
  const item = JSON.parse(value);
  if (typeof item.text !== 'string' || !['auto', 'follow-up', 'steer'].includes(item.mode) || (typeof item.revision !== 'string' && item.revision !== null)) throw new Error('Invalid draft');
  if (item.title !== undefined && (typeof item.title !== 'string' || item.title.length > 256)) throw new Error('Invalid draft title');
  return item;
};

// Browser-local drafts never submit work. The per-tab backup also preserves a
// conflicting or unsaved edit across refresh without replacing another tab.
export class Drafts {
  constructor(changed, inventory = () => {}) { this.changed = changed; this.inventory = inventory; this.models = new Map(); this.scanned = new Set(); this.key = null; }
  read(key) { return decode(localStorage.getItem(key)); }
  backup(model) {
    try { sessionStorage.setItem(`${model.key}.backup`, JSON.stringify({ value: model.value, base: model.base })); return true; }
    catch { return false; }
  }
  notify(model) { if (model.key === this.key) this.changed(model); this.inventory(); }
  model(key) {
    let model = this.models.get(key);
    if (!model) {
      const [store, session] = JSON.parse(key.slice('cordure.draft.'.length));
      model = { key, store, session, value: empty(), base: null, status: 'saved' };
      try {
        const value = this.read(key);
        model.value = value; model.base = value.revision;
      } catch { model.status = 'unsaved'; }
      try {
        const backup = JSON.parse(sessionStorage.getItem(`${key}.backup`) || 'null');
        if (backup) {
          const remoteRevision = model.base;
          model.value = decode(JSON.stringify(backup.value)); model.base = backup.base;
          model.status = remoteRevision === backup.base ? 'tab-only' : 'conflict';
        }
      } catch { model.status = 'unsaved'; }
      this.models.set(key, model);
    }
    return model;
  }
  scan(store) {
    if (this.scanned.has(store)) return;
    this.scanned.add(store);
    for (const storageName of ['localStorage', 'sessionStorage']) {
      try {
        const storage = window[storageName];
        for (let index = 0; index < storage.length; index++) {
          const key = storage.key(index).replace(/\.backup$/, '');
          if (!key.startsWith('cordure.draft.')) continue;
          try {
            const ids = JSON.parse(key.slice('cordure.draft.'.length));
            if (Array.isArray(ids) && ids.length === 2 && ids[0] === store && (ids[1] === null || typeof ids[1] === 'string')) this.model(key);
          } catch {}
        }
      } catch {}
    }
  }
  list(store) {
    return [...this.models.values()].filter(model => model.store === store && (model.value.text || model.value.title))
      .map(model => ({ session: model.session, title: model.value.title || model.value.text.trim().slice(0, 32) || '新的工作' }));
  }
  select(store, session) {
    this.key = store ? keyFor(store, session) : null;
    if (!this.key) { this.changed({ value: empty(), status: 'unbound' }); this.inventory(); return; }
    this.scan(store);
    this.reconcile(this.model(this.key));
  }
  reconcile(model = this.models.get(this.key)) {
    if (!model) return;
    try {
      const remote = this.read(model.key);
      if (remote.revision !== model.base) { model.status = 'conflict'; this.backup(model); }
    } catch { model.status = 'unsaved'; }
    this.notify(model);
  }
  edit(text, mode, title) {
    const model = this.models.get(this.key);
    if (!model) return;
    model.value = { text, mode, title: title ?? model.value.title, revision: crypto.randomUUID() };
    this.persist(model);
  }
  persist(model, force = false) {
    const backedUp = this.backup(model);
    try {
      const remote = this.read(model.key);
      if (!force && remote.revision !== model.base) model.status = 'conflict';
      else {
        localStorage.setItem(model.key, JSON.stringify(model.value));
        model.base = model.value.revision; model.status = 'saved';
        try { sessionStorage.removeItem(`${model.key}.backup`); } catch {}
      }
    } catch { model.status = backedUp ? 'tab-only' : 'unsaved'; }
    this.notify(model);
  }
  resolve(useRemote) {
    const model = this.models.get(this.key);
    if (!model) return;
    if (!useRemote) { this.persist(model, true); return; }
    try {
      model.value = this.read(model.key); model.base = model.value.revision; model.status = 'saved';
      try { sessionStorage.removeItem(`${model.key}.backup`); } catch {}
    } catch { model.status = 'unsaved'; }
    this.notify(model);
  }
  retry() { const model = this.models.get(this.key); if (model) this.persist(model); }
  snapshot() { const model = this.models.get(this.key); return model && { ...model.value }; }
  acknowledge(store, session, revision) {
    if (!revision) return;
    const key = keyFor(store, session), model = this.models.get(key);
    try {
      const remote = this.read(key);
      if (remote.revision === revision) localStorage.removeItem(key);
      if (model?.value.revision === revision) {
        model.value = this.read(key); model.base = model.value.revision; model.status = 'saved';
        try { sessionStorage.removeItem(`${key}.backup`); } catch {}
        this.notify(model);
      }
    } catch {
      // A confirmed request must not erase a newer edit, even when persistence
      // is unavailable. Keep a visible warning and the in-memory draft.
      if (model) { model.status = 'unsaved'; this.notify(model); }
    }
  }
  move(store, from, to) {
    const value = this.snapshot();
    this.select(store, to);
    if (value) { this.edit(value.text, value.mode, value.title); this.acknowledge(store, from, value.revision); }
  }
  storageEvent(event) {
    if (event.storageArea !== localStorage) return;
    if (event.key?.startsWith('cordure.draft.') && !this.models.has(event.key)) {
      try {
        const ids = JSON.parse(event.key.slice('cordure.draft.'.length));
        if (Array.isArray(ids) && ids.length === 2 && this.scanned.has(ids[0]) && (ids[1] === null || typeof ids[1] === 'string')) this.model(event.key);
      } catch {}
    }
    for (const model of this.models.values()) if (event.key === null || event.key === model.key) this.reconcile(model);
  }
}
