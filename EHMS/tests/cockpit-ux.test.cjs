const {test}=require('node:test');
const assert=require('node:assert/strict');
const {metrics,matches,pagination,newestFirst,qualityOrder}=require('../web/cockpit-ux.js');

test('each cockpit metric has a named permission-gated detail destination and help copy',()=>{
  assert.deepEqual(Object.values(metrics).map(m=>m.page),['fleet','fleet','fleet','fleet','alarm-center','workorders','data-quality']);
  assert.ok(Object.values(metrics).every(m=>m.hint.length>10));
});
test('drills apply separate status, health and risk criteria, never manufacture a score',()=>{
  assert.equal(matches({kind:'healthy'},{health:null}),false);
  assert.equal(matches({kind:'healthy'},{health:80}),true);
  assert.equal(matches({kind:'healthy'},{health:79}),false);
  assert.equal(matches({kind:'healthBand',value:'未登记评分'},{health:null}),true);
  assert.equal(matches({kind:'risk'},{riskClass:'critical',health:92}),true);
  assert.equal(matches({kind:'risk'},{riskClass:'limited',health:11}),false);
  assert.equal(matches({kind:'online'},{condition:'停机'}),false);
  assert.equal(matches({kind:'online'},{condition:'运行'}),true);
  assert.equal(matches({kind:'area',value:'作业区甲'},{area:'作业区甲'}),true);
  assert.equal(matches({kind:'area',value:'作业区乙'},{area:'作业区甲'}),false);
});
test('open alarms and active orders follow the server exclusion lists',()=>{
  for(const status of ['已关闭','已抑制','无效告警','CLOSED','SUPPRESSED','INVALID'])
    assert.equal(matches({kind:'alarms'},{status}),false);
  assert.equal(matches({kind:'alarms'},{status:'已确认'}),true);
  assert.equal(matches({kind:'orders'},{status:'已取消'}),false);
  assert.equal(matches({kind:'orders'},{status:'已关闭'}),false);
  assert.equal(matches({kind:'orders'},{status:'已暂停'}),true);
});
test('sort then paginate daily rows without changing the chronological chart input',()=>{
  const rows=Array.from({length:23},(_,i)=>({date:'2026-11-'+String(i+1).padStart(2,'0')}));
  const sorted=newestFirst(rows);
  assert.equal(sorted[0].date,'2026-11-23');
  assert.equal(rows[0].date,'2026-11-01');
  assert.equal(pagination(sorted).rows.length,10);
  assert.equal(pagination(sorted,2).rows[0].date,'2026-11-13');
  assert.equal(pagination(sorted,999).rows.length,3);
  assert.deepEqual(pagination([],8),{page:1,pages:1,count:0,rows:[]});
});
test('quality distinguishes a recorded zero from a missing snapshot',()=>{
  assert.deepEqual(qualityOrder([{code:'missing',quality:null},{code:'high',quality:98},{code:'zero',quality:0}]).map(x=>x.code),['zero','high','missing']);
});
