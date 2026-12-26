const test=require('node:test'),assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm');
const source=fs.readFileSync(require('node:path').join(__dirname,'../web/live-read.js'),'utf8');
function setup(){
  const events={},timers=new Map();let serial=0,reads=0,editing=false,now=Date.now();
  class Clock extends Date{constructor(...a){super(...(a.length?a:[now]));}static now(){return now;}}
  const auth={user:{id:'one'},authorizationVersion:'1',projectId:'P'};
  const runtime={title:''};const doc={hidden:false,activeElement:null,querySelector:()=>editing?{}:null,
    getElementById:()=>runtime,addEventListener:(name,fn)=>events[name]=fn};
  const c={window:{EhmAuth:auth,EhmCentralPolicy:{enabled:()=>true},addEventListener:(name,fn)=>events[name]=fn},document:doc,
    state:{page:'realtime'},setPage(page){c.state.page=page;},
    setTimeout:(fn,ms)=>{timers.set(++serial,{fn,ms});return serial},clearTimeout:id=>timers.delete(id),
    loadBackendData:async(show,background)=>{assert.equal(show,false);assert.equal(background,true);reads++;return true},Date:Clock};
  vm.createContext(c);vm.runInContext(source,c);
  return{c,doc,auth,events,timers,runtime,reads:()=>reads,edit:v=>editing=v,
    async tick(){const [id,{fn,ms}]=[...timers][0];timers.delete(id);now+=ms;await fn();},advance:ms=>now+=ms};
}
test('recurring reads use the existing scoped loader and pause hidden or edited pages',async()=>{
  const h=setup();await h.tick();assert.equal(h.reads(),1);
  h.doc.hidden=true;await h.tick();h.doc.hidden=false;h.edit(true);await h.tick();assert.equal(h.reads(),1);
  h.edit(false);await h.tick();assert.equal(h.reads(),2);assert.match(h.runtime.textContent,/最近成功/);
});
test('only one request is in flight and page exit cancels scheduling',async()=>{
  const h=setup();let done,calls=0;h.c.loadBackendData=()=>{calls++;return new Promise(r=>done=r)};
  const first=h.c.window.EhmLiveRead.refresh();await h.c.window.EhmLiveRead.refresh();assert.equal(calls,1);
  h.events.pagehide();done(true);await first;assert.equal(h.timers.size,0);
});
test('failed reads are visible and recover without writing business data',async()=>{
  const h=setup();h.c.loadBackendData=async()=>false;await h.tick();assert.match(h.runtime.textContent,/读取失败/);
  h.c.loadBackendData=async()=>true;await h.tick();assert.match(h.runtime.textContent,/最近成功/);
  h.auth.user=null;await h.tick();h.events['ehm-auth-change']();assert.equal(h.runtime.hidden,true);
});
test('an old identity response cannot mark the new identity as successfully refreshed',async()=>{
  const h=setup();let done;h.c.loadBackendData=()=>new Promise(r=>done=r);
  const pending=h.c.window.EhmLiveRead.refresh();h.auth.authorizationVersion='2';h.events['ehm-auth-change']();done(true);await pending;
  assert.doesNotMatch(h.runtime.textContent,/最近成功/);
});

test('only operations pages use 15s; all other page groups use 10 minutes',async()=>{
 const h=setup(),r=h.c.window.EhmLiveRead;
 for(const page of ['realtime','area-map','alarm-center','fault-codes','data-quality','alarm-rules','sla'])assert.equal(r.intervalFor(page),15000,page);
 for(const page of ['dashboard','fleet','measurement','asset-profile','workorders','diagnosis','health','kpi'])assert.equal(r.intervalFor(page),600000,page);
 h.c.setPage('measurement');assert.equal([...h.timers.values()][0].ms,600000);assert.match(h.runtime.textContent,/10分钟/);
 h.advance(15000);h.events.focus();await Promise.resolve();assert.equal(h.reads(),0);
 await r.refresh();assert.equal(h.reads(),1);assert.match(h.runtime.textContent,/最近成功/);
 h.c.setPage('realtime');assert.equal([...h.timers.values()][0].ms,15000);
});

test('scope changes invalidate in-flight feedback without changing permissions',async()=>{
 const h=setup();let done;h.c.loadBackendData=()=>new Promise(r=>done=r);
 const p=h.c.window.EhmLiveRead.refresh();h.auth.dataScope={active:['new']};done(true);await p;
 assert.doesNotMatch(h.runtime.textContent,/最近成功/);
});
