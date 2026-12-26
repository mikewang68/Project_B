/* Phone workbench: allowlisted GETs using the existing authenticated EHMS session. */
(function(root){
  const PAGE_SIZE=20,REFRESH_MS=30000,TIMEOUT_MS=12000;
  const modules={
    'alarm-center':{label:'告警',path:'/alarms',number:'alarmNo',title:'summary',device:'deviceCode',when:'occurredAt'},
    'my-tasks':{label:'待办',path:'/my-tasks',number:'taskNo',title:'title',device:'assetCode',when:'createdAt'},
    workorders:{label:'工单',path:'/work-orders',number:'orderNo',title:'title',device:'deviceCode',when:'createdAt'}
  };
  const labels={NEW:'新建',PENDING_ACKNOWLEDGEMENT:'待确认',ACKNOWLEDGED:'已确认',INVESTIGATING:'处理中',
    WAITING_VERIFICATION:'待验证',CLOSED:'已关闭',SUPPRESSED:'已抑制',INVALID:'无效告警',
    OPEN:'待处理',IN_PROGRESS:'执行中',COMPLETED:'已完成',CANCELLED:'已取消',DRAFT:'草稿',
    SUBMITTED:'待审批',APPROVED:'待执行',WAITING_VERIFY:'待复测',REJECTED:'已驳回',ON_HOLD:'已暂停'};
  const esc=value=>String(value??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  function dateTime(value){
    if(!value||!Number.isFinite(new Date(value).getTime()))return '—';
    return new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',dateStyle:'short',timeStyle:'short',hour12:false}).format(new Date(value));
  }
  function endpoint(tab,page){
    const spec=Object.hasOwn(modules,tab)&&modules[tab];
    if(!spec||!Number.isSafeInteger(page)||page<0)throw Error('无效业务入口');
    return '/api/ehm/v1'+spec.path+(tab==='my-tasks'?'':`?page=${page}&size=${PAGE_SIZE}`);
  }
  function responsePage(tab,value,page){
    if(tab==='my-tasks'&&Array.isArray(value)){
      const order=[...value].sort((a,b)=>String(b?.createdAt||'').localeCompare(String(a?.createdAt||'')));
      return {rows:order.slice(page*PAGE_SIZE,(page+1)*PAGE_SIZE),pages:Math.ceil(order.length/PAGE_SIZE),total:order.length};
    }
    if(!Array.isArray(value?.content)||!Number.isSafeInteger(value.totalPages)||value.totalPages<0||!Number.isSafeInteger(value.totalElements)||value.totalElements<0)throw Error('接口返回的分页数据不完整');
    return {rows:value.content,pages:value.totalPages,total:value.totalElements};
  }
  function caption(tab,status){
    if(tab==='my-tasks'&&status==='IN_PROGRESS')return '处理中';
    return Object.hasOwn(labels,status)?labels[status]:status||'未标注状态';
  }
  function item(tab,row){
    const spec=modules[tab],date=dateTime(row[spec.when]),status=caption(tab,row.status);
    const common=[['编号',row[spec.number]],['设备',row[spec.device]],['状态',status]];
    const fields=tab==='alarm-center'?[['等级',row.level],['首次发生',date],['责任人 / 班组',row.assignee],['触发依据',row.triggerMethod],['摘要',row.summary]]:
      tab==='my-tasks'?[['优先级',row.priority],['负责人',row.assignee],['班组',row.team],['到期',dateTime(row.dueAt)],['内容',row.description]]:
      [['优先级',row.priority],['责任班组',row.assignee],['计划窗口',row.plannedWindow],['来源',row.source],['提交内容',row.description]];
    const urgent=tab==='alarm-center'&&['severe','critical'].includes(row.levelClass);
    return `<details class="mobile-record"><summary>
      <span class="mobile-record-head"><b>${esc(row[spec.title]||row[spec.number]||'未命名记录')}</b><small>${esc(row[spec.number]||'未编号')} · ${esc(row[spec.device]||'未关联设备')} · ${esc(date)}</small></span>
      <span class="mobile-status${urgent?' mobile-alert':''}">${esc(status)}</span></summary>
      <div class="mobile-record-body"><dl>${[...common,...fields].filter(([,v])=>v!==null&&v!==undefined&&v!=='').map(([k,v])=>`<dt>${k}</dt><dd>${esc(v)}</dd>`).join('')}</dl></div></details>`;
  }
  if(typeof module==='object'&&module.exports){module.exports={modules,endpoint,responsePage,caption,item,REFRESH_MS};return;}
  const auth=root.EhmAuth,entry=root.EhmMobileEntry,$=id=>document.getElementById(id);
  const keys=Object.keys(modules),param=new URLSearchParams(location.search).get('page');
  let tab=keys.includes(param)?param:keys[0],page=0,request=null,sequence=0,timer=0,loaded=null;
  const has=id=>entry.allowed(auth,id);
  const identity=()=>JSON.stringify([auth.user?.id,auth.projectId,auth.authorizationVersion,auth.dataScope,auth.menuOperations]);
  function clearTimer(){clearTimeout(timer);timer=0;}
  function cancel(){
    clearTimer();sequence++;request?.abort();request=null;
  }
  function syncUrl(){
    const url=new URL(location.href);url.searchParams.set('page',tab);history.replaceState(history.state,'',url.pathname+url.search);
  }
  function status(text,type='status'){
    const note=document.createElement('p');note.className='mobile-message';note.setAttribute('role',type);note.textContent=text;
    $('mobileResults').replaceChildren(note);
  }
  function header(){
    const s=auth.dataScope,project=auth.projectId||'项目未选';
    const areas=(Array.isArray(s?.active)?s.active:[]).filter(x=>x.projectId===auth.projectId&&x.subsystemCode==='EHMS').map(x=>x.regionId);
    $('mobileScope').textContent=project+' / '+(s?.mode==='GLOBAL'?'获准的全局查看范围':areas.join('、')||'区域未选');
    $('mobileScopeNote').textContent=areas.includes('EHMS_DEMO')?'含独立演示区，演示记录不代表现场设备。':'权限与数据范围由统一门户核验。';
    $('mobileListTitle').textContent=modules[tab].label;
    $('mobileTabs').innerHTML=keys.map(id=>`<button type="button" data-mobile-tab="${id}" aria-pressed="${id===tab}" ${has(id)?'':'disabled aria-label="'+modules[id].label+'：未获授权"'}>${modules[id].label}</button>`).join('');
    $('mobileRefresh').disabled=!has(tab);
  }
  function show(value){
    $('mobileTimestamp').textContent='读取于 '+dateTime(new Date())+'（北京时间）';
    if(!value.rows.length){status('当前授权范围内暂无'+modules[tab].label+'记录。');return;}
    const p=value.pages||1;
    const opened=new Set([...$('mobileResults').querySelectorAll('details[open]')].map(x=>x.dataset.record));
    $('mobileResults').innerHTML=`<div class="mobile-result-list">${value.rows.map(row=>item(tab,row)).join('')}</div>
      <nav class="mobile-page-nav" aria-label="记录分页"><span>共 ${value.total} 条 · 第 ${page+1} / ${p} 页</span><div>
      <button type="button" data-mobile-step="-1" ${page===0?'disabled':''}>上一页</button><button type="button" data-mobile-step="1" ${page+1>=p?'disabled':''}>下一页</button></div></nav>`;
    $('mobileResults').querySelectorAll('details').forEach((el,i)=>{el.dataset.record=String(value.rows[i][modules[tab].number]||'');el.open=opened.has(el.dataset.record);});
  }
  function schedule(){
    clearTimer();
    // Keep later pages stable; return to page 1 to follow new arrivals automatically.
    if(!document.hidden&&page===0&&has(tab))timer=setTimeout(()=>void read({quiet:true}),REFRESH_MS);
  }
  async function read({quiet=false}={}){
    if(document.hidden||!has(tab)||request)return;
    clearTimer();const controller=new AbortController(),current=++sequence,who=identity(),target=tab,index=page;
    request=controller;$('mobileRefresh').disabled=true;$('mobileResults').setAttribute('aria-busy','true');
    if(!quiet){$('mobileTimestamp').textContent='正在读取…';status('正在读取当前范围的'+modules[target].label+'。');}
    let timedOut=false;const timeout=setTimeout(()=>{timedOut=true;controller.abort();},TIMEOUT_MS);
    const fresh=()=>current===sequence&&who===identity()&&target===tab&&index===page&&has(target);
    try{
      const res=await fetch(endpoint(target,index),{method:'GET',headers:{Accept:'application/json'},cache:'no-store',signal:controller.signal});
      if(!res.ok)throw Error(res.status===403?'当前账号未获此数据的查看权限。':`服务读取失败（HTTP ${res.status}），请稍后刷新。`);
      const value=responsePage(target,await res.json(),index);
      if(!fresh())return;
      if(value.pages>0&&index>=value.pages){request=null;page=value.pages-1;return await read();}
      if(value.rows.some(row=>!row||typeof row!=='object'||Array.isArray(row)))throw Error('接口返回了无法识别的记录。');
      const signature=JSON.stringify([target,index,value]);
      if(!quiet||signature!==loaded){show(value);loaded=signature;}
      else $('mobileTimestamp').textContent='最近核对 '+dateTime(new Date())+'（北京时间）';
    }catch(error){
      if(!fresh()||controller.signal.aborted&&!timedOut)return;
      loaded=null;$('mobileTimestamp').textContent='';
      status(timedOut?'读取超时，请稍后刷新。':error.name==='TypeError'?'无法连接服务，请检查手机网络后刷新。':error.message,'alert');
    }finally{
      clearTimeout(timeout);
      if(current===sequence){request=null;$('mobileRefresh').disabled=!has(tab);$('mobileResults').removeAttribute('aria-busy');schedule();}
    }
  }
  function applySession(){
    cancel();page=0;loaded=null;
    $('mobileResults').removeAttribute('aria-busy');$('mobileResults').replaceChildren();$('mobileTimestamp').textContent='';
    $('mobileShell').hidden=!auth.user;
    if(!auth.user){entry.authRequired();return;}
    if(!has(tab))tab=keys.find(has)||tab;
    header();
    if(has(tab)){syncUrl();void read();}
    else status('没有可查看的告警、待办或工单。请在统一门户核对项目、区域和功能授权。','alert');
  }
  $('mobileTabs').addEventListener('click',e=>{
    const id=e.target.closest('[data-mobile-tab]')?.dataset.mobileTab;
    if(!id||id===tab||!has(id))return;
    cancel();tab=id;page=0;loaded=null;header();syncUrl();$('mobileTabs').querySelector('[aria-pressed=true]').focus();void read();
  });
  $('mobileResults').addEventListener('click',e=>{
    const b=e.target.closest('[data-mobile-step]');if(!b||b.disabled||request)return;
    page+=Number(b.dataset.mobileStep);void read();
  });
  $('mobileRefresh').onclick=()=>void read();
  $('mobileLogout').onclick=async()=>{
    $('mobileLogout').disabled=true;
    try{await auth.logout();}catch{status('退出未完成，请重试。','alert');}
    finally{$('mobileLogout').disabled=false;}
  };
  let sawAuthChange=false;
  document.addEventListener('ehm-auth-change',()=>{sawAuthChange=true;applySession();});
  auth.ready.then(()=>{if(!sawAuthChange)applySession();});
  document.addEventListener('visibilitychange',async()=>{
    if(document.hidden){cancel();$('mobileResults').removeAttribute('aria-busy');return;}
    if(!auth.user)return;
    const valid=await auth.refresh();if(valid)void read();
    else if(auth.user){cancel();loaded=null;$('mobileTimestamp').textContent='';status('未能重新核验登录，请刷新页面或重新登录。','alert');}
  });
  root.addEventListener('pagehide',cancel);
  root.addEventListener('pageshow',async e=>{
    // A restored page must re-check scope before reusing its old DOM.
    if(!e.persisted)return;
    cancel();$('mobileResults').replaceChildren();loaded=null;
    if(await auth.refresh())applySession();
    else if(auth.user)status('未能重新核验登录，请刷新页面或重新登录。','alert');
  });
})(typeof window==='object'?window:globalThis);
