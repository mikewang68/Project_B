const test=require('node:test');
const assert=require('node:assert/strict');
const client=require('../web/device-ai-analysis.js');
const policy=require('../web/central-scope-policy.js');
const workspace=require('../web/workspace-policy.js');

test('diagnosis request preserves explicit time window, selected points and condition',()=>{
  const from='2026-11-01T12:00:00+08:00',to='2026-11-02T12:00:00+08:00',now=Date.parse(to)+100;
  assert.deepEqual(client.diagnosisPayload(from,to,['P1','P2','P1'],'LOADED',now),{
    from:'2026-11-01T04:00:00.000Z',to:'2026-11-02T04:00:00.000Z',pointCodes:['P1','P2'],operatingCondition:'LOADED'});
  assert.throws(()=>client.diagnosisPayload('',to,['P1'],'LOADED',now),/起止/);
  assert.throws(()=>client.diagnosisPayload(to,from,['P1'],'LOADED',now),/起止/);
  assert.throws(()=>client.diagnosisPayload('2025-11-01T04:00:00Z',to,['P1'],'LOADED',now),/最长 90 天/);
  assert.throws(()=>client.diagnosisPayload(from,to,['P1'],'LOADED',now-300),/当前时间/);
  assert.throws(()=>client.diagnosisPayload(from,to,[],'LOADED',now),/1 到 8/);
  assert.throws(()=>client.diagnosisPayload(from,to,Array.from({length:9},(_,i)=>'P'+i),'LOADED',now),/1 到 8/);
  assert.throws(()=>client.diagnosisPayload(from,to,['P1'],'freeform',now),/工况/);
});

test('only enabled registered points in the selected device can be analyzed',()=>{
  const a={assetCode:'DEV',pointCode:'A',enabled:true};
  const b={assetCode:'DEV',pointCode:'B',enabled:false};
  const c={assetCode:'DIFFERENT',pointCode:'C',enabled:true};
  assert.deepEqual(client.measurementChoices({code:'DEV'},[a,b,c,a]),[a]);
});

test('authorized results are specific to device, operation and time',()=>{
  const input={from:'2026-11-11T00:00:00Z',to:'2026-11-12T00:00:00Z'};
  const value={deviceCode:'D1',mode:'DIAGNOSIS',status:'MODEL_RESULT',modelId:'deepseek',reviewRequired:true,report:{},...input};
  assert.equal(client.resultMatches(value,'DIAGNOSIS','D1',input),true);
  assert.equal(client.resultMatches(value,'DIAGNOSIS','D2',input),false);
  assert.equal(client.resultMatches(value,'HEALTH','D1',input),false);
  assert.equal(client.resultMatches({...value,from:'2026-11-10T00:00:00Z'},'DIAGNOSIS','D1',input),false);
  assert.equal(client.resultMatches({...value,reviewRequired:false},'DIAGNOSIS','D1',input),false);
});

test('structured report escapes model output, resolves only known evidence and exposes limitations',()=>{
  const value={status:'MODEL_RESULT',deviceCode:'D1',modelId:'deepseek',
    coverage:[{category:'SAMPLES',label:'测点样本',status:'PARTIAL',count:8,possiblyTruncated:true},{category:'ORDER',status:'NOT_AUTHORIZED'}],
    citations:[{evidenceId:'T1',label:'起升机振动',count:4,simulated:true}],
    report:{risk:'WATCH',summary:'观察 <script>bad()</script>',suggestedChecks:['复核采集链路'],missingData:['同工况基线不足'],findings:[
      {title:'振动波动',reasoning:'待复核',supportingEvidenceIds:['T1'],contradictingEvidenceIds:['FAKE']},
      {title:'无合法证据',supportingEvidenceIds:['FAKE']}
    ]}};
  const html=client.renderReport(value,'HEALTH');
  assert.match(html,/DeepSeek 分析结论 · 待人工复核/);
  assert.match(html,/建议关注/);
  assert.match(html,/href="#deviceHealthEvidence0"/);
  assert.match(html,/模拟数据/);
  assert.match(html,/达到读取上限/);
  assert.match(html,/未授权读取/);
  assert.match(html,/复核采集链路/);
  assert.match(html,/同工况基线不足/);
  assert.doesNotMatch(html,/<script>|FAKE|无合法证据/);
  const unavailable=client.renderReport({status:'RULES_MANUAL',message:'没有历史资料',coverage:[{label:'告警',status:'EMPTY',count:0}]},'HEALTH');
  assert.match(unavailable,/未生成 AI 结论/);
  assert.match(unavailable,/没有历史资料/);
  assert.match(unavailable,/没有记录/);
  assert.doesNotMatch(unavailable,/风险较低|某个评分/);
});

test('device analysis requires verified scope and distinct existing menu actions',()=>{
  const auth={mode:'iam',user:{role:'USER'},projectId:'P',readOnly:false,
    dataScope:{mode:'SCOPED',source:'IAM_VERIFIED_CONTEXT',active:[{projectId:'P',regionId:'R',subsystemCode:'EHMS'}]},
    permissions:['ehealth:health:score:view','ehealth:health:score:execute','ehealth:rt:diagnosis:view'],
    menuOperations:{'EHMS:diagnosis':['VIEW','EDIT'],'EHMS:health':['VIEW','EDIT']}};
  assert.equal(client.permitted(policy,workspace,auth,'HEALTH'),true);
  assert.equal(client.permitted(policy,workspace,auth,'DIAGNOSIS'),true);
  assert.equal(client.permitted(policy,workspace,{...auth,readOnly:true},'HEALTH'),false);
  assert.equal(client.permitted(policy,workspace,{...auth,dataScope:null,scopeDiagnostics:'SERVER_ENFORCED_LEGACY'},'DIAGNOSIS'),false);
  assert.equal(client.permitted(policy,workspace,{...auth,menuOperations:{'EHMS:diagnosis':['VIEW']}},'DIAGNOSIS'),false);
});
