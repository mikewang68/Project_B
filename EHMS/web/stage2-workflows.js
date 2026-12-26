/* EHMS-owned workflows; requests are same-origin and never invoke a peer system from the browser. */
(function(root){
  'use strict';
  const nodes=Object.freeze({
    STEEL:Object.freeze({
      UNLOADING_EQUIPMENT_CHECK:'卸车设备状态校验',LOADING_EQUIPMENT_CHECK:'装车设备校验',
      VEHICLE_EXTERIOR_INSPECTION:'车体外观检查',EQUIPMENT_STATE_RECORD:'设备状态记录',
      SHUTDOWN_RESET_REVIEW:'关机 / 复位反馈记录',CLOSURE_REVIEW:'卸料设备关闭反馈复核'
    }),
    POWDER:Object.freeze({
      SILO_STATE_CHECK:'铁路卸车入仓前筒仓状态核查',EQUIPMENT_STATE_RECORD:'设备状态记录',
      PROCESS_EQUIPMENT_RECORD:'作业过程设备证据'
    })
  });
  const statusLabels={
    OBSERVATION_RECORDED:'已记录设备侧观测',PENDING_REVIEW:'待人工核查',EXCEPTION_RECORDED:'已记录异常'
  };
  const reasons={
    FEATURE_DISABLED:'模型分析尚未启用，仍可使用规则和人工诊断。',
    NO_EVIDENCE:'没有可用于分析的已固化证据；请补采并核对数据质量。',
    INSUFFICIENT_EVIDENCE:'有效证据不足，先补采或由人工核对。',
    MODEL_UNAVAILABLE:'模型不可用，已退回规则和人工诊断。'
  };
  const conditions={UNKNOWN:'未确认',STOPPED:'停止',IDLE:'空载 / 待机',LOADED:'有载作业',MAINTENANCE:'检修'};
  const inspectLabels={NO_DEFECT:'未发现外观异常',DEFECT:'发现外观异常',INCONCLUSIVE:'未能确认'};
  const processReasons={
    NO_ENABLED_POINTS:'未配置启用的测点',EVIDENCE_LIMIT_EXCEEDED:'仅收录部分测点，需核对其余数据',
    MISSING_SOURCE_DATA:'缺少源观测或源时间',STALE_SOURCE_DATA:'源观测已过期',
    CONFLICTING_SOURCE_DATA:'来源或设备归属存在冲突',INVALID_SOURCE_DATA:'源记录时标无效',
    QUALITY_NOT_GOOD:'存在非有效质量的观测',SILO_ASSET_TYPE_UNVERIFIED:'台账类型未确认是筒仓，未使用该设备测点作为筒仓证据',
    WAREHOUSE_FACT_REQUIRED:'待核对权威仓储事实',FIELD_FEEDBACK_REQUIRED:'待核对现场物理反馈，指令本身不能作为完成依据',
    EXTERNAL_TASK_NOT_VERIFIED:'只登记了任务引用，尚未与工艺任务核对',
    INCONCLUSIVE_MANUAL_INSPECTION:'人工外观观察未能确认',SIMULATED_EVIDENCE:'所含模拟证据不代表现场',
    MANUAL_DEFECT_OBSERVED:'人工观察发现外观缺陷'
  };
  const clean=value=>String(value??'').replace(/[&<>"']/g,ch=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'})[ch]);
  const time=value=>{const date=new Date(value??'');return Number.isFinite(date.valueOf())?date.toLocaleString('zh-CN',{hour12:false}):'未提供';};
  const options=(entries)=>Object.entries(entries).map(([k,v])=>`<option value="${clean(k)}">${clean(v)}</option>`).join('');
  const lineNodes=line=>Object.hasOwn(nodes,line)?nodes[line]:{};
  const auth=()=>root.EhmAuth;
  const scopeStamp=()=>JSON.stringify([auth()?.user?.id,auth()?.user?.username,auth()?.projectId,auth()?.authorizationVersion,auth()?.dataScope,auth()?.readOnly]);
  const has=(menu,action,perm)=>root.EhmCentralPolicy?.can(auth(),menu,action,perm)===true;
  const ready=()=>root.EhmWorkspacePolicy?.writeReadiness(auth())||{allowed:false,message:'请先登录。'};
  const scopedWriteReady=()=>{const result=ready();return result.allowed&&result.verified!==false;};
  const caseMayAnalyze=()=>scopedWriteReady()&&has('EHMS:rootcause','EDIT','ehealth:alert:rca:edit');
  const processMayWrite=()=>scopedWriteReady()&&has('EHMS:inspection','CONFIRM','ehealth:maint:check:execute');
  const history=c=>Array.from(new Map((c.evidence||[])
    .filter(e=>e.type==='HISTORY_WINDOW'&&typeof e.sourceRef==='string'&&e.sourceRef)
    .map(e=>[e.sourceRef,e])).values()).reverse();

  function analysisPanel(c){
    if(!c||c.closedAt||!root.EhmCentralPolicy?.page(auth(),'rootcause'))return '';
    const windows=history(c);
    return `<section class="panel" aria-labelledby="stage2AiTitle"><div class="panel-head"><div><h2 id="stage2AiTitle">AI 故障辅助分析</h2>
      <p>${clean(c.deviceCode)} · ${clean(c.component)}。仅分析此告警档案内选定的测点历史证据；候选原因不是已确认故障。</p></div></div>
      <div class="panel-body">${!windows.length?`<p>当前案例没有已固化的测点历史。请先按实际故障时段选取测点并固化证据，不能用当前值冒充历史。</p>
      <div class="inline-actions"><button class="button" type="button" data-goto="evidence">查看证据包</button>${caseMayAnalyze()?'<button class="button" type="button" data-action="captureCaseWindow">固化测点历史窗口</button>':''}</div>`:
      `<fieldset class="checkbox-grid"><legend>选取历史证据（最多 4 个窗口）</legend>${windows.map(e=>`<label><input type="checkbox" name="stage2AiEvidence" value="${clean(e.sourceRef)}"> ${clean(e.title||'历史窗口')} · ${clean(e.sourceRef)}</label>`).join('')}</fieldset>
      <div class="table-tools"><div class="field"><label for="stage2AiCondition">已知工况（可选）</label><select id="stage2AiCondition">${options(conditions)}</select></div>
      ${caseMayAnalyze()?'<button class="button primary" type="button" data-action="stage2AnalyzeCase">生成候选与检查建议</button>':'<p>当前账号只能查看；由有诊断权限的人员发起。</p>'}</div>
      <p class="muted">建议生成后不自动写入人工结论、工单或控制系统。请在下方“人工诊断记录”核对、修订或不采纳。</p>
      <div id="stage2AiResult" role="status" aria-live="polite"></div>`}</div></section>`;
  }

  const textList=items=>Array.isArray(items)&&items.length?`<ul>${items.map(x=>`<li>${clean(x)}</li>`).join('')}</ul>`:'<p>未提供</p>';
  function analysisResult(value){
    if(!value||typeof value!=='object')return '<p>没有收到可核查的分析结果，仍可使用人工诊断。</p>';
    if(value.status!=='MODEL_CANDIDATES')return `<div class="callout warning"><h3>未生成 AI 候选 · 规则与人工复核</h3><p>${clean(reasons[value.reasonCode]||value.message||'当前无法生成候选。')}</p>${value.missingData?.length?textList(value.missingData):''}</div>`;
    const evidence=Array.isArray(value.evidence)?value.evidence:[];
    const refs=new Set(evidence.map(x=>x.evidenceId));
    const links=ids=>Array.isArray(ids)&&ids.length?ids.filter(id=>refs.has(id)).map(id=>`<button class="table-action" type="button" data-action="readEvidenceWindow" data-id="${clean(id)}">${clean(id)}</button>`).join(' ')||'无可核查引用':'无';
    const candidates=Array.isArray(value.candidates)?value.candidates.filter(c=>c.supportingEvidenceIds?.some(id=>refs.has(id))):[];
    if(!candidates.length)return '<p>未得到带有效支持证据的候选原因，请人工核对。</p>';
    return `<div class="callout"><h3>模型候选 · 待人工复核</h3><p>${clean(value.modelId||'模型未标注')}${value.simulated===true?' · 模拟数据，不代表现场结论':''}</p>
      ${candidates.map(c=>`<article class="workflow-record"><h4>${clean(c.cause)}</h4>${c.reasoning?`<p>${clean(c.reasoning)}</p>`:''}
      <p>支持证据：${links(c.supportingEvidenceIds)}</p><p>反对证据：${links(c.contradictingEvidenceIds)}</p>
      <p>建议检查：</p>${textList(c.suggestedChecks)}</article>`).join('')}
      <h4>证据时段与来源</h4><ul>${evidence.map(e=>`<li>${clean(e.evidenceId)} · ${clean(e.pointCode)}${e.componentCode?' / '+clean(e.componentCode):''} · ${clean(time(e.from))} 至 ${clean(time(e.to))} · ${clean(e.usableSampleCount)} 个有效样本${e.simulated===true?' · 模拟':''}${e.possiblyTruncated?' · 可能截断':''}</li>`).join('')}</ul>
      <h4>待补采 / 待确认</h4>${textList(value.missingData)}</div>`;
  }

  function processPanel(){
    if(!root.EhmCentralPolicy?.page(auth(),'inspection'))return '';
    return `<section class="panel"><div class="panel-head"><div><h2>工艺设备核查与记录</h2>
      <p>按作业线、工序和任务号留存设备侧观测。定期设备巡检与维保提醒仍使用本页点检和维保计划。</p></div>
      <button class="button" type="button" data-action="stage2OpenProcess">进入设备核查</button></div></section>`;
  }
  function processRows(rows){
    if(!Array.isArray(rows)||!rows.length)return '<p>这个作业线和任务号尚无已保存的核查记录。</p>';
    return rows.map(r=>`<article class="workflow-record"><h4>${clean(lineNodes(r.line)[r.node]||'设备侧核查')} · ${clean(statusLabels[r.status]||'待核查')}</h4>
      <p>设备 / 车体：${clean(r.assetCode||r.vehicleRef||'未提供')} · 记录：${clean(r.id)} · ${clean(time(r.recordedAt))}</p>
      ${r.inspection?`<p>外观检查：${clean(inspectLabels[r.inspection]||'待核查')} · ${clean(time(r.observedAt))}</p>`:''}${r.note?`<p>人工记录：${clean(r.note)}</p>`:''}
      ${Array.isArray(r.reasonCodes)&&r.reasonCodes.length?`<p>核查说明：${clean(r.reasonCodes.map(code=>processReasons[code]||code).join('；'))}</p>`:''}
      ${Array.isArray(r.evidence)&&r.evidence.length?`<details><summary>查看观测证据（${r.evidence.length} 条）</summary><ul>${r.evidence.map(e=>`<li>
        ${clean(e.pointCode)}${e.componentCode?' · '+clean(e.componentCode):''}：${clean(e.value??'无有效量值')} ${clean(e.unit)} · ${clean(e.quality||'未提供质量')}
        <br>来源：${clean(e.source||'未提供')}；源时标：${clean(time(e.sourceTimestamp))}；有效至：${clean(time(e.validUntil))}${e.provenance?'；性质：'+clean(e.provenance):''}</li>`).join('')}</ul></details>`:''}
      <small>仅供设备状态追溯，不作为联锁、作业许可、复位成功或铁路放行依据。</small></article>`).join('');
  }
  function processForm(write){
    return `<form id="stage2ProcessForm"><p>输入已有任务号，查询或保存 EHMS 设备侧记录。此工作台不会向工艺、仓储或安全联锁发消息，也不控制现场设备。</p>
      <div class="form-grid">
      <div class="field"><label for="stage2ProcessLine">作业线</label><select id="stage2ProcessLine" name="line"><option value="STEEL">钢材</option><option value="POWDER">粉料</option></select></div>
      <div class="field"><label for="stage2ProcessTask">外部任务号 / 人工登记任务引用</label><input id="stage2ProcessTask" name="taskRef" required maxlength="96" autocomplete="off"></div></div>
      <button class="button" type="button" id="stage2ProcessSearch">查询该任务的核查记录</button>
      ${write?`<div class="form-grid mt-12"><div class="field"><label for="stage2ProcessNode">核查节点</label><select id="stage2ProcessNode" name="node">${options(nodes.STEEL)}</select></div>
      <div class="field" id="stage2ProcessAssetField"><label for="stage2ProcessAsset">当前区域内的设备编码</label><input id="stage2ProcessAsset" name="assetCode" autocomplete="off" maxlength="96"></div>
      <div id="stage2ProcessVehicleFields" class="field full" hidden><div class="form-grid"><div class="field"><label for="stage2ProcessVehicle">车体标识</label><input id="stage2ProcessVehicle" name="vehicleRef" maxlength="96"></div>
      <div class="field"><label for="stage2ProcessInspection">外观检查观察结果</label><select id="stage2ProcessInspection" name="inspection"><option value="">请选择</option>${options(inspectLabels)}</select></div>
      <div class="field"><label for="stage2ProcessTime">观察时间</label><input id="stage2ProcessTime" name="observedAt" type="datetime-local"></div></div></div>
      <div class="field full"><label for="stage2ProcessNote">人工备注 / 外观检查实际依据</label><textarea id="stage2ProcessNote" name="note" rows="2" maxlength="400"></textarea></div></div>
      <button class="button primary" type="submit" id="stage2ProcessSave">保存设备侧记录</button>`:'<p>当前只可查询；提交需该区域内的点检确认权限。</p>'}</form>
      <div id="stage2ProcessNotice" role="status" aria-live="polite"></div><div id="stage2ProcessRows"></div>`;
  }
  function processInput(form){
    const field=name=>String(form.get(name)??'').trim();
    const line=field('line'),taskRef=field('taskRef'),node=field('node'),note=field('note');
    if(!Object.hasOwn(lineNodes(line),node)||!taskRef)throw Error('请选择作业线、核查节点并输入任务号。');
    const common={line,node,taskRef,...(note?{note}:{})};
    if(node==='VEHICLE_EXTERIOR_INSPECTION'){
      const vehicleRef=field('vehicleRef'),inspection=field('inspection'),observed=new Date(field('observedAt'));
      if(!vehicleRef||!note||!Object.hasOwn(inspectLabels,inspection)||!Number.isFinite(observed.valueOf()))throw Error('外观检查需填写车体标识、实际观察、时间和依据。');
      return {...common,vehicleRef,inspection,observedAt:observed.toISOString()};
    }
    const assetCode=field('assetCode');
    if(!assetCode)throw Error('请输入当前区域台账中的设备编码。');
    return {...common,assetCode};
  }

  async function runAi(clicked){
    const c=state.caseFlow?.value,panel=clicked.closest('section'),out=panel?.querySelector('#stage2AiResult');
    if(!c||!out||!caseMayAnalyze()||clicked.disabled||state.page!=='rootcause')return;
    const evidenceIds=[...panel.querySelectorAll('[name="stage2AiEvidence"]:checked')].map(x=>x.value);
    if(!evidenceIds.length||evidenceIds.length>4){out.textContent='请选择 1 至 4 个已固化的证据窗口。';return;}
    const safeIds=new Set(history(c).map(x=>x.sourceRef));
    if(evidenceIds.some(id=>!safeIds.has(id)))return;
    const operatingCondition=panel.querySelector('#stage2AiCondition').value;
    const stamp=scopeStamp(),key=c.alarmNo;
    const current=()=>out.isConnected&&stamp===scopeStamp()&&state.page==='rootcause'&&state.caseFlow?.value?.alarmNo===key;
    clicked.disabled=true;out.textContent='正在核对证据并请求分析…';
    try{
      const result=await apiRequest(`/alarms/${encodeURIComponent(key)}/case/ai-analysis`,{
        method:'POST',body:JSON.stringify({evidenceIds,operatingCondition}),timeoutMs:32000
      });
      if(!current())return;
      out.innerHTML=analysisResult(result);
      out.querySelectorAll('[data-action]').forEach(x=>x.addEventListener('click',handleAction));
    }catch(error){if(current())out.textContent='未生成 AI 候选，可继续人工诊断：'+(error.message||'请求未完成');}
    finally{if(current())clicked.disabled=false;}
  }

  function openProcess(){
    if(!root.EhmCentralPolicy?.page(auth(),'inspection')||state.page!=='inspection')return;
    const stamp=scopeStamp();
    openDrawer('点检管理','工艺设备核查与记录',processForm(processMayWrite()));
    const form=document.getElementById('stage2ProcessForm'),rows=document.getElementById('stage2ProcessRows'),out=document.getElementById('stage2ProcessNotice');
    const el=name=>form.elements.namedItem(name);
    const safe=()=>form.isConnected&&document.getElementById('contextDrawer').classList.contains('open')&&stamp===scopeStamp()&&state.page==='inspection';
    let flight=false,retry=null;
    const updateNode=()=>{const isVehicle=el('node')?.value==='VEHICLE_EXTERIOR_INSPECTION';const af=document.getElementById('stage2ProcessAssetField'),vf=document.getElementById('stage2ProcessVehicleFields');if(af)af.hidden=isVehicle;if(vf)vf.hidden=!isVehicle;};
    const clear=()=>{out.textContent='';rows.replaceChildren();};
    el('line').addEventListener('change',()=>{if(el('node'))el('node').innerHTML=options(lineNodes(el('line').value));updateNode();clear();});
    el('node')?.addEventListener('change',updateNode);
    el('taskRef').addEventListener('input',clear);
    const lock=async fn=>{
      if(!safe()||flight)return;
      flight=true;form.querySelectorAll('button,input,select,textarea').forEach(x=>x.disabled=true);
      try{await fn();}catch(e){if(safe())out.textContent=e.status===404?'此环境未启用工艺设备核查，或对应范围内无所选设备。'+(e.message?' '+e.message:''):(e.message||'操作未完成');}
      finally{flight=false;if(safe())form.querySelectorAll('button,input,select,textarea').forEach(x=>x.disabled=false);}
    };
    const read=async(line,taskRef)=>{
      const data=await apiRequest('/process-checks?'+new URLSearchParams({line,taskRef,limit:'30'}));
      if(safe())rows.innerHTML=processRows(data);
    };
    document.getElementById('stage2ProcessSearch').onclick=()=>{const line=el('line').value,taskRef=el('taskRef').value.trim();if(!taskRef){out.textContent='请输入要查询的任务号。';return;}clear();void lock(()=>read(line,taskRef));};
    form.addEventListener('submit',event=>{
      event.preventDefault();
      if(!safe()||flight)return;
      let data;
      try{data=processInput(new FormData(form));}catch(e){out.textContent=e.message;return;}
      if(!processMayWrite()){out.textContent='当前范围或账号不能提交记录。';return;}
      clear();
      const fingerprint=JSON.stringify(data);
      if(retry?.fingerprint!==fingerprint){
        if(!root.crypto?.randomUUID){out.textContent='当前地址不支持安全请求编号，请从本地回环或 HTTPS 入口进入。';return;}
        retry={fingerprint,requestId:root.crypto.randomUUID()};
      }
      void lock(async()=>{
        const result=await apiRequest('/process-checks',{method:'POST',body:JSON.stringify({...data,requestId:retry.requestId})});
        if(!safe())return;
        out.textContent='已保存设备侧记录 '+(result?.id||'')+'。';
        rows.innerHTML=processRows([result]);
      });
    });
  }

  const api={analysisPanel,analysisResult,lineNodes,history,processPanel,processForm,processInput,processRows};
  if(typeof module==='object'&&module.exports){module.exports=api;return;}
  root.EhmStage2=api;
  const prior=handleAction;
  handleAction=function(event){
    if(event.currentTarget.dataset.action==='stage2AnalyzeCase')return runAi(event.currentTarget);
    if(event.currentTarget.dataset.action==='stage2OpenProcess')return openProcess();
    return prior(event);
  };
  document.addEventListener('ehm-auth-change',()=>{if(document.getElementById('stage2ProcessForm'))closeDrawer();document.getElementById('stage2AiResult')?.replaceChildren();});
})(typeof window==='object'?window:globalThis);
