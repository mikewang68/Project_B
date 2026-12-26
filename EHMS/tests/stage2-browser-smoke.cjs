// Real desktop assets in Chromium with isolated same-origin HTTP fixtures. No platform or model traffic.
const {test}=require('node:test');
const assert=require('node:assert/strict');
const {createServer}=require('node:http');
const fs=require('node:fs'), path=require('node:path');
const {chromium}=require('playwright');

const web=path.resolve(__dirname,'../web');
const api='/api/ehm/v1/';
const alarmNo='ALM-LOCAL-1', asset='CRANE-LOCAL-2', w='EW-LOCAL-1', point='PT-VIB-1', temperature='PT-TEMP-2', planned='CAT-P01-40';
const from='2026-12-10T10:00:00Z', to='2026-12-10T10:10:00Z';
const csrf='stage2-fixture-not-a-real-token';
const grants={
  cockpit:['ehealth:wb:cockpit:view'], fleet:['ehealth:asset:archive:view'],
  'alarm-center':['ehealth:alert:center:view'], measurement:['ehealth:asset:point:view'],
  inspection:['ehealth:maint:check:view','ehealth:maint:check:execute'],
  health:['ehealth:health:score:view','ehealth:health:score:execute'],
  diagnosis:['ehealth:rt:diagnosis:view'],
  'data-quality':['ehealth:edge:quality:view'],
  rootcause:['ehealth:alert:rca:view','ehealth:alert:rca:edit'],
  evidence:['ehealth:alert:evidence:view']
};

function user(mode){
  const canWrite=mode==='writer';
  const menuOperations=Object.fromEntries(Object.keys(grants).map(name=>[
    'EHMS:'+name,['rootcause','health','diagnosis'].includes(name)&&canWrite?['VIEW','EDIT']:name==='inspection'&&canWrite?['VIEW','CONFIRM']:['VIEW']
  ]));
  return {
    mode:'iam', enabled:true, user:{id:'browser-'+mode,username:mode,role:'OPERATOR'}, csrfToken:csrf,
    projectId:'PROJECT_B', projectIds:['PROJECT_B'], readOnly:!canWrite, authorizationVersion:mode,
    dataScope:{mode:'SCOPED',source:'IAM_VERIFIED_CONTEXT',active:[{projectId:'PROJECT_B',regionId:'EHMS_DEMO',subsystemCode:'EHMS'}]},
    menuOperations, permissions:Object.values(grants).flat().filter(p=>canWrite||p.endsWith(':view'))
  };
}

function fixture(){
  const records=new Map(), requests=[], failures=[];
  const response={analysis:'fallback',evidence:true,lostProcessResponse:true};
  const server=createServer(async(req,res)=>{
    const u=new URL(req.url,'http://127.0.0.1'),p=u.pathname;
    const respond=(v,code=200)=>{res.writeHead(code,{'Content-Type':'application/json;charset=UTF-8','Cache-Control':'no-store'});res.end(JSON.stringify(v));};
    try{
      if(p.startsWith(api)){
        const r=p.slice(api.length);
        const who=(req.headers.cookie||'').match(/(?:^|; )stage2_fixture=(writer|viewer)(?:;|$)/)?.[1];
        let body=null;
        if(req.method==='POST'){
          let text='';for await(const chunk of req)text+=chunk;
          body=JSON.parse(text||'null');
        }
        requests.push({method:req.method,r,body,who,project:req.headers['x-project-id'],csrf:req.headers['x-ehm-csrf']});
        if(!who)return respond({},401);
        if(r==='auth/me')return respond(user(who));
        if(r==='system/client-events')return respond({});
        if(req.method==='POST'&&(who!=='writer'||req.headers['x-ehm-csrf']!==csrf))
          return respond({detail:'只读账号或缺少 CSRF'},403);
        if(r==='process-checks'&&req.method==='POST'){
          const key=body.requestId;
          assert.match(key,/^[0-9a-f-]{36}$/i);
          const record=records.get(key)||{
            ...body,id:'CHECK-LOCAL-'+(records.size+1),projectId:'PROJECT_B',regionId:'EHMS_DEMO',
            status:body.inspection==='DEFECT'?'EXCEPTION_RECORDED':'PENDING_REVIEW',
            recordedAt:to, reasonCodes:body.inspection?[]:['SOURCE_STALE'],
            evidence:body.assetCode?[{pointCode:point,componentCode:'HOIST',quality:'STALE',value:null,
              source:'FIXTURE',sourceTimestamp:from,validUntil:to,provenance:'SIMULATED'}]:[]
          };
          records.set(key,record);
          if(response.lostProcessResponse){response.lostProcessResponse=false;return respond({detail:'临时服务不可用'},503);}
          return respond(record);
        }
        if(r==='process-checks'&&req.method==='GET')return respond([...records.values()].filter(x=>
          x.line===u.searchParams.get('line')&&x.taskRef===u.searchParams.get('taskRef')));
        if(r==='alarms')return respond({content:[{alarmNo,deviceCode:asset,component:'HOIST',summary:'隔离案例：振动偏高',
          status:'待处理',level:'L2',levelClass:'warn',occurredAt:from}],totalPages:1,totalElements:1});
        if(r==='devices')return respond(u.searchParams.get('page')==='1'?
          {content:[{code:planned,name:'筒仓40',type:'筒仓',condition:'待接入',ready:'待接入'}],totalPages:2,totalElements:2}:
          {content:[{code:asset,name:'浏览器测试门吊',type:'起重机'}],totalPages:2,totalElements:2});
        if(r==='data-quality/points')return respond(u.searchParams.get('assetCode')===asset?[
          {pointCode:point,assetCode:asset,name:'起升振动',unit:'mm/s',enabled:true},
          {pointCode:temperature,assetCode:asset,name:'轴承温度',unit:'°C',enabled:true}
        ]:[{pointCode:'SILO-PLAN',assetCode:planned,name:'待映射料位',unit:'%',enabled:false}]);
        if(r==='data-quality/summary')return respond({healthAssessmentAllowed:false,enabledPoints:0,assessmentMessage:'仅为本机测试'});
        if(r.endsWith('/health-assessments/latest'))return respond({detail:'无规则记录'},404);
        if(r.endsWith('/health-assessments'))return respond([]);
        if(r===`devices/${asset}/ai-health`||r===`devices/${asset}/ai-diagnosis`||r===`devices/${planned}/ai-health`){
          assert.equal(req.method,'POST');
          const mode=r.endsWith('/ai-health')?'HEALTH':'DIAGNOSIS';
          const deviceCode=r.split('/')[1];
          if(mode==='HEALTH')assert.deepEqual(body,{});
          else assert.deepEqual(body,{from:new Date(from).toISOString(),to:new Date(to).toISOString(),
            pointCodes:[point,temperature],operatingCondition:'LOADED'});
          const coverage=[{category:'TELEMETRY',label:'历史测点',status:deviceCode===planned?'EMPTY':'AVAILABLE',count:deviceCode===planned?0:6}];
          const common={mode,modelId:'deepseek',deviceCode,from,to,coverage,reviewRequired:true};
          if(deviceCode===planned)return respond({...common,status:'RULES_MANUAL',message:'筒仓尚无历史证据',citations:[],report:null});
          return respond({...common,status:'MODEL_RESULT',citations:[{evidenceId:'E1',label:'起升振动',from,to,pointCode:point,count:6,simulated:true}],
            report:{summary:'振动待人工核查',risk:'WATCH',findings:[{title:'变化幅度偏高',
              reasoning:'需核对同工况窗口',supportingEvidenceIds:['E1'],contradictingEvidenceIds:[]}],
            suggestedChecks:['核对采样质量'],missingData:['缺少轴向参考']}});
        }
        if(r==='alarms/'+alarmNo+'/case')return respond({
          alarmNo,deviceCode:asset,component:'HOIST',status:'待诊断',statusCode:'OPEN',alarmSummary:'振动偏高',
          evidence:response.evidence?[{type:'HISTORY_WINDOW',sourceRef:w,title:'起升轴承历史',capturedAt:to}]:[],
          diagnoses:[],executionRecords:[],retests:[]
        });
        if(r==='alarms/'+alarmNo+'/case/ai-analysis'&&req.method==='POST'){
          if(response.analysis==='fallback')return respond({status:'FALLBACK',reasonCode:'MODEL_UNAVAILABLE',reviewRequired:true});
          return respond({status:'MODEL_CANDIDATES',modelId:'offline-fixture',reviewRequired:true,simulated:true,
            evidence:[{evidenceId:w,pointCode:point,from,to,usableSampleCount:2,simulated:true}],
            candidates:[{cause:'可能的支撑松动 <img id="fixture-injection" src=x>',supportingEvidenceIds:[w],
              contradictingEvidenceIds:['FAKE-EVIDENCE'],suggestedChecks:['由维修人员检查支撑紧固件']}],
            missingData:['缺少同工况的轴向数据']});
        }
        if(r==='case-evidence-windows/'+w)return respond({evidenceId:w,from,to,returnedRows:2,
          capturedBy:'stage2-fixture',capturedAt:to,sha256:'8'.repeat(64),observations:[{value:4.4},{value:5.1}]});
        if(r==='dashboard/summary')return respond({totalDevices:1,onlineDevices:1,updatedAt:to});
        if(r==='analytics/overview')return respond({dailyEvents:[],healthDistribution:{},areaDistribution:{},alarmStatus:{},workOrderStatus:{}});
        if(req.method!=='GET'){failures.push('Unplanned mutation: '+r);return respond({},404);}
        return respond([]);
      }
      const relative=p==='/ehm/'?'index.html':p.replace(/^\/ehm\//,'');
      const location=path.resolve(web,relative);
      if(!location.startsWith(web+path.sep)||!fs.existsSync(location)||!fs.statSync(location).isFile()){
        res.writeHead(404);return res.end();
      }
      const mime={'.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml','.html':'text/html;charset=UTF-8'};
      res.writeHead(200,{'Content-Type':mime[path.extname(location)]||'application/octet-stream'});
      res.end(fs.readFileSync(location));
    }catch(error){failures.push(error.message);if(!res.headersSent)respond({},500);else res.end();}
  });
  return {server,records,requests,response,failures};
}

test('desktop process records, evidence-grounded AI UI and permission guards',{timeout:65000},async()=>{
  const f=fixture();
  let browser,origin;
  const pageErrors=[],outbound=[];
  try{
    await new Promise((resolve,reject)=>f.server.once('error',reject).listen(0,'127.0.0.1',resolve));
    origin='http://127.0.0.1:'+f.server.address().port;
    browser=await chromium.launch({headless:true,executablePath:process.env.EHM_TEST_BROWSER||'C:/Program Files/Google/Chrome/Application/chrome.exe'});
    const context=async(mode)=>{
      const c=await browser.newContext({viewport:{width:1440,height:1080},timezoneId:'Asia/Shanghai'});
      await c.route('**/*',r=>{
        if(new URL(r.request().url()).origin===origin)return r.continue();
        outbound.push(r.request().url());return r.abort();
      });
      if(mode)await c.addCookies([{name:'stage2_fixture',value:mode,url:origin,httpOnly:true}]);
      const p=await c.newPage();
      p.setDefaultTimeout(5500);
      p.on('pageerror',e=>pageErrors.push(e.message));
      return p;
    };
    const edit=await context('writer');
    await edit.goto(origin+'/ehm/?page=inspection');
    await edit.getByRole('button',{name:'进入设备核查'}).click();
    const form=edit.locator('#stage2ProcessForm');
    await form.getByLabel('作业线',{exact:true}).selectOption('POWDER');
    assert.deepEqual(await form.locator('#stage2ProcessNode option').evaluateAll(xs=>xs.map(x=>x.value)),[
      'SILO_STATE_CHECK','EQUIPMENT_STATE_RECORD','PROCESS_EQUIPMENT_RECORD'
    ]);
    await form.getByLabel('外部任务号 / 人工登记任务引用').fill('TASK-POWDER-1');
    await form.getByLabel('当前区域内的设备编码').fill(asset);
    await form.getByRole('button',{name:'保存设备侧记录'}).click();
    await edit.locator('#stage2ProcessNotice').getByText('临时服务不可用').waitFor();
    await form.getByRole('button',{name:'保存设备侧记录'}).click();
    await edit.locator('#stage2ProcessNotice').getByText('已保存设备侧记录').waitFor();
    await edit.locator('#stage2ProcessRows').getByText(/待人工核查/).waitFor();
    await edit.locator('#stage2ProcessRows').getByText(/不作为联锁、作业许可/).waitFor();
    await edit.getByText('查看观测证据（1 条）').click();
    await edit.getByText(/无有效量值/).waitFor();
    await form.getByRole('button',{name:'查询该任务的核查记录'}).click();
    await edit.locator('#stage2ProcessRows').getByText(/CHECK-LOCAL-1/).waitFor();
    const processWrites=f.requests.filter(x=>x.method==='POST'&&x.r==='process-checks');
    assert.equal(processWrites.length,2);
    assert.equal(processWrites[0].body.requestId,processWrites[1].body.requestId);
    assert.equal(f.records.size,1);
    assert.ok(processWrites.every(x=>x.project==='PROJECT_B'&&x.csrf===csrf));
    await form.getByLabel('作业线',{exact:true}).selectOption('STEEL');
    await form.getByLabel('核查节点',{exact:true}).selectOption('VEHICLE_EXTERIOR_INSPECTION');
    assert.equal(await form.getByLabel('当前区域内的设备编码').isVisible(),false);
    await form.getByLabel('外部任务号 / 人工登记任务引用').fill('TASK-STEEL-2');
    await form.getByLabel('车体标识').fill('CAR-DEMO-1');
    await form.getByLabel('外观检查观察结果').selectOption('DEFECT');
    await form.getByLabel('观察时间').fill('2026-12-10T18:06');
    await form.getByLabel('人工备注 / 外观检查实际依据').fill('现场照片仅用于外观记录');
    await form.getByRole('button',{name:'保存设备侧记录'}).click();
    await edit.locator('#stage2ProcessRows').getByText(/已记录异常/).waitFor();
    assert.equal(f.records.size,2);
    assert.equal([...f.records.values()][1].assetCode,undefined);
    await edit.goto(origin+'/ehm/?page=rootcause');
    const submit=edit.getByRole('button',{name:'生成候选与检查建议'});
    await submit.click();
    await edit.getByText('请选择 1 至 4 个已固化的证据窗口。').waitFor();
    await edit.getByRole('checkbox',{name:/起升轴承历史/}).check();
    await edit.getByLabel('已知工况（可选）').selectOption('LOADED');
    await submit.click();
    await edit.getByText('模型不可用，已退回规则和人工诊断。').waitFor();
    f.response.analysis='candidates';
    await submit.click();
    await edit.getByText('模型候选 · 待人工复核').waitFor();
    await edit.getByText(/模拟数据，不代表现场结论/).waitFor();
    assert.equal(await edit.locator('#fixture-injection').count(),0);
    assert.equal(await edit.locator('#stage2AiResult').getByText('FAKE-EVIDENCE').count(),0);
    await edit.locator('#stage2AiResult').getByRole('button',{name:w}).click();
    await edit.locator('#contextDrawer').getByText(/SHA256/).waitFor();
    assert.deepEqual(f.requests.filter(x=>x.r.endsWith('/ai-analysis')).map(x=>x.body),[
      {evidenceIds:[w],operatingCondition:'LOADED'},{evidenceIds:[w],operatingCondition:'LOADED'}
    ]);
    assert.equal(f.requests.some(x=>x.method==='POST'&&x.r.endsWith('/diagnoses')),false);
    assert.equal(f.requests.some(x=>x.method==='POST'&&x.r==='work-orders'),false);
    f.response.evidence=false;
    await edit.reload();
    await edit.getByText(/没有已固化的测点历史/).waitFor();
    assert.equal(await submit.count(),0);
    f.response.evidence=true;
    await edit.goto(origin+'/ehm/?page=health');
    const health=edit.locator('[data-device-ai="HEALTH"]');
    await health.getByRole('button',{name:'AI 健康评估（近 90 天）'}).click();
    await health.getByText('摘要与风险').waitFor();
    await health.getByRole('link',{name:'E1'}).click();
    await health.locator('#deviceHealthEvidence0').waitFor();
    await edit.getByLabel('选择设备',{exact:true}).selectOption(planned);
    await health.getByText(/仅建档不代表已存在监测历史/).waitFor();
    assert.equal(await health.getByText('振动待人工核查').count(),0);
    await health.getByRole('button',{name:'AI 健康评估（近 90 天）'}).click();
    await health.getByText('筒仓尚无历史证据').waitFor();
    await edit.goto(origin+'/ehm/?page=diagnosis');
    const diagnosis=edit.locator('[data-device-ai="DIAGNOSIS"]');
    await edit.getByLabel('监测设备').selectOption(asset);
    await diagnosis.getByRole('checkbox',{name:/起升振动/}).check();
    await diagnosis.getByRole('checkbox',{name:/轴承温度/}).check();
    await edit.getByLabel('起始时间',{exact:true}).fill('2026-12-10T18:00');
    await edit.getByLabel('结束时间',{exact:true}).fill('2026-12-10T18:10');
    await diagnosis.getByLabel('已知工况（可选）').selectOption('LOADED');
    await diagnosis.getByRole('button',{name:'AI 分析所选参数'}).click();
    await diagnosis.getByText('数据库取数覆盖').waitFor();
    assert.equal(f.requests.filter(x=>x.r.endsWith('/ai-diagnosis')).length,1);
    await edit.getByLabel('结束时间',{exact:true}).fill('2026-12-10T18:11');
    assert.equal(await diagnosis.getByText('摘要与风险').count(),0);
    const view=await context('viewer');
    await view.goto(origin+'/ehm/?page=inspection');
    await view.getByRole('button',{name:'进入设备核查'}).click();
    const formRead=view.locator('#stage2ProcessForm');
    await formRead.getByText(/当前只可查询/).waitFor();
    assert.equal(await formRead.locator('#stage2ProcessSave').count(),0);
    await formRead.getByLabel('外部任务号 / 人工登记任务引用').fill('TASK-STEEL-2');
    await formRead.getByRole('button',{name:'查询该任务的核查记录'}).click();
    await view.locator('#stage2ProcessRows').getByText(/CAR-DEMO-1/).waitFor();
    await view.goto(origin+'/ehm/?page=rootcause');
    await view.getByText(/当前账号只能查看/).waitFor();
    assert.equal(await view.getByRole('button',{name:'生成候选与检查建议'}).count(),0);
    await view.goto(origin+'/ehm/?page=health');
    await view.getByText(/当前会话不能发起分析/).waitFor();
    assert.equal(await view.locator('[data-action="runDeviceAiHealth"]').count(),0);
    const anon=await context();
    await anon.goto(origin+'/ehm/?page=inspection');
    await anon.locator('#ehmLoginForm').waitFor();
    assert.equal(f.requests.some(x=>x.r==='process-checks'&&!x.who),false);
    assert.equal(f.requests.some(x=>x.method==='POST'&&x.who==='viewer'&&x.r!=='system/client-events'),false);
    assert.deepEqual(f.failures,[]);
    assert.deepEqual(pageErrors,[]);
    assert.deepEqual(outbound,[]);
  }finally{
    if(browser)await browser.close();
    f.server.closeAllConnections();
    await new Promise(r=>f.server.close(r));
  }
});
