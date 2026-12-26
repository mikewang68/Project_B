/* Business navigation and transient view state. Never changes grants, data or worker schedules. */
(function(){
  const auth=window.EhmAuth,policy=window.EhmCentralPolicy,scope=window.EhmWorkspacePolicy;
  let current=null,restore=null,queued=false,serial=0;
  const trail=new Map(),nonce=Date.now().toString(36)+'-'+Math.random().toString(36).slice(2);
  const identity=()=>JSON.stringify([auth?.user?.id,auth?.projectId,auth?.authorizationVersion,auth?.dataScope]);
  const section=()=>BUSINESS_SECTIONS.find(g=>g.pages.includes(state.page));
  function canPage(id){return !policy?.enabled(auth)||policy.page(auth,id);}
  const readCurrent=()=>current?.identity===identity()?current:null;
  const fromHistory=()=>trail.get(history.state?.ehmNavKey);
  const fields={
    crud:['keyword','area','type','condition','healthBand','page'],
    workbookAlarms:['keyword','level','status','category','page'],
    maintenanceList:['keyword','status','page'],
    visual:['assetCode','pointCode','hours','days','customFrom','customTo'],
    healthFlow:['assetCode'],maintenanceProgram:['assetCode'],structure:['assetCode','componentCode','pointType','pointQuery','pointPage'],
    caseFlow:['alarmNo','orderNo']
  };
  const groups={
    fleet:['crud'],'asset-tree':['crud'],'asset-profile':['crud'],'alarm-center':['workbookAlarms'],workorders:['maintenanceList'],
    'data-quality':['visual'],realtime:['visual'],diagnosis:['visual'],health:['healthFlow'],baseline:['healthFlow'],degradation:['healthFlow'],
    rul:['healthFlow'],'maintenance-advice':['healthFlow'],'maintenance-plan':['maintenanceProgram'],inspection:['maintenanceProgram'],
    bom:['structure'],measurement:['structure'],evidence:['caseFlow'],rootcause:['caseFlow'],'repair-retest':['caseFlow']
  };
  function remember(){
    const entry=readCurrent();if(!entry||entry.page!==state.page)return;
    entry.view={scroll:document.getElementById('content')?.scrollTop||0,filter:state.cockpitFilter,
      daily:state.cockpitDailyPage,quality:state.cockpitQualityPage,
      filters:Object.fromEntries((groups[state.page]||[]).filter(key=>state[key]).map(key=>[key,Object.fromEntries(fields[key].map(prop=>[prop,state[key][prop]]))]))};
  }
  function recover(entry,page){
    const saved=entry?.identity===identity()&&entry.page===page?entry.view:null;
    state.cockpitFilter=saved?.filter||null;
    if(!saved)return;
    state.cockpitDailyPage=saved.daily;state.cockpitQualityPage=saved.quality;
    for(const [name,values] of Object.entries(saved.filters))Object.assign(state[name],values);
    restore={entry,scroll:saved.scroll};
  }
  function historyFields(page,replace){
    const old=readCurrent();
    if(replace&&old?.page===page)return {ehmNavKey:old.key};
    const key=nonce+':'+(++serial);
    current={key,page,identity:identity(),parent:replace?old?.parent:old?.key};
    trail.set(key,current);
    while(trail.size>80)trail.delete(trail.keys().next().value);
    return {ehmNavKey:key};
  }
  window.EhmBusinessNavigation={beforePop:remember,historyFields};
  function pickBack(){
    const here=readCurrent(),parent=here&&trail.get(here.parent);
    if(here&&here.page!==state.page&&canPage(here.page))return {page:here.page,kind:'current',entry:here};
    if(parent?.identity===identity()&&canPage(parent.page))return {page:parent.page,kind:'history'};
    if(state.page==='asset-detail'&&canPage('fleet'))return {page:'fleet',kind:'fallback'};
    if(state.page!=='dashboard'&&canPage('dashboard'))return {page:'dashboard',kind:'fallback'};
    // Accounts without cockpit access can still return to their first eligible business page.
    const first=BUSINESS_SECTIONS.flatMap(g=>g.pages).find(id=>id!==state.page&&canPage(id));
    return first&&state.page!=='dashboard'?{page:first,kind:'fallback'}:null;
  }
  function back(){
    const target=pickBack();if(!target)return;
    if(target.kind==='history'){history.back();return;}
    if(target.kind==='current'){recover(target.entry,target.page);setPage(target.page,{fromHistory:true});return;}
    setPage(target.page,{replace:true});
  }
  const oldPage=setPage;
  setPage=function(page,options={}){
    const openingCatalog=page==='measurement'&&!options.replace&&!options.fromHistory;
    restore=null;
    if(options.fromHistory){current=fromHistory();recover(current,page);}
    else {
      if(canPage(state.page)&&!readCurrent()&&pageFromLocation()===state.page)syncPageUrl(state.page,true);
      if(page!==state.page||options.cockpitFilter)remember();
      if(canPage(page)&&(page!==state.page||options.cockpitFilter)){
        state.cockpitFilter=options.cockpitFilter||null;
        if(options.cockpitFilter?.page==='fleet')Object.assign(state.crud,{keyword:'',area:'',type:'',condition:'',healthBand:'',page:1});
        if(options.cockpitFilter?.kind==='alarms')Object.assign(state.workbookAlarms,{keyword:'',level:'',status:'',category:'',page:1});
        if(options.cockpitFilter?.kind==='orders')Object.assign(state.maintenanceList,{keyword:'',status:'',page:1});
        if(options.cockpitFilter?.kind==='quality')state.cockpitQualityPage=1;
      }
      const sameAsset=page!=='asset-detail'||new URLSearchParams(location.search).get('asset')===state.asset;
      const pointDrill=openingCatalog&&state.page==='measurement'&&options.assetCode&&!state.structure.assetCode;
      if(pointDrill)remember();
      if(page===state.page&&sameAsset&&!pointDrill&&!options.cockpitFilter)options={...options,replace:true};
    }
    if(openingCatalog){
      const assetCode=options.assetCode||(options.componentCode?state.asset:'');
      Object.assign(state.structure,{assetCode,componentCode:options.componentCode||'',pointType:'',pointQuery:'',pointPage:1});
      if(assetCode)state.asset=assetCode;
    }else if(page==='bom'&&!options.fromHistory&&!options.replace){
      state.structure.assetCode=EQUIPMENT.some(item=>item.code===state.asset)?state.asset:'';
      state.structure.componentCode='';
    }
    const result=oldPage(page,options);schedule();return result;
  };
  const oldRender=renderPage;
  renderPage=function(...args){
    if(state.page==='asset-detail'&&!policy.enabled(auth)&&window.EhmAssetDetailView){document.getElementById('pageView').innerHTML=window.EhmAssetDetailView();syncNav();bindPageEvents();schedule();return;}
    // Technical/planned pages have no business entry; old bookmarks must not expose prototype data.
    if(state.page!=='asset-detail'&&menuInfo(state.page)&&!section()){
      document.getElementById('pageView').innerHTML='<section class="panel empty-state"><h2>此入口已从日常业务导航收起</h2><p>请从业务菜单进入设备、监测或维修功能。后台服务和历史数据未删除。</p><button class="button" id="returnWorkbench">返回工作台</button></section>';
      document.getElementById('returnWorkbench').onclick=()=>setPage('dashboard');syncNav();schedule();return;
    }
    const result=oldRender.apply(this,args);schedule();return result;
  };
  function schedule(){if(queued)return;queued=true;setTimeout(()=>{queued=false;enhance();},0);}
  function enhance(){
    const view=document.getElementById('pageView');if(!view)return;
    let nav=document.getElementById('businessContextNav');
    if(!nav){nav=document.createElement('nav');nav.id='businessContextNav';nav.className='business-context-nav';nav.setAttribute('aria-label','本组相关功能');view.parentNode.insertBefore(nav,view);}
    const group=section(),key=JSON.stringify([state.page,identity(),auth?.menuOperations]);
    nav.hidden=!group;
    if(group&&nav.dataset.key!==key){
      nav.dataset.key=key;
      const links=group.primary.map(id=>`<button type="button" data-context-page="${id}" ${canPage(id)?'':'disabled'} aria-current="${state.page===id?'page':'false'}">${esc(PAGE_LABELS[id][1])}</button>`).join('');
      nav.innerHTML=`<strong>${group.label}</strong><div class="context-links">${links}</div><label>相关功能 <select class="control" id="relatedBusinessPage"><option value="">选择功能…</option>${group.pages.map(id=>`<option value="${id}" ${canPage(id)?'':'disabled'} ${state.page===id?'selected':''}>${esc(PAGE_LABELS[id][1])}${canPage(id)?'':'（未授权）'}</option>`).join('')}</select></label>`;
      nav.querySelectorAll('[data-context-page]').forEach(b=>b.onclick=()=>setPage(b.dataset.contextPage));
      nav.querySelector('select').onchange=e=>{if(e.target.value&&canPage(e.target.value))setPage(e.target.value);};
      const diagnostic=document.createElement('button');diagnostic.type='button';diagnostic.className='button';diagnostic.id='businessAccessDiagnostic';diagnostic.textContent='操作权限诊断';
      diagnostic.onclick=()=>{
        const report=policy.diagnostics(auth),readiness=scope.writeReadiness(auth);
        const rows=report.commands.filter(c=>!c.allowed).map(c=>`<tr><td>${esc(c.name)}</td><td>${esc(c.menu)} / ${esc(c.operation)}</td><td>${c.centralGranted?'已授予':'缺少中央动作'}</td><td>${esc(c.nativePermission)}：${c.nativeGranted?'已匹配':'未匹配'}</td></tr>`).join('');
        openDrawer('当前账号操作权限诊断','仅显示权限与当前范围，不含凭证',`<p>中央身份：${esc(report.centralAdminLevel)}；EHMS身份：${esc(report.role)}；会话只读：${report.readOnly?'是':'否'}。</p><p>当前写入范围：${esc(readiness.message||'单一区域可写')}。管理员也需在门户选择单一区域，不能在全局查询范围提交修改。</p><div class="table-wrap"><table class="data-table"><thead><tr><th>受限动作</th><th>中央菜单 / 动作</th><th>中央授权</th><th>EHMS原生授权</th></tr></thead><tbody>${rows||'<tr><td colspan="4">已登记动作没有权限缺项，仍需满足当前区域与业务状态。</td></tr>'}</tbody></table></div><button type="button" class="button" id="copyBusinessAccessDiagnostic">复制诊断（不含凭证）</button><textarea readonly id="businessAccessDiagnosticText" aria-label="权限诊断文本" rows="8" style="width:100%;margin-top:12px"></textarea>`);
        const text=JSON.stringify({...report,writeScope:readiness},null,2);document.getElementById('businessAccessDiagnosticText').value=text;
        document.getElementById('copyBusinessAccessDiagnostic').onclick=async()=>{try{await navigator.clipboard.writeText(text);toast('已复制权限诊断，不含密码、Cookie、令牌或Key');}catch{document.getElementById('businessAccessDiagnosticText').select();toast('请复制下方诊断文本');}};
      };nav.append(diagnostic);
    }
    const target=pickBack(),targetLabel=target?.page==='asset-detail'?'设备详情':menuInfo(target?.page)?.label;
    const backLabel=target?.page==='dashboard'?'返回驾驶舱':target?.page==='fleet'?'返回设备列表':targetLabel?'返回 '+targetLabel:'返回上一页';
    let backNav=document.getElementById('businessBackNav');
    if(!backNav){backNav=document.createElement('nav');backNav.id='businessBackNav';backNav.className='business-back-nav';backNav.setAttribute('aria-label','页面返回');view.parentNode.insertBefore(backNav,nav);}
    const detailBack=view.querySelector('[data-return-list]');
    const showBack=!!target&&!detailBack&&!document.body.classList.contains('ehm-auth-locked');
    if(showBack){
      let b=document.getElementById('businessBack');
      if(!b){b=document.createElement('button');b.id='businessBack';b.type='button';b.className='button';b.onclick=back;backNav.append(b);}
      const text='← '+backLabel;if(b.textContent!==text)b.textContent=text;
    }else if(backNav.firstChild)backNav.replaceChildren();
    view.querySelectorAll('[data-return-list]').forEach(b=>{b.onclick=back;if(b.textContent!=='← '+backLabel)b.textContent='← '+backLabel;b.hidden=!target;});
    document.querySelectorAll('#navigation .nav-group').forEach(el=>{const current=el.dataset.group===(group?.id||(state.page==='asset-detail'?'equipment':''));el.classList.toggle('current-group',current);if(current)el.classList.add('open');});
    // A direct detail URL also has a consistent back action and breadcrumb.
    const readiness=scope.writeReadiness(auth);
    document.querySelectorAll('[data-action],[data-dossier-action],[data-dossier-archive]').forEach(b=>{
      const action=b.dataset.action,dossier=['edit','upload','basis'].includes(b.dataset.dossierAction)||b.hasAttribute('data-dossier-archive');
      if(!dossier&&!policy.isWriteAction(action))return;
      if(!readiness.allowed){if(!b.disabled)b.dataset.scopeBlocked='1';b.disabled=true;b.title=readiness.message;}
      else if(b.dataset.scopeBlocked){delete b.dataset.scopeBlocked;if(!b.dataset.authBlocked&&(!action||!policy.enabled(auth)||policy.action(auth,action,b.dataset.status,state.page))){b.disabled=false;b.removeAttribute('title');}}
    });
    const selector=document.getElementById('siteSelect');if(selector){const s=auth?.dataScope;selector.textContent=auth?.mode==='iam'?(s?.mode==='GLOBAL'?'全局查询':s?.source==='IAM_VERIFIED_CONTEXT'?(s.active||[]).filter(t=>t.projectId===auth.projectId&&t.subsystemCode==='EHMS').map(t=>t.regionId).join('、')||'未选择区域':'区域待确认'):'本地数据区域';selector.title='在统一门户选择授权范围，重新进入后生效';}
    if(restore&&!state.backendLoading&&restore.entry===readCurrent()&&state.page===restore.entry.page){
      const content=document.getElementById('content');if(content)content.scrollTop=restore.scroll||0;restore=null;
    }
  }
  // Scope may change after a form opens. Requests also run preflight and the backend still checks.
  document.addEventListener('click',event=>{
    const b=event.target.closest('[data-context-page]');if(b&&b.disabled){event.preventDefault();return;}
    const target=event.target.closest('[data-action],[data-dossier-action],[data-dossier-archive]');if(!target)return;
    if(policy.isWriteAction(target.dataset.action)||['edit','upload','basis'].includes(target.dataset.dossierAction)||target.hasAttribute('data-dossier-archive')){
      const readiness=scope.writeReadiness(auth);if(!readiness.allowed){event.preventDefault();event.stopImmediatePropagation();toast(readiness.message);}
    }
  },true);
  document.addEventListener('ehm-auth-change',()=>{trail.clear();current=null;restore=null;state.cockpitFilter=null;state.cockpitDailyPage=1;state.cockpitQualityPage=1;Object.assign(state.crud,{keyword:'',area:'',type:'',condition:'',healthBand:'',page:1});const finder=document.getElementById('menuFinder');if(finder){finder.value='';finder.dispatchEvent(new Event('input'));}schedule();});
  new MutationObserver(schedule).observe(document.getElementById('pageView'),{childList:true,subtree:true});
  auth?.ready.then(schedule);schedule();
})();
