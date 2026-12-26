const test=require('node:test');
const assert=require('node:assert/strict');
const stage2=require('../web/stage2-workflows.js');
const policy=require('../web/central-scope-policy.js');
const workspace=require('../web/workspace-policy.js');

test('process steps respect the steel and powder assignments',()=>{
  assert.equal(Object.keys(stage2.lineNodes('STEEL')).length,6);
  assert.equal(Object.keys(stage2.lineNodes('POWDER')).length,3);
  assert.equal(stage2.lineNodes('POWDER').LOADING_EQUIPMENT_CHECK,undefined);
  assert.equal(stage2.lineNodes('STEEL').SILO_STATE_CHECK,undefined);
  assert.deepEqual(stage2.lineNodes('constructor'),{});
});

test('device-scoped capture and manual exterior inspection use different payloads',()=>{
  const form=(x)=>new Map(Object.entries(x));
  assert.deepEqual(stage2.processInput(form({line:'POWDER',node:'SILO_STATE_CHECK',taskRef:' T-1 ',assetCode:'SILO-1',inspection:'DEFECT'})),
    {line:'POWDER',node:'SILO_STATE_CHECK',taskRef:'T-1',assetCode:'SILO-1'});
  assert.throws(()=>stage2.processInput(form({line:'STEEL',node:'SILO_STATE_CHECK',taskRef:'T-2',assetCode:'SILO-1'})));
  assert.throws(()=>stage2.processInput(form({line:'STEEL',node:'VEHICLE_EXTERIOR_INSPECTION',taskRef:'T-2',vehicleRef:'W-1',inspection:'DEFECT'})));
  const observedAt='2026-12-12T06:00:00Z';
  assert.deepEqual(stage2.processInput(form({line:'STEEL',node:'VEHICLE_EXTERIOR_INSPECTION',taskRef:'T-2',vehicleRef:'W-1',inspection:'DEFECT',observedAt,note:'实际外观异常',assetCode:'ignored'})),
    {line:'STEEL',node:'VEHICLE_EXTERIOR_INSPECTION',taskRef:'T-2',vehicleRef:'W-1',inspection:'DEFECT',observedAt:'2026-12-12T06:00:00.000Z',note:'实际外观异常'});
});

test('observations retain evidence, distinguish unknown from zero and never render command/permission buttons',()=>{
  const markup=stage2.processRows([{id:'P-1',line:'STEEL',node:'CLOSURE_REVIEW',status:'PENDING_REVIEW',note:'<script>x()</script>',evidence:[
    {pointCode:'P1',value:null,quality:'STALE'},{pointCode:'P2',value:0,quality:'GOOD'}]}]);
  assert.match(markup,/待人工核查/);
  assert.match(markup,/无有效量值/);
  assert.match(markup,/P2[^]*：0/);
  assert.doesNotMatch(markup,/<script>|(<button)/);
  assert.match(markup,/不作为联锁、作业许可/);
});

test('AI selects only deduplicated immutable history references',()=>{
  const links=stage2.history({evidence:[{type:'HISTORY_WINDOW',sourceRef:'E-1'},{type:'DATA_QUALITY',sourceRef:'Q-1'},{type:'HISTORY_WINDOW',sourceRef:'E-2'},{type:'HISTORY_WINDOW',sourceRef:'E-1'}]});
  assert.deepEqual([...links.map(e=>e.sourceRef)].sort(),['E-1','E-2']);
});

test('AI display requires verified citations, escapes model output and retains uncertainty',()=>{
  const result={status:'MODEL_CANDIDATES',simulated:true,evidence:[{evidenceId:'EW-1',pointCode:'P-1',usableSampleCount:3}],
    candidates:[{cause:'未引用',supportingEvidenceIds:['another-case']},{cause:'<b>待核</b>',reasoning:'<img src="bad">',supportingEvidenceIds:['EW-1'],contradictingEvidenceIds:['another-case'],suggestedChecks:['检验润滑情况']}],
    missingData:['缺少同工况参考']};
  const markup=stage2.analysisResult(result);
  assert.match(markup,/待人工复核/);
  assert.match(markup,/data-id="EW-1"/);
  assert.match(markup,/模拟数据/);
  assert.match(markup,/缺少同工况参考/);
  assert.doesNotMatch(markup,/another-case|未引用|<b>待核|<img/);
  assert.match(stage2.analysisResult({status:'RULES_MANUAL',reasonCode:'FEATURE_DISABLED'}),/尚未启用/);
  assert.match(stage2.analysisResult({status:'MODEL_CANDIDATES',evidence:[],candidates:result.candidates}),/未得到带有效支持/);
});

test('new UI actions use existing native and central permissions, including read-only denial',()=>{
  const auth={user:{role:'USER'},permissions:['ehealth:maint:check:view','ehealth:alert:rca:edit'],menuOperations:{'EHMS:inspection':['VIEW'],'EHMS:rootcause':['VIEW','EDIT']}};
  assert.equal(policy.action(auth,'stage2OpenProcess'),true);
  assert.equal(policy.action(auth,'stage2AnalyzeCase'),true);
  assert.equal(policy.action({...auth,readOnly:true},'stage2AnalyzeCase'),false);
  assert.equal(policy.action({...auth,menuOperations:{...auth.menuOperations,'EHMS:rootcause':['VIEW']}},'stage2AnalyzeCase'),false);
  assert.equal(workspace.isBusinessWrite('/process-checks','POST'),true);
  assert.equal(workspace.isBusinessWrite('/process-checks?line=STEEL','GET'),false);
  assert.equal(workspace.isBusinessWrite('/alarms/A-1/case/ai-analysis','POST'),true);
});
