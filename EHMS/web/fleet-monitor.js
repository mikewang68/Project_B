(function(root){
  "use strict";
  const labels={NORMAL:"正常运行",WARNING:"有警告",FAULT:"故障告警",STOPPED:"停运",UNKNOWN:"待核实"};
  const order=["FAULT","WARNING","NORMAL","STOPPED","UNKNOWN"];
  function tone(row,now,stale=false){
    if(stale||!Object.hasOwn(labels,row.state))return "UNKNOWN";
    if(["NORMAL","STOPPED"].includes(row.state) && !(Date.parse(row.validUntil)>now))return "UNKNOWN";
    return row.state;
  }
  async function pages(request, signal){
    const result=new Map();
    let expected=null;
    for(let page=0;page<(expected?.pages||1);page++){
      const data=await request("/realtime/fleet?page="+page+"&size=200",{signal,cache:"no-store",timeoutMs:12000});
      if(!data||data.page!==page||!Array.isArray(data.content)||!Number.isSafeInteger(data.totalPages)
          ||data.totalPages<0||!Number.isSafeInteger(data.totalElements)||data.totalElements<0
          ||(expected&&(data.totalPages!==expected.pages||data.totalElements!==expected.total)))throw Error("台账在读取时发生变化，请重试");
      expected={pages:data.totalPages,total:data.totalElements};
      for(const row of data.content){
        if(typeof row?.code!=="string"||!row.code||result.has(row.code))throw Error("设备列表不完整，请重试");
        result.set(row.code,row);
      }
    }
    if(result.size!==expected.total)throw Error("设备列表不完整，请重试");
    return [...result.values()];
  }
  function groupsOf(rows, query, filter, now, stale){
    const groups=new Map();
    for(const row of rows){
      if(filter&&tone(row,now,stale)!==filter)continue;
      if(query&&![row.code,row.name,row.type,row.area].some(v=>String(v||"").toLowerCase().includes(query)))continue;
      const area=row.area||"未分区", type=row.type||"未分类", key=JSON.stringify([area,type]);
      if(!groups.has(key))groups.set(key,{area,type,rows:[]});
      groups.get(key).rows.push(row);
    }
    const collator=new Intl.Collator("zh-CN",{numeric:true});
    const ordered=[...groups.values()].map(g=>({...g,rows:g.rows.sort((a,b)=>collator.compare(a.code,b.code))}));
    const catalogOrder=g=>g.rows[0].code.match(/^CAT-([PS]\d{2})-/)?.[1]||"ZZ";
    return ordered.sort((a,b)=>collator.compare(a.area,b.area)||collator.compare(catalogOrder(a),catalogOrder(b))
      ||collator.compare(a.type,b.type));
  }
  if(typeof module!=="undefined"){module.exports={tone,pages,groupsOf};return;}
  const glyphs=root.EhmFleetGlyphs;
  const html=value=>esc(String(value??""));
  const when=value=>value!=null&&Number.isFinite(new Date(value).getTime())?new Date(value).toLocaleString("zh-CN",{hour12:false}):"—";
  const S={identity:null,rows:[],success:0,now:0,selected:"",alarmPage:0,alarmData:null,error:"",query:"",filter:"",flight:null,alarmFlight:null};
  const asIdentity=()=>JSON.stringify([root.EhmAuth?.user?.id,root.EhmAuth?.user?.username,root.EhmAuth?.user?.code,
    root.EhmAuth?.projectId,root.EhmAuth?.authorizationVersion,root.EhmAuth?.dataScope,root.EhmAuth?.menuOperations]);
  const hasSession=()=>Boolean(root.EhmAuth?.user||root.EhmAuth?.enabled===false);
  const canReadAlarms=()=>!root.EhmCentralPolicy?.enabled(root.EhmAuth)||root.EhmCentralPolicy.page(root.EhmAuth,"alarm-center");
  const board=()=>document.querySelector("ehm-fleet-monitor");
  function reset(){
    S.flight?.abort(); S.alarmFlight?.abort();
    Object.assign(S,{identity:null,rows:[],success:0,now:0,selected:"",alarmPage:0,alarmData:null,error:"",query:"",filter:"",flight:null,alarmFlight:null});
  }
  async function read(manual=false){
    if(!board()||document.hidden||!hasSession())return;
    const id=asIdentity();
    if(S.identity!==id){reset();S.identity=id;}
    if(S.flight||(!manual&&S.success&&Date.now()-S.success<19500))return;
    const flight=new AbortController();
    S.flight=flight;board()?.paint();
    try{
      const rows=await pages(apiRequest,flight.signal);
      if(S.flight!==flight||asIdentity()!==id)return;
      S.rows=rows;S.success=Date.now();S.error="";
      S.now=Date.parse(rows[0]?.checkedAt)||S.success;
      if(S.selected&&!rows.some(r=>r.code===S.selected))clearSelection();
      if(S.selected)void loadAlarms(false);
    }catch(error){
      if(S.flight!==flight||asIdentity()!==id)return;
      if([401,403,409].includes(error.status)){S.rows=[];S.success=0;clearSelection();}
      S.error=error.status===409?"当前为多区域或全局视图，请从统一门户选择一个已授权区域后进入":error.message||"未能读取设备实时状态";
    }finally{if(S.flight===flight){S.flight=null;board()?.paint();}}
  }
  function clearSelection(){
    S.alarmFlight?.abort(); Object.assign(S,{selected:"",alarmData:null,alarmPage:0,alarmFlight:null});
  }
  async function loadAlarms(resetData=true){
    S.alarmFlight?.abort(); S.alarmFlight=null;
    if(resetData)S.alarmData=null;
    if(!S.selected||!canReadAlarms()){board()?.paint();return;}
    const code=S.selected,page=S.alarmPage, identity=S.identity,c=new AbortController(); S.alarmFlight=c;
    if(resetData)board()?.paint();
    try{
      const value=await apiRequest("/realtime/fleet/"+encodeURIComponent(code)+"/alarms?page="+page+"&size=20",
        {signal:c.signal,cache:"no-store",timeoutMs:12000});
      if(S.identity!==identity||asIdentity()!==identity||S.alarmFlight!==c)return;
      if(value?.page!==page||!Array.isArray(value?.content)||!Number.isSafeInteger(value.totalPages)
           ||!Number.isSafeInteger(value.totalElements))throw Error("告警响应不完整");
      if(page>0&&page>=value.totalPages){S.alarmPage=Math.max(0,value.totalPages-1);void loadAlarms();return;}
      S.alarmData=value;
    }catch(error){
      if(S.identity===identity&&asIdentity()===identity&&S.alarmFlight===c)S.alarmData={error:error.message||"未能读取告警"};
    }finally{if(S.alarmFlight===c){S.alarmFlight=null;board()?.paint();}}
  }
  function badge(state){return '<span class="fleet-status" data-tone="'+state+'">'+labels[state]+'</span>';}
  function alarmMarkup(){
    const value=S.alarmData;
    if(!canReadAlarms())return '<p>当前账号没有实时告警中心查看权限。</p>';
    if(!value)return '<p role="status">正在读取本设备告警…</p>';
    if(value.error)return '<p role="alert">'+html(value.error)+'</p><button type="button" data-fleet="retry-alarm" class="button">重试</button>';
    if(!value.content.length)return '<p>当前数据库未查到该设备的告警记录。没有记录不代表设备正常。</p>';
    const rows=value.content.map(a=>'<li><b>'+html(a.level||"未定级")+' · '+html(a.alarmNo)+'</b><span>'+html(a.summary)
       +'</span><small>'+html([a.component,a.status,a.simulated?"模拟 · 非现场":null,when(a.occurredAt)].filter(Boolean).join(" · "))+'</small></li>').join("");
    return '<ol class="fleet-alarm-list">'+rows+'</ol><div class="fleet-alarm-pages"><span>共 '+value.totalElements+' 条 · 第 '+(S.alarmPage+1)+' 页</span>'
      +'<button type="button" class="button" data-fleet="alarm-prev" '+(S.alarmPage===0?"disabled":"")+'>上一页</button>'
      +'<button type="button" class="button" data-fleet="alarm-next" '+(S.alarmPage+1>=value.totalPages?"disabled":"")+'>下一页</button></div>';
  }
  class FleetMonitor extends HTMLElement{
    connectedCallback(){
      if(this.initialized)return;
      this.initialized=true;
      if(S.identity&&S.identity!==asIdentity())reset();
      this.innerHTML='<section class="fleet-board panel" aria-label="全场设备二维实时总览">'
        +'<header class="fleet-head"><div><p>设备健康 / 实时监测</p><h2>全场设备二维总览</h2>'
        +'<div class="fleet-fine">显示当前授权范围内的活动台账。动画仅表示监测状态，不是设备动作或作业许可。</div></div>'
        +'<button class="button" type="button" data-fleet="refresh">刷新</button></header>'
        +'<div class="fleet-tools"><label>搜索 <input class="control" type="search" data-fleet="query" placeholder="设备名称 / 编码 / 类型 / 区域"></label>'
        +'<label>状态 <select class="control" data-fleet="filter"><option value="">全部状态</option>'
        +order.map(k=>'<option value="'+k+'">'+labels[k]+'</option>').join("")+'</select></label>'
        +'<span class="fleet-sync" data-out="sync" role="status"></span></div><div class="fleet-legend" data-out="legend"></div>'
        +'<div class="fleet-detail" data-out="detail" hidden></div><div class="fleet-groups" data-out="groups"></div></section>';
      const query=this.querySelector('[data-fleet="query"]'),filter=this.querySelector('[data-fleet="filter"]');
      query.value=S.query;filter.value=S.filter;
      query.addEventListener("input",()=>{S.query=query.value;this.paint();});
      filter.addEventListener("change",()=>{S.filter=filter.value;this.paint();});
      this.addEventListener("click",this.activate);
      this.paint();void read();
    }
    activate(event){
      const button=event.target.closest("button[data-fleet]");if(!button||!this.contains(button))return;
      // Buttons are handled by the component, not the legacy document click fallback.
      event.stopPropagation();
      const action=button.dataset.fleet;
      if(action==="refresh")return void read(true);
      if(action==="close"){
        const code=S.selected;clearSelection();this.paint();this.cardButton(code)?.focus();return;
      }
      if(action==="select"&&S.rows.some(row=>row.code===button.dataset.code)){
        clearSelection(); S.selected=button.dataset.code; this.paint();void loadAlarms();
        const head=this.querySelector("[data-fleet-title]");
        head?.focus({preventScroll:true});head?.scrollIntoView({block:"nearest"});return;
      }
      if(action==="alarm-prev"&&S.alarmPage>0)S.alarmPage--;
      else if(action==="alarm-next"&&S.alarmPage+1<(S.alarmData?.totalPages||0))S.alarmPage++;
      else if(action!=="retry-alarm")return;
      void loadAlarms();
    }
    cardButton(code){return [...this.querySelectorAll('[data-fleet="select"]')].find(b=>b.dataset.code===code);}
    fill(name,markup){
      const target=this.querySelector('[data-out="'+name+'"]');
      if(target.fleetMarkup===markup)return;
      target.fleetMarkup=markup;target.innerHTML=markup;
    }
    paint(){
      const current=S.identity===asIdentity()&&hasSession(), rows=current?S.rows:[];
      const elapsed=S.success?Date.now()-S.success:Infinity;
      const now=S.now+Math.max(0,elapsed),stale=S.error!==""||elapsed>45000;
      const rowState=r=>tone(r,now,stale), grouped=groupsOf(rows,S.query.trim().toLowerCase(),S.filter,now,stale);
      const shown=grouped.reduce((n,g)=>n+g.rows.length,0), counts=Object.fromEntries(order.map(k=>[k,0]));
      rows.forEach(r=>counts[rowState(r)]++);
      this.fill("sync",current&&S.error?html("刷新失败 · "+S.error+(rows.length?"；保留上次设备清单，状态待核实":""))
        :!S.success?"正在读取已授权设备…":html((stale?"状态已过期 · ":"每 20 秒刷新 · ")+"上次读取 "+when(S.success)));
      this.fill("legend",order.map(k=>'<span>'+badge(k)+' <b>'+counts[k]+'</b></span>').join("")
        +'<span class="fleet-count">显示 '+shown+' / '+rows.length+' 台</span>');
      const active=document.activeElement, focused=active?.dataset?.fleet==="select"?active.dataset.code:null;
      this.fill("groups",grouped.map(g=>'<section class="fleet-group"><h3>'+html(g.type)+' <small>'+html(g.area)
        +' · '+g.rows.length+' 台</small></h3><div class="fleet-cards">'+g.rows.map(row=>'<button type="button" class="fleet-card" data-fleet="select" data-code="'+html(row.code)
        +'" data-tone="'+rowState(row)+'" aria-expanded="'+(S.selected===row.code)+'" aria-controls="fleetDeviceDetail" title="'+html(row.name+" · "+row.code)+'">'
        +glyphs.svg(glyphs.key(row))+'<span class="fleet-device"><strong>'+html(row.name)+'</strong><small>'+html(row.code)+'</small></span>'
        +badge(rowState(row))+(row.alarms&&!stale?'<small class="fleet-alarm-count">'+html(row.alarms)+' 条告警</small>':"")+'</button>').join("")
        +'</div></section>').join("")||'<p class="fleet-empty">'+(rows.length?"没有符合筛选条件的设备。":current&&S.error?"未能读取设备清单。":S.success?"当前授权范围内没有活动设备。":"正在读取设备清单。")+'</p>');
      if(focused&&document.activeElement!==active)this.cardButton(focused)?.focus({preventScroll:true});
      const selected=rows.find(r=>r.code===S.selected), detail=this.querySelector('[data-out="detail"]');
      detail.hidden=!selected;detail.id="fleetDeviceDetail";
      const focusedControl=detail.contains(active)?active.dataset?.fleet:null;
      this.fill("detail",selected?'<section aria-labelledby="fleetDeviceTitle"><div class="fleet-detail-head" data-tone="'+rowState(selected)+'">'
        +glyphs.svg(glyphs.key(selected))+'<div><h3 id="fleetDeviceTitle" data-fleet-title tabindex="-1">'+html(selected.name)+'</h3>'
        +'<p>'+html([selected.code,selected.type,selected.area].filter(Boolean).join(" · "))+'</p></div>'
        +badge(rowState(selected))+'<button type="button" data-fleet="close" class="button">关闭详情</button></div>'
        +'<p class="fleet-fine">'+html((stale?"数据已过期或刷新失败":(selected.validUntil&&Date.parse(selected.validUntil)<=now&&selected.feedbackState!=="UNKNOWN"?"运行反馈已过期":selected.feedbackReason))
          +(selected.pointCode?" · "+selected.pointCode:"")+(selected.sourceTime?" · 源时间 "+when(selected.sourceTime):""))
        +'</p><h4>本设备告警</h4>'+alarmMarkup()+'</section>':"");
      if(focusedControl&&document.activeElement!==active)detail.querySelector('[data-fleet="'+focusedControl+'"]:not([disabled])')?.focus({preventScroll:true});
    }
  }
  customElements.define("ehm-fleet-monitor",FleetMonitor);
  const priorAlarmCenter=renderAlarmCenterLive;
  renderAlarmCenterLive=function(){
    const markup=priorAlarmCenter();
    if(root.EhmCentralPolicy?.enabled(root.EhmAuth)&&!root.EhmCentralPolicy.page(root.EhmAuth,"realtime"))return markup;
    return markup.replace('<div class="page-actions">','<div class="page-actions">'+gotoButton("全场二维监测","realtime"));
  };
  setInterval(()=>{if(board()&&!document.hidden){board().paint();void read();}},5000);
  document.addEventListener("visibilitychange",()=>{if(!document.hidden&&board()){board().paint();void read();}});
  document.addEventListener("ehm-auth-change",()=>{if(!hasSession()||S.identity!==asIdentity())reset();board()?.paint();void read();});
  document.addEventListener("ehm-fleet-asset-changed",()=>{S.success=0;void read();});
  class FleetIconPreview extends HTMLElement{
    connectedCallback(){
      const form=this.closest(".form-grid");
      if(!form)return;
      const type=form.querySelector("#assetType"),icon=form.querySelector("#assetAnimationKey"),code=form.querySelector("#assetCode");
      const paint=()=>{const key=glyphs.key({animationKey:icon?.value,type:type?.value,code:code?.value});
        this.innerHTML=glyphs.svg(key)+"<span>"+html(glyphs.options.find(([k])=>k===key)?.[1]||"通用设备")+"</span>";};
      [type,icon,code].forEach(x=>x?.addEventListener("input",paint));paint();
    }
  }
  customElements.define("ehm-fleet-icon-preview",FleetIconPreview);
})(globalThis);
