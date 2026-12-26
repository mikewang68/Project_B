/* Device-bound AI reports. Fetch through the authenticated EHMS backend only. */
(function(root){
  'use strict';
  const DAY=86400000,MAX_POINTS=8;
  const cfg={
    HEALTH:{page:'health',path:'ai-health',action:'runDeviceAiHealth',button:'AI 健康评估（近 90 天）'},
    DIAGNOSIS:{page:'diagnosis',path:'ai-diagnosis',action:'runDeviceAiDiagnosis',button:'AI 分析所选参数'}
  };
  const coverageLabels={AVAILABLE:'已读取',EMPTY:'没有记录',NOT_AUTHORIZED:'未授权读取',
    UNAVAILABLE:'暂不可用',PARTIAL:'覆盖不完整',NOT_INCLUDED:'本次不读取',DISABLED:'未启用'};
  const risks={LOW:'证据提示风险较低',WATCH:'建议关注',HIGH:'建议优先核查',UNKNOWN:'尚无法判断'};
  const conditions={UNKNOWN:'工况未确认',STOPPED:'停机',IDLE:'待机 / 空载',LOADED:'有载运行',MAINTENANCE:'检修'};
  const safe=value=>String(value??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'})[c]);
  const list=(v)=>Array.isArray(v)?v:[];
  const count=v=>Number.isSafeInteger(v)&&v>=0?String(v):'—';
  const date=value=>{const d=new Date(value??'');return Number.isFinite(+d)?d.toLocaleString('zh-CN',{hour12:false}):'未记录';};
  const lines=(items,empty)=>list(items).length?`<ul>${list(items).map(x=>`<li>${safe(x)}</li>`).join('')}</ul>`:`<p>${safe(empty)}</p>`;

  function permitted(policy,workspace,auth,mode){
    const settings=cfg[mode],ready=workspace?.writeReadiness(auth);
    return Boolean(settings&&ready?.allowed&&ready.verified!==false&&policy?.page(auth,settings.page)&&policy.action(auth,settings.action));
  }

  function diagnosisPayload(fromRaw,toRaw,pointCodes,operatingCondition='UNKNOWN',now=Date.now()){
    const from=new Date(fromRaw||''),to=new Date(toRaw||'');
    if(!Number.isFinite(+from)||!Number.isFinite(+to)||from>=to||to-from>90*DAY||+to>now)
      throw Error('请填写有效的起止时间，终点不得晚于当前时间，最长 90 天。');
    const points=[...new Set(list(pointCodes).filter(code=>typeof code==='string'&&code.length))];
    if(!points.length||points.length>MAX_POINTS)throw Error('请选择 1 到 8 个测点。');
    if(!Object.hasOwn(conditions,operatingCondition))throw Error('工况选项无效。');
    return {from:from.toISOString(),to:to.toISOString(),pointCodes:points,operatingCondition};
  }

  function measurementChoices(asset,points){
    if(!asset?.code)return [];
    return [...new Map(list(points).filter(p=>p&&p.assetCode===asset.code&&p.enabled===true&&p.pointCode)
      .map(p=>[p.pointCode,p])).values()];
  }

  function resultMatches(value,mode,code,expected){
    if(!value||value.mode!==mode||value.deviceCode!==code||!['MODEL_RESULT','RULES_MANUAL'].includes(value.status))return false;
    if(value.status==='MODEL_RESULT'&&(!value.report||value.reviewRequired!==true||value.modelId!=='deepseek'))return false;
    return mode==='HEALTH'||(+new Date(value.from)===+new Date(expected.from)&&+new Date(value.to)===+new Date(expected.to));
  }

  function renderReport(value,mode){
    if(!value)return '';
    const risk=risks[value.report?.risk]||risks.UNKNOWN;
    const prefix=mode==='HEALTH'?'deviceHealthEvidence':'deviceDiagnosisEvidence';
    const refs=new Map(list(value.citations).filter(e=>e?.evidenceId).map((e,index)=>[e.evidenceId,{e,index}]));
    const refLinks=ids=>{const matched=list(ids).filter(id=>refs.has(id));return matched.length
      ?matched.map(id=>`<a href="#${prefix}${refs.get(id).index}">${safe(id)}</a>`).join('、'):'无可引用项';};
    const coverage=list(value.coverage).filter(Boolean).map(c=>`<tr><td>${safe(c.label||c.category)}</td><td>${safe(coverageLabels[c.status]||'未知')}</td>
      <td>${count(c.count)}</td><td>${c.possiblyTruncated===true?'达到读取上限，不代表全部记录':'—'}</td></tr>`).join('');
    const evidence=[...refs.values()].map(({e,index})=>`<li id="${prefix}${index}"><b>${safe(e.evidenceId)}</b> · ${safe(e.label||e.category)}${e.pointCode?' · '+safe(e.pointCode):''} · ${count(e.count)} 条${e.simulated===true?' · 模拟数据':''}
      ${e.from&&e.to?`<br><small>${safe(date(e.from))} 至 ${safe(date(e.to))}</small>`:''}</li>`).join('');
    const findings=list(value.report?.findings).filter(f=>f&&list(f.supportingEvidenceIds).some(id=>refs.has(id)));
    const result=value.status==='MODEL_RESULT'&&value.report&&findings.length>0;
    return `<div class="callout ${result?'':'warning'}" data-device-ai-status="${result?'MODEL_RESULT':'RULES_MANUAL'}">
      <h3>${result?'DeepSeek 分析结论 · 待人工复核':'未生成 AI 结论 · 保留规则与人工核查'}</h3>
      <p>${safe(value.deviceCode)} · ${safe(date(value.from))} 至 ${safe(date(value.to))}</p>
      ${value.message?`<p>${safe(value.message)}</p>`:''}
      ${result?`<h4>摘要与风险</h4><p><b>${safe(risk)}</b> · ${safe(value.report.summary)}</p>
        <h4>关键发现与证据</h4>${findings.map(f=>`<article class="workflow-record"><h4>${safe(f.title)}</h4><p>${safe(f.reasoning)}</p>
        <p>支持证据：${refLinks(f.supportingEvidenceIds)}<br>反证：${refLinks(f.contradictingEvidenceIds)}</p></article>`).join('')}
        <h4>建议检查</h4>${lines(value.report.suggestedChecks,'未生成检查建议。')}
        <h4>缺失与待核数据</h4>${lines(value.report.missingData,'未列出具体缺项，仍须核对下方数据覆盖。')}`:''}
      <h4>数据库取数覆盖</h4>${coverage?`<div class="table-wrap"><table class="data-table"><thead><tr><th scope="col">来源</th><th scope="col">读取情况</th><th scope="col">条数</th><th scope="col">说明</th></tr></thead><tbody>${coverage}</tbody></table></div>`:'<p>后端未提供各数据类的取数统计。</p>'}
      ${evidence?`<h4>可核对证据</h4><ol>${evidence}</ol>`:''}
      <p class="muted">结果是辅助建议，不更新规则健康分、工单状态或设备控制指令。</p>
    </div>`;
  }

  const auth=()=>root.EhmAuth;
  const scope=()=>JSON.stringify([auth()?.user?.id,auth()?.user?.username,auth()?.projectId,auth()?.authorizationVersion,auth()?.dataScope,auth()?.readOnly]);
  const allowed=mode=>permitted(root.EhmCentralPolicy,root.EhmWorkspacePolicy,auth(),mode);
  const views={HEALTH:null,DIAGNOSIS:null};
  function viewOf(mode,asset){
    const identity=scope(),old=views[mode];
    if(old?.identity===identity&&old.code===asset.code)return old;
    old?.controller?.abort();
    return views[mode]={identity,code:asset.code,selection:new Set(),condition:'UNKNOWN',busy:false,result:null,error:''};
  }
  function planned(asset){
    const stateText=[...new Set([asset?.condition,asset?.ready].filter(Boolean))].join(' · ');
    return stateText&&/规划|待接入|未接入/.test(stateText)
      ?`<p class="muted">${safe(stateText)}。仅建档不代表已存在监测历史。</p>`:'';
  }
  function actionMarkup(mode,view,usable=true){
    if(!allowed(mode))return '<p class="muted">当前会话不能发起分析。请核对设备范围和对应菜单操作权限。</p>';
    return `<button class="button primary" type="button" data-action="${cfg[mode].action}" ${view.busy||!usable?'disabled':''}>${safe(cfg[mode].button)}</button>`;
  }
  function contents(view,mode){
    return view.busy?'<p>正在从数据库读取所选设备的历史，并在证据充分时请求 DeepSeek…</p>':
      view.error?`<p class="field-error">${safe(view.error)}</p>`:renderReport(view.result,mode);
  }
  function resultRegion(view,mode){
    return `<div data-device-ai-result role="status" aria-live="polite" aria-busy="${view.busy}">${contents(view,mode)}</div>`;
  }
  function healthPanel(asset){
    if(!asset?.code||!root.EhmCentralPolicy?.page(auth(),'health'))return '';
    const view=viewOf('HEALTH',asset);
    return `<section class="panel" data-device-ai="HEALTH" aria-label="设备 AI 健康评估"><div class="panel-head"><div>
      <h2>DeepSeek 健康辅助评估</h2><p>当前设备：${safe(asset.code)} · ${safe(asset.name)}。默认取最近 90 天，以后端实际能读取的记录为准。</p>
      </div>${actionMarkup('HEALTH',view,state.backendConnected===true)}</div><div class="panel-body">${planned(asset)}
      <p class="muted">仅向模型传送获准的结构化统计。无可用证据时不出结论；原有规则评估仍可单独运行。</p>${resultRegion(view,'HEALTH')}</div></section>`;
  }
  function diagnosisPanel(asset,visual){
    if(!asset?.code||!root.EhmCentralPolicy?.page(auth(),'diagnosis'))return '';
    const view=viewOf('DIAGNOSIS',asset),points=measurementChoices(asset,visual.points);
    const checks=points.map(p=>`<label><input type="checkbox" name="deviceAiPoint" value="${safe(p.pointCode)}" ${view.selection.has(p.pointCode)?'checked':''}>
      ${safe(p.name||p.pointCode)} · ${safe(p.pointCode)}${p.unit?'（'+safe(p.unit)+'）':''}</label>`).join('');
    return `<section class="panel" data-device-ai="DIAGNOSIS" aria-label="设备 AI 参数诊断"><div class="panel-head"><div>
      <h2>DeepSeek 诊断所选参数</h2><p>当前设备：${safe(asset.code)} · ${safe(asset.name)}。使用上方填写的起止时间，不会改用最近入库时间。</p>
      </div></div><div class="panel-body">${planned(asset)}
      ${checks?`<fieldset class="checkbox-grid"><legend>分析测点（选 1 到 8 个）</legend>${checks}</fieldset>
      <div class="table-tools"><div class="field"><label for="deviceAiOperatingCondition">已知工况（可选）</label>
      <select id="deviceAiOperatingCondition">${Object.entries(conditions).map(([code,label])=>`<option value="${code}" ${view.condition===code?'selected':''}>${label}</option>`).join('')}</select></div>
      ${actionMarkup('DIAGNOSIS',view,state.backendConnected===true&&!visual.pointsLoading)}</div>`:
      `<p>${visual.pointsLoading?'正在读取设备测点…':visual.pointError?'未能读取设备测点：'+safe(visual.pointError):'当前没有可选的已启用测点。仅规划的点位不视为已有观测。'}</p>`}
      <p class="muted">下方历史图仍可独立按单个测点查询。多参数分析只采用该设备、指定时窗内的可用记录，不补造数值。</p>
      ${resultRegion(view,'DIAGNOSIS')}</div></section>`;
  }

  const api={diagnosisPayload,measurementChoices,permitted,resultMatches,renderReport,healthPanel,diagnosisPanel};
  if(typeof module==='object'&&module.exports){module.exports=api;return;}
  root.EhmDeviceAi=api;
  const pageMatches=(mode,view)=>views[mode]===view&&scope()===view.identity&&state.page===cfg[mode].page&&
    (mode==='HEALTH'?selectedHealthAsset()?.code:visualAsset()?.code)===view.code;
  function repaint(mode,view){
    if(!pageMatches(mode,view))return;
    const section=document.querySelector(`[data-device-ai="${mode}"]`);
    const region=section?.querySelector('[data-device-ai-result]');
    const button=section?.querySelector(`[data-action="${cfg[mode].action}"]`);
    if(region){region.innerHTML=contents(view,mode);region.setAttribute('aria-busy',String(view.busy));}
    if(button)button.disabled=view.busy||state.backendConnected!==true||!allowed(mode)||(mode==='DIAGNOSIS'&&state.visual.pointsLoading);
  }
  function invalidate(mode,view){
    view.controller?.abort();
    view.controller=null;view.busy=false;view.result=null;view.error='';
    repaint(mode,view);
  }
  async function run(mode){
    const asset=mode==='HEALTH'?selectedHealthAsset():visualAsset();
    if(!asset||!allowed(mode)||state.backendConnected!==true||state.page!==cfg[mode].page)return;
    const view=viewOf(mode,asset);
    if(view.busy)return;
    let payload={};
    try{
      if(mode==='DIAGNOSIS'){
        const available=new Set(measurementChoices(asset,state.visual.points).map(p=>p.pointCode));
        payload=diagnosisPayload(document.getElementById('rwHistoryFrom')?.value,document.getElementById('rwHistoryTo')?.value,
          [...view.selection].filter(code=>available.has(code)),view.condition);
      }
    }catch(error){view.result=null;view.error=error.message;repaint(mode,view);return;}
    const controller=new AbortController();
    view.controller=controller;view.busy=true;view.result=null;view.error='';repaint(mode,view);
    const current=()=>pageMatches(mode,view)&&view.controller===controller;
    try{
      const result=await apiRequest(`/devices/${encodeURIComponent(asset.code)}/${cfg[mode].path}`,
        {method:'POST',body:JSON.stringify(payload),timeoutMs:55000,signal:controller.signal});
      if(!current())return;
      if(!resultMatches(result,mode,asset.code,payload))throw Error('返回结果与本次设备或查询时间不一致，未展示。');
      view.result=result;
    }catch(error){if(current())view.error=error?.message||'分析未完成，可继续规则评估和人工核查。';}
    finally{
      if(view.controller===controller){
        view.busy=false;view.controller=null;repaint(mode,view);
      }
    }
  }
  const priorBind=bindPageEvents;
  bindPageEvents=function(){
    priorBind();
    const section=document.querySelector('[data-device-ai="DIAGNOSIS"]'),view=views.DIAGNOSIS;
    if(!section||!view)return;
    for(const input of section.querySelectorAll('[name="deviceAiPoint"]'))input.onchange=()=>{
      const point=input.value;
      if(input.checked){
        if(view.selection.size>=MAX_POINTS){input.checked=false;view.error='一次最多选择 8 个测点。';repaint('DIAGNOSIS',view);return;}
        view.selection.add(point);
      }else view.selection.delete(point);
      invalidate('DIAGNOSIS',view);
    };
    const condition=section.querySelector('#deviceAiOperatingCondition');
    if(condition)condition.onchange=()=>{view.condition=condition.value;invalidate('DIAGNOSIS',view);};
    for(const id of ['rwHistoryFrom','rwHistoryTo'])
      document.getElementById(id)?.addEventListener('input',()=>invalidate('DIAGNOSIS',view));
  };

  const priorAction=handleAction;
  handleAction=function(event){
    const action=event.currentTarget.dataset.action;
    if(action===cfg.HEALTH.action)return run('HEALTH');
    if(action===cfg.DIAGNOSIS.action)return run('DIAGNOSIS');
    return priorAction(event);
  };
  let logged=scope();
  document.addEventListener('ehm-auth-change',()=>{
    if(logged===scope())return;
    logged=scope();
    for(const mode of Object.keys(views)){views[mode]?.controller?.abort();views[mode]=null;}
    document.querySelector('[data-device-ai-result]')?.replaceChildren();
  });
})(typeof window==='object'?window:globalThis);
