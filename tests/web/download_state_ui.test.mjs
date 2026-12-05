// 合成 SSE 和本地 DOM 验证；不启动下载、不读取用户配置或连接服务。
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import {execFileSync} from 'node:child_process';
import {pathToFileURL} from 'node:url';

const {Window}=await import(process.env.FANBOX_DOM_MODULE||pathToFileURL('temp/fanbox-ui-qa/node_modules/happy-dom/lib/index.js').href);
const template=fs.readFileSync('resource/templates/index.html','utf8').replace(/<script[\s\S]*?<\/script>/g,'');
const app=fs.readFileSync('resource/static/js/app.js','utf8').replace(/^init\(\);$/m,'');
const audio=fs.readFileSync('resource/static/js/audio-convert.js','utf8');
const defaults=JSON.parse(execFileSync(process.env.PYTHON_EXECUTABLE||'python',[
  '-B','-c','import json;from video_downloader.core.constants import DEFAULT_CONFIG;print(json.dumps(DEFAULT_CONFIG))'
],{encoding:'utf8'}));
const startButtons=['btnStart','btnWithnyLive','btnSubtitleDownload','btnCoverDownload'];

async function page(run){
  const w=new Window({url:'http://localhost:19876',settings:{disableCSSFileLoading:true,disableJavaScriptFileLoading:true}});
  let source;
  try{
    w.document.write(template);
    w.SESSION_TOKEN='fixture-token';
    w.EventSource=class {constructor(){source=this;}close(){}};
    w.setTimeout=()=>1;
    w.eval(app);w.eval(audio);
    w.api=async()=>({recordings:[],presets:[],history:[]});
    w.connectSSE();
    await run(w,(type,data,extra={})=>source.onmessage({data:JSON.stringify({type,data,...extra})}));
  }finally{await w.happyDOM.abort();}
}

for(const [name,state,startDisabled,stopDisabled] of [
  ['running',{running:true,phase:'running'},true,false],
  ['stopping',{running:true,phase:'stopping'},true,true],
  ['suspended',{running:false,phase:'suspended'},true,true],
  ['idle',{running:false,phase:'idle'},false,true],
]){
  for(const event of ['ready','download_state']){
    test(`${event} applies the ${name} task slot to every download entry`,()=>page((w,send)=>{
      send(event,{...state,generation:7});
      for(const id of startButtons)assert.equal(w.document.getElementById(id).disabled,startDisabled,id);
      assert.equal(w.document.getElementById('btnStop').disabled,stopDisabled);
      for(const button of w.document.querySelectorAll('button[onclick^="startAudio"]'))
        assert.equal(button.disabled,startDisabled,button.getAttribute('onclick'));
    }));
  }
}

test('task-scoped state does not occupy the shared download slot',()=>page((w,send)=>{
  send('ready',{running:false,phase:'idle',tasks:[]});
  send('download_state',{running:true,phase:'running'},{task_id:'another-task'});
  for(const id of startButtons)assert.equal(w.document.getElementById(id).disabled,false,id);
}));

test('queued task mode work still permits a new task and enables stop',()=>page((w,send)=>{
  send('ready',{running:false,phase:'idle',tasks:[{id:'task-1',status:'queued',label:'合成任务',items:[]}]});
  for(const id of startButtons)assert.equal(w.document.getElementById(id).disabled,false,id);
  assert.equal(w.document.getElementById('btnStop').disabled,false);
  send('download_state',{running:false,phase:'idle',generation:2});
  assert.equal(w.document.getElementById('btnStop').disabled,false);
  assert.match(w.document.getElementById('taskList').textContent,/合成任务/);
}));

test('task progress reserves 100% for completed work',()=>page((w,send)=>{
  const url='https://youtu.be/jNQXAC9IVRw';
  const list=w.document.getElementById('taskList');
  const show=(progress,status='running',stage='video')=>{
    const item={status,progress,stage,urls:[url],message:'正在下载...',
      speed:status==='running'?'1.98MiB/s':'',eta:status==='running'?'23:15':''};
    send('task_snapshot',{tasks:[{...item,id:'progress-task',kind:'download',label:url,items:[item]}]});
  };

  show(99.5);
  w.toggleTask('progress-task');
  for(const progress of [99.5,100]){
    show(progress);
    assert.equal(list.querySelector('.tpct').textContent,'99%',String(progress));
    assert.match(list.querySelector('.tdurl').textContent,/99%/);
    assert.equal(list.querySelector('.task-row').style.getPropertyValue('--p'),'99%');
    assert.match(list.querySelector('.tmeta').textContent,/ETA 23:15/);
  }
  show(5,'running','audio');
  assert.equal(list.querySelector('.tpct').textContent,'5%');
  show(100,'completed','audio');
  assert.equal(list.querySelector('.tpct').textContent,'100%');
  assert.match(list.querySelector('.tdurl').textContent,/100%/);
  assert.doesNotMatch(list.querySelector('.tmeta').textContent,/ETA/);
}));

test('legacy ready log arrays remain supported and release the shared slot',()=>page((w,send)=>{
  send('download_state',{running:true,phase:'running',generation:1});
  send('ready',[{time:'12:00:00',msg:'旧格式日志',level:'info'}]);
  for(const id of startButtons)assert.equal(w.document.getElementById(id).disabled,false,id);
  assert.match(w.document.getElementById('logBox').textContent,/旧格式日志/);
}));

test('settings save without the retired log control keeps working switches',()=>page(async w=>{
  w.document.getElementById('sw_log')?.remove();
  w.applyConfig({...structuredClone(defaults),ENABLE_LOG:0,EMBED_META:0,DOWNLOAD_THUMB:1});
  w.toggleSwitch(w.document.getElementById('sw_meta'));
  w.toggleSwitch(w.document.getElementById('sw_thumb'));
  let saved;
  const notices=[];
  w.api=async(path,options)=>{assert.equal(path,'/api/save-config');saved=JSON.parse(options.body);return {ok:true};};
  w.showToast=(message,level)=>notices.push({message,level});
  await w.saveSettings();
  assert.equal(saved.EMBED_META,1);
  assert.equal(saved.DOWNLOAD_THUMB,0);
  assert.equal(Object.hasOwn(saved,'ENABLE_LOG'),false);
  assert.equal(notices.at(-1).level,'success');
}));

test('an early download click cannot overwrite configuration still loading',()=>page(async w=>{
  const calls=[];
  let deliverConfig;
  const saved={...structuredClone(defaults),PROXY_ENABLED:1,YTDLP_DEFAULT_ARGS:'--no-playlist'};
  w.api=async (path,options)=>{
    calls.push([path,options]);
    if(path==='/api/config')return new Promise(resolve=>{deliverConfig=resolve;});
    return {ok:true};
  };
  const pending=w.loadConfig();
  w.document.getElementById('urlInput').value='https://www.youtube.com/watch?v=fixture';
  await w.startDl();
  assert.deepEqual(calls.map(([path])=>path),['/api/config']);
  assert.match(w.document.querySelector('.toast:last-child').textContent,/设置正在加载/);
  deliverConfig({version:'fixture',config:saved});
  await pending;
  await w.saveSettings();
  const payload=JSON.parse(calls.at(-1)[1].body);
  assert.equal(payload.PROXY_ENABLED,1);
  assert.equal(payload.YTDLP_DEFAULT_ARGS,'--no-playlist');
}));

test('a failed config read can be retried without saving default form values',()=>page(async w=>{
  let reads=0;
  let writes=0;
  w.api=async path=>{
    if(path==='/api/config'){
      if(++reads===1)throw new Error('connection interrupted');
      return {version:'fixture',config:structuredClone(defaults)};
    }
    writes++;
    return {ok:true};
  };
  await assert.rejects(w.loadConfig(),/connection interrupted/);
  await w.saveSettings();
  assert.equal(reads,2);
  assert.equal(writes,0);
  await w.saveSettings();
  assert.equal(writes,1);
}));

test('a confirmed YouTube replay is submitted as a watch URL with the task arguments',()=>page(async w=>{
  const url='https://www.youtube.com/live/UpYrR2rLdRg';
  const replayUrl='https://www.youtube.com/watch?v=UpYrR2rLdRg';
  const requests=[];
  w.applyConfig({...structuredClone(defaults),LIVE_MODE:'wait'});
  w.api=async(path,options)=>{
    requests.push([path,JSON.parse(options.body)]);
    if(path==='/api/live/inspect')return {is_live_target:true,status:'ended',platform:'YouTube',replay_url:replayUrl};
    return {ok:true};
  };
  await w.doStartDl(url,undefined,undefined,'-f 18');
  assert.deepEqual(requests,[
    ['/api/live/inspect',{url,live_mode:'wait'}],
    ['/api/start',{url:replayUrl,live_mode:'auto',custom_args:'-f 18'}],
  ]);
}));

test('an ended live stream with an unavailable replay shows its error',()=>page(async w=>{
  const url='https://www.youtube.com/live/UpYrR2rLdRg';
  const error='YouTube 直播已结束，暂未取得可下载的回放格式。';
  w.api=async path=>{
    assert.equal(path,'/api/live/inspect');
    return {is_live_target:true,status:'ended',platform:'YouTube',error,probe_error:error};
  };
  const pending=w.prepareLiveTask(url);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(w.document.getElementById('liveNoticeSummary').textContent,error);
  w.confirmLiveNotice();
  assert.equal(await pending,null);
}));

test('YouTube 播放列表按勾选的视频提交一个批次，保留本次参数',()=>page(async w=>{
  const inputUrl='https://youtu.be/jNQXAC9IVRw?list=PLsynthetic&index=2';
  w.applyConfig(structuredClone(defaults));
  w.document.getElementById('urlInput').value=inputUrl;
  const args=w.document.getElementById('task_ytdlp_args');
  args.value='--sleep-requests 1';
  const requests=[];
  let submitted;
  w.api=async(path,options)=>{
    const body=options?.body?JSON.parse(options.body):null;
    requests.push({path,body});
    if(path==='/api/youtube-playlist')return {
      url:'https://www.youtube.com/playlist?list=PLsynthetic',total:6,parts:[
        {index:1,id:'jNQXAC9IVRw',title:'首条 <示例>',duration:14,available:true},
        {index:2,title:'私有的视频',available:false},
        {index:3,id:'YE7VzlLtp-4',title:'第二条可用项',duration:31,available:true},
        {index:6,id:'UpYrR2rLdRg',title:'第三条可用项',duration:83,available:true},
      ]};
    if(path==='/api/start-urls') submitted=body;
    return {ok:true};
  };
  await w.startDl();
  assert.deepEqual(requests.filter(item=>item.path==='/api/youtube-playlist'),[
    {path:'/api/youtube-playlist',body:{url:inputUrl,custom_args:'--sleep-requests 1'}},
  ]);
  assert.equal(submitted,undefined);
  const overlay=w.document.getElementById('partSelectorOverlay');
  assert.equal(overlay.classList.contains('show'),true);
  assert.match(overlay.querySelector('.dhead').textContent,/YouTube 播放列表/);
  const items=[...overlay.querySelectorAll('input[type=checkbox]')];
  assert.deepEqual(items.map(item=>[item.value,item.disabled,item.checked]),[
    ['1',false,true],['2',true,false],['3',false,true],['6',false,true],
  ]);
  assert.match(overlay.textContent,/首条 <示例>/);
  items[2].click();
  await w.confirmPartSelection();
  assert.deepEqual(submitted,{
    urls:['https://www.youtube.com/watch?v=jNQXAC9IVRw','https://www.youtube.com/watch?v=UpYrR2rLdRg'],
    custom_args:'--sleep-requests 1',live_mode:'auto',
  });
  assert.equal(overlay.classList.contains('show'),false);
  assert.equal(args.value,'');
}));

test('B 站分 P 预览等待时不会被后续的播放列表请求覆盖',()=>page(async w=>{
  const input=w.document.getElementById('urlInput');
  const bili='https://www.bilibili.com/video/BV1xx411c7mD';
  w.fillSelect('s_bili_policy',[['select','按需选择']]);
  w.applyConfig({...structuredClone(defaults),BILI_MULTIP_POLICY:'select'});
  let finish;
  const requests=[];
  w.api=async(path,options)=>{
    requests.push({path,body:options?.body?JSON.parse(options.body):null});
    if(path==='/api/bili-playlist')return new Promise(resolve=>{finish=resolve;});
    return {ok:true};
  };
  input.value=bili;
  const loading=w.startDl();
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(typeof finish,'function');
  input.value='https://www.youtube.com/playlist?list=PLsynthetic';
  await w.startDl();
  assert.deepEqual(requests.map(item=>item.path),['/api/save-config','/api/bili-playlist']);
  finish({parts:[{index:1,title:'第一集'},{index:2,title:'第二集'}],total:2});
  await loading;
  const overlay=w.document.getElementById('partSelectorOverlay');
  assert.equal(overlay.classList.contains('show'),true);
  assert.match(overlay.textContent,/P1.*第一集/);
  assert.equal(overlay.querySelector('#btnPartDeselect').textContent,'反选');
  overlay.querySelector('input[value="1"]').click();
  await w.confirmPartSelection();
  assert.deepEqual(requests.at(-1),{path:'/api/start',body:{url:bili,bili_parts:'2'}});
}));

test('取消读取可忽略迟到的播放列表，且再次点击不会发重复请求',()=>page(async (w,send)=>{
  const url='https://www.youtube.com/playlist?list=PLsynthetic';
  w.applyConfig(structuredClone(defaults));
  w.document.getElementById('urlInput').value=url;
  w.document.getElementById('task_ytdlp_args').value='-f 18';
  let finish;
  let signal;
  const requests=[];
  w.api=async(path,options)=>{
    requests.push(path);
    if(path==='/api/youtube-playlist') {
      signal=options.signal;
      return new Promise(resolve=>{finish=resolve;});
    }
    return {ok:true};
  };
  const pending=w.startDl();
  const overlay=w.document.getElementById('partSelectorOverlay');
  assert.equal(overlay.classList.contains('show'),false,'配置先完成读取再开启弹窗');
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(overlay.classList.contains('show'),true);
  assert.match(overlay.textContent,/正在读取 YouTube 播放列表/);
  send('download_state',{running:false,phase:'idle'});
  await w.startDl();
  assert.deepEqual(requests,['/api/save-config','/api/youtube-playlist']);
  w.closePartSelector();
  assert.equal(signal.aborted,true);
  finish({parts:[{index:1,id:'jNQXAC9IVRw',available:true}],total:1});
  await pending;
  assert.equal(overlay.classList.contains('show'),false);
  assert.equal(w.document.getElementById('task_ytdlp_args').value,'-f 18');
  assert.deepEqual(requests,['/api/save-config','/api/youtube-playlist']);
}));

test('初次播放列表读取失败后保留 URL 和本次参数，允许重新读取',()=>page(async w=>{
  const url='https://www.youtube.com/playlist?list=PLsynthetic';
  w.applyConfig(structuredClone(defaults));
  const input=w.document.getElementById('urlInput');
  input.value=url;
  const args=w.document.getElementById('task_ytdlp_args');
  args.value='-f 18';
  const requests=[];
  w.api=async path=>{
    requests.push(path);
    if(path==='/api/youtube-playlist'){
      if(requests.filter(item=>item===path).length===1)throw new Error('测试连接超时');
      return {parts:[{index:2,title:'可选条目',id:'jNQXAC9IVRw'}],total:2};
    }
    return {ok:true};
  };
  const overlay=w.document.getElementById('partSelectorOverlay');
  await w.startDl();
  assert.match(w.document.querySelector('.toast:last-child').textContent,/读取 YouTube 播放列表失败：测试连接超时/);
  assert.deepEqual(requests,['/api/save-config','/api/youtube-playlist']);
  assert.equal(overlay.classList.contains('show'),false);
  assert.equal(input.value,url);
  assert.equal(args.value,'-f 18');
  await w.startDl();
  assert.equal(overlay.classList.contains('show'),true);
  assert.match(overlay.querySelector('#partList').textContent,/#2.*可选条目/);
}));

test('播放列表提交失败后保留选择，重复确认只发送一份下载请求',()=>page(async w=>{
  const url='https://www.youtube.com/watch?v=jNQXAC9IVRw&list=PLsynthetic';
  w.applyConfig(structuredClone(defaults));
  w.document.getElementById('urlInput').value=url;
  const args=w.document.getElementById('task_ytdlp_args');
  args.value='-f 18';
  const overlay=w.document.getElementById('partSelectorOverlay');
  const starts=[];
  let finish;
  w.api=async(path,options)=>{
    if(path==='/api/youtube-playlist')return {parts:[
      {index:1,title:'第一条',id:'jNQXAC9IVRw'},
      {index:5,title:'同一视频再次出现',id:'jNQXAC9IVRw'},
    ],total:1005,truncated:true};
    if(path==='/api/start-urls') {
      starts.push(JSON.parse(options.body));
      if(starts.length===1)return new Promise(resolve=>{finish=resolve;});
    }
    return {ok:true};
  };
  await w.startDl();
  assert.match(overlay.querySelector('#partSelectorMessage').textContent,/只显示已读取的 2 项.*1005 项/);
  const submitting=w.confirmPartSelection();
  assert.equal(overlay.querySelector('#btnPartConfirm').disabled,true);
  await w.confirmPartSelection();
  assert.equal(starts.length,1);
  finish({error:'任务暂时无法启动'});
  await submitting;
  assert.equal(overlay.classList.contains('show'),true);
  assert.match(w.document.querySelector('.toast:last-child').textContent,/任务暂时无法启动/);
  assert.equal(overlay.querySelectorAll('#partList input:checked').length,2);
  assert.equal(overlay.querySelector('#btnPartConfirm').disabled,false);
  assert.equal(args.value,'-f 18');
  await w.confirmPartSelection();
  assert.deepEqual(starts,[
    {urls:['https://www.youtube.com/watch?v=jNQXAC9IVRw'],custom_args:'-f 18',live_mode:'auto'},
    {urls:['https://www.youtube.com/watch?v=jNQXAC9IVRw'],custom_args:'-f 18',live_mode:'auto'},
  ]);
  assert.equal(overlay.classList.contains('show'),false);
  assert.equal(args.value,'');
}));

test('手动指定播放列表范围时沿用原链接和本次参数',()=>page(async w=>{
  const url='https://www.youtube.com/watch?v=jNQXAC9IVRw&list=PLsynthetic';
  w.applyConfig(structuredClone(defaults));
  w.document.getElementById('urlInput').value=url;
  w.document.getElementById('task_ytdlp_args').value='--no-playlist';
  const requests=[];
  w.api=async(path,options)=>{
    requests.push({path,body:options?.body?JSON.parse(options.body):null});
    return path==='/api/youtube-playlist'?{manual_selection:true}:{ok:true};
  };
  await w.startDl();
  assert.deepEqual(requests.slice(1),[
    {path:'/api/youtube-playlist',body:{url,custom_args:'--no-playlist'}},
    {path:'/api/start',body:{url,custom_args:'--no-playlist'}},
  ]);
  assert.equal(w.document.getElementById('partSelectorOverlay').classList.contains('show'),false);
}));

test('普通单视频、直播链接和多链接继续走原入口',()=>page(async w=>{
  w.applyConfig(structuredClone(defaults));
  const input=w.document.getElementById('urlInput');
  const calls=[];
  w.api=async path=>{calls.push(path);return {ok:true};};
  for(const [url,expected] of [
    ['https://www.youtube.com/watch?v=jNQXAC9IVRw',['/api/save-config','/api/start']],
    ['https://www.youtube.com/live/UpYrR2rLdRg?list=PLsynthetic',['/api/save-config','/api/live/inspect','/api/start']],
    ['https://www.youtube.com/playlist?list=PLsynthetic\nhttps://www.youtube.com/watch?v=jNQXAC9IVRw',['/api/save-config','/api/start-urls']],
  ]) {
    calls.length=0;
    input.value=url;
    await w.startDl();
    await new Promise(resolve=>setImmediate(resolve));
    assert.deepEqual(calls,expected);
  }
}));

test('B 站直播仅录音入口默认关闭，并只对单个明确直播间开放',()=>page(w=>{
  const input=w.document.getElementById('urlInput');
  const row=w.document.getElementById('bilibiliAudioOnlyRow');
  const toggle=w.document.getElementById('bilibiliAudioOnly');
  assert.ok(row,'下载页应有 B 站直播仅录音入口');
  assert.equal(row.hidden,true);
  assert.equal(toggle.checked,false);
  for(const url of ['https://live.bilibili.com/12345','https://live.bilibili.com:443/12345/?broadcast_type=0']){
    input.value=url;
    w.autoGrowUrlInput();
    assert.equal(row.hidden,false,url);
    assert.equal(toggle.disabled,false,url);
  }
  toggle.checked=true;
  for(const value of [
    'https://www.bilibili.com/video/BV1xx411c7mD', 'https://www.twitch.tv/test',
    'https://live.bilibili.com/12345\nhttps://live.bilibili.com/23456',
    'https://user@live.bilibili.com/12345', 'https://live.bilibili.com:80/12345',
    'https://live.bilibili.com/p/../12345', 'https://live.bilibili.com/1234567890123',
  ]){
    input.value=value;
    w.autoGrowUrlInput();
    assert.equal(row.hidden,true,value);
    assert.equal(toggle.checked,false,'切换链接后不沿用之前的音频选择');
    assert.equal(toggle.disabled,true,value);
  }
}));

test('B 站直播仅录音固定从当前时刻提交，不使用普通直播预检或 yt-dlp 参数',()=>page(async w=>{
  w.applyConfig({...structuredClone(defaults),LIVE_MODE:'wait'});
  const url='https://live.bilibili.com/12345';
  w.document.getElementById('urlInput').value=url;
  w.autoGrowUrlInput();
  const toggle=w.document.getElementById('bilibiliAudioOnly');
  toggle.checked=true;
  const args=w.document.getElementById('task_ytdlp_args');
  args.value='--no-playlist';
  const requests=[];
  w.api=async(path,options)=>{
    requests.push({path,body:options?.body?JSON.parse(options.body):null});
    return {ok:true};
  };
  await w.startDl();
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(requests.filter(item=>item.path!=='/api/save-config'),[
    {path:'/api/start',body:{url,live_mode:'live_edge',bilibili_audio_only:true}},
  ]);
  assert.equal(toggle.checked,false,'成功提交后恢复默认关闭');
  assert.equal(args.value,'--no-playlist','未使用的本次参数应保留');
}));

test('B 站纯音频提交使用点击时的房间和选择，保存期间改房间不会串单',()=>page(async w=>{
  w.applyConfig(structuredClone(defaults));
  const input=w.document.getElementById('urlInput');
  const toggle=w.document.getElementById('bilibiliAudioOnly');
  const first='https://live.bilibili.com/12345', second='https://live.bilibili.com/23456';
  input.value=first;
  w.autoGrowUrlInput();
  toggle.checked=true;
  let finishSave, notifyStarted;
  const saving=new Promise(resolve=>{notifyStarted=resolve;});
  const saved=new Promise(resolve=>{finishSave=resolve;});
  const starts=[];
  w.api=async(path,options)=>{
    if(path==='/api/save-config'){notifyStarted(); return saved;}
    if(path==='/api/start') starts.push(JSON.parse(options.body));
    return {ok:true};
  };
  const starting=w.startDl();
  await saving;
  input.value=second;
  w.autoGrowUrlInput();
  assert.equal(toggle.checked,false);
  toggle.checked=true;
  await w.startDl();
  finishSave({ok:true});
  await starting;
  assert.deepEqual(starts,[{url:first,live_mode:'live_edge',bilibili_audio_only:true}]);
  assert.equal(input.value,second);
  assert.equal(toggle.checked,true,'先前房间的响应不能取消新房间的选择');
}));

for(const [name,reselect] of [
  ['切回同一房间',(w,input,toggle,url)=>{
    input.value='https://live.bilibili.com/23456';
    w.autoGrowUrlInput();
    assert.equal(toggle.checked,false);
    input.value=url;
    w.autoGrowUrlInput();
    toggle.click();
  }],
  ['同一房间取消后重新勾选',(_w,_input,toggle)=>{
    toggle.click();
    assert.equal(toggle.checked,false);
    toggle.click();
  }],
]){
  test(`B 站纯音频的迟到响应不会清除新选择：${name}`,()=>page(async w=>{
    w.applyConfig(structuredClone(defaults));
    const input=w.document.getElementById('urlInput');
    const toggle=w.document.getElementById('bilibiliAudioOnly');
    const url='https://live.bilibili.com/12345';
    input.value=url;
    w.autoGrowUrlInput();
    toggle.click();
    assert.equal(toggle.checked,true);
    let submitted, resolveStart;
    const requested=new Promise(resolve=>{submitted=resolve;});
    const response=new Promise(resolve=>{resolveStart=resolve;});
    w.api=async(path,options)=>{
      if(path!=='/api/start') return {ok:true};
      submitted(JSON.parse(options.body));
      return response;
    };
    const starting=w.startDl();
    assert.deepEqual(await requested,{url,live_mode:'live_edge',bilibili_audio_only:true});
    reselect(w,input,toggle,url);
    assert.equal(toggle.checked,true);
    resolveStart({ok:true});
    await starting;
    assert.equal(toggle.checked,true,'旧任务完成后仍应保留本次勾选');
  }));
}

for(const [start,input,button,endpoint] of [
  ['startSubtitleDownload','subtitleUrlInput','btnSubtitleDownload','/api/download-subtitles'],
  ['startCoverDownload','coverUrlInput','btnCoverDownload','/api/download-covers'],
]){
  test(`${endpoint} reports a rejected submission and lets the user retry`,()=>page(async w=>{
    w.applyConfig(structuredClone(defaults));
    w.document.getElementById(input).value='https://www.youtube.com/watch?v=fixture';
    w.api=async path=>path===endpoint?{error:'未找到 yt-dlp.exe'}:{ok:true};
    await w[start]();
    assert.match(w.document.getElementById('toolStatus').textContent,/未找到 yt-dlp.exe/);
    assert.equal(w.document.getElementById(button).disabled,false);
  }));
}

test('exit rejection keeps the page open and successful exit waits for the server event',()=>page(async (w,send)=>{
  w.confirm=()=>true;
  let attempts=0;
  w.api=async path=>{
    assert.equal(path,'/api/exit');
    if(++attempts===1)throw new Error('依赖正在安装');
    return {ok:true};
  };
  await w.exitApp();
  assert.ok(w.document.getElementById('urlInput'));
  assert.match(w.document.querySelector('.toast:last-child').textContent,/依赖正在安装/);
  await w.exitApp();
  assert.ok(w.document.getElementById('urlInput'));
  assert.equal(w.document.querySelector('.exit-screen'),null);
  send('exit');
  assert.match(w.document.querySelector('.exit-screen').textContent,/工具已关闭/);
}));
