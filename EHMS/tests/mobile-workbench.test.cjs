const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const entry=require('../web/mobile-entry.js');
const mobile=require('../web/mobile-workbench.js');

test('QR encodes only the fixed HTTPS phone page; no authorization or scope in the address',()=>{
  const url=new URL(entry.qrUrl);
  assert.equal(url.origin,'https://ehms.bproject.de5.net');
  assert.equal(url.pathname,'/ehm/mobile.html');
  assert.deepEqual([...url.searchParams],[['page','alarm-center']]);
  assert.match(fs.readFileSync(require.resolve('../web/mobile-workbench-qr.svg'),'utf8'),/<desc>https:\/\/ehms\.bproject\.de5\.net\/ehm\/mobile\.html\?page=alarm-center<\/desc>/);
  assert.equal(entry.mobilePath('https://untrusted.invalid'),'/ehm/mobile.html?page=alarm-center');
});
test('login return marker expires and cannot send the browser to an arbitrary site or route',()=>{
  const now=1200000;
  assert.equal(entry.readIntent(JSON.stringify({page:'my-tasks',at:now-100}),now),'my-tasks');
  for(const mark of [{page:'workorders',at:now-900001},{page:'workorders',at:now+1},{page:'https://bad.invalid',at:now},{page:'health',at:now}])
    assert.equal(entry.readIntent(JSON.stringify(mark),now),null);
  assert.equal(entry.readIntent('invalid',now),null);
});
test('only the existing three read resources and a bounded page size are selected',()=>{
  assert.equal(mobile.endpoint('alarm-center',0),'/api/ehm/v1/alarms?page=0&size=20');
  assert.equal(mobile.endpoint('workorders',2),'/api/ehm/v1/work-orders?page=2&size=20');
  assert.equal(mobile.endpoint('my-tasks',1),'/api/ehm/v1/my-tasks');
  for(const key of ['__proto__','constructor','../health','https://untrusted.invalid'])assert.throws(()=>mobile.endpoint(key,0));
  assert.throws(()=>mobile.endpoint('alarm-center',-1));
});
test('malformed data is not displayed as empty; native and paged queries both work',()=>{
  assert.throws(()=>mobile.responsePage('workorders',{},0));
  assert.deepEqual(mobile.responsePage('alarm-center',{content:[],totalPages:0,totalElements:0},0),{rows:[],pages:0,total:0});
  const all=Array.from({length:23},(_,i)=>({taskNo:String(i+1),createdAt:'2026-11-'+String(i+1).padStart(2,'0')}));
  assert.equal(mobile.responsePage('my-tasks',all,0).rows[0].taskNo,'23');
  assert.equal(mobile.responsePage('my-tasks',all,1).rows.length,3);
});
test('record card displays real details without executing text or exposing a business write action',()=>{
  const html=mobile.item('workorders',{title:'<img src=x onerror="alert(1)">',status:'SUBMITTED',description:'A & B'});
  assert.match(html,/待审批/);assert.match(html,/&lt;img/);assert.match(html,/A &amp; B/);
  assert.doesNotMatch(html,/<img|form|提交审批|button/);
  assert.equal(mobile.caption('my-tasks','IN_PROGRESS'),'处理中');
});
