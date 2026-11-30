// 使用实际 WebUI 模板和脚本，网络接口由合成响应代替。
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {pathToFileURL} from 'node:url';

const {Window} = await import(process.env.FANBOX_DOM_MODULE || pathToFileURL('temp/fanbox-ui-qa/node_modules/happy-dom/lib/index.js').href);
const template = fs.readFileSync('resource/templates/index.html', 'utf8').replace(/<script[\s\S]*?<\/script>/g, '');
const scripts = ['theme.js', 'settings-controls.js', 'interrupted-downloads.js', 'app.js']
  .map(name => fs.readFileSync(`resource/static/js/${name}`, 'utf8'));
const endpoint = '/api/interrupted-downloads';
const saved = {
  id: 'sample', title: '示例 <片段>', url: 'https://example.com/media',
  bytes: 15 * 1024 ** 3, updated_at: 1793376000, available: true
};
const settle = async () => { for(let i = 0; i < 30; i++) await Promise.resolve(); };

async function page(items, run) {
  const w = new Window({url:'http://127.0.0.1:19876', settings:{disableCSSFileLoading:true, disableJavaScriptFileLoading:true}});
  let request = () => ({items});
  let eventStream;
  let reconnect;
  const actions = [];
  try {
    w.document.write(template);
    w.SESSION_TOKEN = 'fixture-token';
    w.EventSource = class {
      constructor() { eventStream = this; }
      close() {}
    };
    const setTimeout = w.setTimeout.bind(w);
    w.setTimeout = (handler, delay, ...args) => {
      if(handler === w.connectSSE) { reconnect = handler; return 1000; }
      return setTimeout(handler, delay, ...args);
    };
    w.fetch = async (path, options) => {
      let response = {};
      if(path === endpoint) {
        const body = options.method === 'POST' ? JSON.parse(options.body) : null;
        if(body) actions.push(body);
        response = await request(body);
      } else if(path === '/api/config') {
        response = {config:{PLATFORM:'YouTube', BROWSER_NAME:'chrome', THREADS:1, SPEED_LIMIT:0}};
      }
      return new w.Response(JSON.stringify(response), {
        status: response.error ? 409 : 200,
        headers:{'Content-Type':'application/json'}
      });
    };
    scripts.forEach(source => w.eval(source));
    await settle();
    const byId = id => w.document.getElementById(`interruptedDownloads${id}`);
    const button = action => byId('List').querySelector(`button[data-interrupted-action="${action}"]`);
    await run({
      w, byId, button, actions,
      reply: handler => { request = handler; },
      emit: () => eventStream.onmessage({data:JSON.stringify({type:'interrupted_downloads'})}),
      reconnect: () => {
        eventStream.onerror();
        reconnect();
        eventStream.onopen();
      }
    });
  } finally {
    await w.happyDOM.abort();
  }
}

test('启动时列出未完成下载和已保存的缓存，稍后处理后可以重新打开', () => page([saved], async ({byId, actions}) => {
  assert.equal(byId('Panel').hidden, false);
  assert.match(byId('Note').textContent, /下载器可能从头下载/);
  assert.equal(byId('Note').hidden, false);
  assert.match(byId('List').textContent, /示例 <片段>/);
  assert.match(byId('List').textContent, /15(?:\.0)? GiB/);
  assert.match(byId('List').textContent, /https:\/\/example\.com\/media/);
  assert.equal(byId('List').querySelector('片段'), null);
  byId('Later').click();
  assert.equal(byId('Panel').hidden, true);
  assert.equal(byId('Entry').hidden, false);
  assert.deepEqual(actions, []);
  byId('Open').click();
  await settle();
  assert.equal(byId('Entry').hidden, true);
  assert.equal(byId('Panel').hidden, false);
  assert.match(byId('List').textContent, /示例 <片段>/);
}));

test('继续下载只提交原记录标识，成功后移除已处理项', () => page([saved], async ({byId, button, actions, reply, w}) => {
  let remaining = [saved];
  reply(body => {
    if(!body) return {items:remaining};
    remaining = [];
    return {ok:true};
  });
  button('resume').click();
  await settle();
  assert.deepEqual(actions, [{id:saved.id, action:'resume'}]);
  assert.equal(byId('Panel').hidden, true);
  assert.equal(byId('Entry').hidden, true);
  assert.match(w.document.querySelector('.toast:last-child').textContent, /已提交继续下载/);
}));

test('删除仅在用户确认后发送，操作尚未返回时不能重复提交', () => page([saved], async ({byId, button, actions, reply, emit, w}) => {
  let remaining = [saved];
  let finish;
  reply(body => {
    if(!body) return {items:remaining};
    return new Promise(resolve => { finish = resolve; });
  });
  w.confirm = () => false;
  button('delete').click();
  assert.deepEqual(actions, []);
  w.confirm = message => {
    assert.match(message, /删除此项的未完成下载缓存/);
    return true;
  };
  button('delete').click();
  emit();
  await settle();
  assert.equal(typeof finish, 'function');
  assert.equal(button('resume').disabled, true);
  assert.equal(button('delete').disabled, true);
  button('delete').click();
  assert.deepEqual(actions, [{id:saved.id, action:'delete'}]);
  remaining = [];
  finish({ok:true});
  await settle();
  assert.equal(byId('Panel').hidden, true);
  assert.match(w.document.querySelector('.toast:last-child').textContent, /已删除缓存/);
}));

test('被占用的缓存不能操作，无法续传的缓存仍可删除', () => page([{...saved, available:false, reason:'旧进程仍在写入'}], async ({byId, button, actions, reply, emit}) => {
  assert.match(byId('List').textContent, /旧进程仍在写入/);
  assert.equal(button('resume').disabled, true);
  assert.equal(button('delete').disabled, true);
  button('delete').click();
  button('resume').click();
  assert.deepEqual(actions, []);
  reply(() => ({items:[{...saved, can_resume:false, reason:'原文件夹已更改'}]}));
  emit();
  await settle();
  assert.match(byId('List').textContent, /原文件夹已更改/);
  assert.equal(button('resume').disabled, true);
  assert.equal(button('delete').disabled, false);
}));

test('继续失败时保留条目，显示服务端错误和最新的可操作状态', () => page([saved], async ({byId, button, actions, reply}) => {
  let current = saved;
  reply(body => {
    if(!body) return {items:[current]};
    current = {...saved, can_resume:false, reason:'只能删除缓存'};
    return {error:'原有下载配置已变更'};
  });
  button('resume').click();
  await settle();
  assert.deepEqual(actions, [{id:saved.id, action:'resume'}]);
  assert.match(byId('Message').textContent, /继续下载失败：原有下载配置已变更/);
  assert.match(byId('List').textContent, /示例 <片段>.*只能删除缓存/s);
  assert.equal(button('resume').disabled, true);
  assert.equal(button('delete').disabled, false);
}));

test('失败后的旧读取响应挂起时，手动刷新后可重试', () => page([saved], async ({byId, button, reply}) => {
  let release;
  reply(body => {
    if(body) return {error:'任务队列正忙'};
    if(!release) return new Promise(resolve => { release = resolve; });
    return {items:[saved]};
  });
  button('resume').click();
  await settle();
  assert.equal(typeof release, 'function');
  assert.match(byId('Message').textContent, /任务队列正忙/);
  byId('Refresh').click();
  await settle();
  assert.equal(button('resume').disabled, false);
  assert.equal(button('delete').disabled, false);
  release({items:[{...saved, available:false}]});
  await settle();
  assert.equal(button('resume').disabled, false);
}));

test('后台刷新保留操作错误，手动刷新后清除', () => page([saved], async ({byId, button, reply, emit}) => {
  reply(body => body ? {error:'任务队列正忙'} : {items:[saved]});
  button('resume').click();
  await settle();
  assert.match(byId('Message').textContent, /任务队列正忙/);
  emit();
  await settle();
  assert.match(byId('Message').textContent, /任务队列正忙/);
  byId('Refresh').click();
  await settle();
  assert.equal(byId('Message').hidden, true);
}));

test('空列表保持隐藏，SSE 发现新记录时打开，用户稍后处理后保持收起', () => page([], async ({byId, reply, emit}) => {
  assert.equal(byId('Panel').hidden, true);
  assert.equal(byId('Entry').hidden, true);
  reply(() => ({items:[saved]}));
  emit();
  await settle();
  assert.equal(byId('Panel').hidden, false);
  byId('Later').click();
  reply(() => ({items:[saved, {...saved, id:'new', title:'另一个任务'}]}));
  emit();
  await settle();
  assert.equal(byId('Panel').hidden, true);
  assert.match(byId('Open').textContent, /（2）/);
}));

test('读取失败给出重试入口，刷新后显示最新列表', () => page([], async ({byId, reply, emit}) => {
  reply(() => ({error:'读取中断'}));
  emit();
  await settle();
  assert.equal(byId('Panel').hidden, false);
  assert.match(byId('Message').textContent, /读取中断/);
  reply(() => ({items:[saved]}));
  byId('Refresh').click();
  await settle();
  assert.equal(byId('Message').hidden, true);
  assert.match(byId('List').textContent, /示例 <片段>/);
}));

test('重连时重新读取断线期间新增的缓存', () => page([], async ({byId, reply, reconnect}) => {
  assert.equal(byId('Panel').hidden, true);
  reply(() => ({items:[saved]}));
  reconnect();
  await settle();
  assert.equal(byId('Panel').hidden, false);
  assert.match(byId('List').textContent, /示例 <片段>/);
}));
