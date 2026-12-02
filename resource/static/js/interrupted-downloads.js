(() => {
  'use strict';
  const endpoint = '/api/interrupted-downloads';
  const get = name => document.getElementById(`interruptedDownloads${name}`);
  const pending = new Set();
  let items = [];
  let dismissed = false;
  let requestVersion = 0;
  let actionError = '';
  let readError = '';

  function render() {
    const panel = get('Panel');
    const entry = get('Entry');
    const list = get('List');
    const active = document.activeElement;
    const hadListFocus = list.contains(active);
    const status = get('Message');
    const message = [actionError, readError].filter(Boolean).join('。');
    if(status.textContent !== message) status.textContent = message;
    status.hidden = !message;
    const show = items.length > 0 || !!message;
    const hideFocusedControl = !show && (panel.contains(active) || entry.contains(active));
    panel.hidden = !show || dismissed;
    entry.hidden = !show || !dismissed;
    get('Count').textContent = items.length ? `${items.length} 项待处理` : '';
    get('Note').hidden = !items.length;
    get('OpenLabel').textContent = items.length ? `查看未完成下载（${items.length}）` : '查看未完成下载';

    const fragment = document.createDocumentFragment();
    let focusTarget;
    for(const item of items) {
      const row = document.getElementById('interruptedDownloadItem').content.cloneNode(true);
      row.querySelector('.interrupted-title').textContent = item.title || item.url || '未命名下载';
      const url = row.querySelector('.interrupted-url');
      if(item.title && item.url && item.title !== item.url) {
        url.textContent = item.url;
        url.hidden = false;
      }
      const meta = [];
      if(Number.isFinite(item.bytes) && item.bytes >= 0) {
        const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
        let size = item.bytes, unit = 0;
        while(size >= 1024 && unit < units.length - 1) { size /= 1024; unit++; }
        meta.push(`已保存 ${Number(size.toFixed(1))} ${units[unit]}`);
      }
      if(Number.isFinite(item.updated_at) && item.updated_at > 0) {
        const date = new Date(item.updated_at * 1000);
        if(!Number.isNaN(date.getTime())) meta.push(`缓存更新于 ${date.toLocaleString('zh-CN')}`);
      }
      row.querySelector('.interrupted-meta').textContent = meta.join(' · ');
      const reason = row.querySelector('.interrupted-reason');
      reason.textContent = item.reason || '';
      reason.hidden = !item.reason;
      for(const button of row.querySelectorAll('button')) {
        button.dataset.interruptedId = item.id;
        const action = button.dataset.interruptedAction;
        button.disabled = item.available !== true || pending.has(item.id) || (action === 'resume' && item.can_resume === false);
        if(!button.disabled && item.id === active?.dataset.interruptedId && action === active.dataset.interruptedAction) focusTarget = button;
      }
      fragment.append(row);
    }
    list.replaceChildren(fragment);
    if(hideFocusedControl) document.getElementById('urlInput')?.focus({preventScroll:true});
    else if(hadListFocus && !panel.hidden) (focusTarget || get('Refresh')).focus({preventScroll:true});
  }

  async function refresh() {
    const version = ++requestVersion;
    try {
      const result = await window.api(endpoint);
      if(version !== requestVersion) return;
      if(!Array.isArray(result?.items)) throw new Error(result?.error || '服务器未返回列表');
      items = result.items;
      readError = '';
    } catch(error) {
      if(version !== requestVersion) return;
      readError = `读取未完成下载失败，请刷新重试。${error.message}`;
    }
    if(!items.length && !actionError && !readError) dismissed = false;
    render();
  }

  async function runAction(event) {
    const button = event.target.closest('button[data-interrupted-action]');
    if(!button || button.disabled) return;
    const {interruptedId:id, interruptedAction:action} = button.dataset;
    if(pending.has(id)) return;
    if(action === 'delete' && !window.confirm('删除此项的未完成下载缓存？下次下载时将无法使用这些缓存。')) return;

    pending.add(id);
    actionError = '';
    render();
    try {
      const result = await window.api(endpoint, {method:'POST', body:JSON.stringify({id, action})});
      if(result?.ok !== true) throw new Error(result?.error || '服务器未确认操作成功');
    } catch(error) {
      pending.delete(id);
      actionError = `${action === 'resume' ? '继续下载' : '删除缓存'}失败：${error.message}`;
      render();
      refresh();
      return;
    }
    pending.delete(id);
    items = items.filter(item => item.id !== id);
    render();
    window.showToast(action === 'resume' ? '已提交继续下载' : '已删除缓存', 'success');
    if(action === 'resume') window.loadTasks();
    refresh();
  }

  function init() {
    get('Refresh').addEventListener('click', () => {
      actionError = '';
      refresh();
    });
    get('Later').addEventListener('click', () => {
      dismissed = true;
      render();
      get('Open').focus({preventScroll:true});
    });
    get('Open').addEventListener('click', () => {
      dismissed = false;
      render();
      get('Refresh').focus({preventScroll:true});
      refresh();
    });
    get('List').addEventListener('click', runAction);
    refresh();
  }

  window.InterruptedDownloadsUI = {init, refresh};
})();
