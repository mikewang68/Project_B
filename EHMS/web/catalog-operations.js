// Local projection only: do not replace asset, quality or assessment records.
(function(){
  if(location.origin!=='http://127.0.0.1:18295')return;
  const pages=new Set(['dashboard','my-tasks','shift-handover','fleet','asset-profile','bom','measurement',
    'alarm-center','fault-codes','workorders','inspection','maintenance-plan','repair-retest']);
  const local=()=>EhmAuth.mode==='local'&&EhmAuth.user&&!window.EhmCentralPolicy?.enabled(EhmAuth);
  let frames={},readAt=0,flight,lastWindow=null,initialized=false,overviewWindow=null;
  function clear(){frames={};readAt=0;flight=null;lastWindow=null;initialized=false;overviewWindow=null;}
  document.addEventListener('ehm-auth-change',clear);
  window.catalogRetestPoint=(source,p)=>local()&&source?.startsWith('CSIM-')&&Date.now()-readAt<120000
    &&p.sourceProtocol==='未映射'&&p.sourceAddress==='待确认（未接入）'
    &&Number.isFinite(frames[p.assetCode]?.values?.[p.code]);
  async function board(){
    if(Date.now()-readAt<10000)return frames;
    if(flight)return flight;
    const user=EhmAuth.user;
    const request=apiRequest('/data-quality/catalog-board').then(data=>{
      if(local()&&user===EhmAuth.user&&request===flight){frames=data;readAt=Date.now();}
      return frames;
    }).finally(()=>{if(flight===request)flight=null;});
    flight=request;return request;
  }
  function fill(){
    for(const el of document.querySelectorAll('[data-sim-value]')){
      const point=el.dataset.simValue,value=frames[point.split('-').slice(0,3).join('-')]?.values?.[point];
      el.textContent=Number.isFinite(value)?' · 模拟 '+value+el.dataset.unit:'';
    }
    for(const btn of document.querySelectorAll('tbody .table-link[data-action="openAsset"]')){
      const code=btn.dataset.id,cell=btn.closest('tr').cells[3],values=frames[code]?.values;
      cell.querySelector('[data-live]')?.remove();
      if(!values)continue;
      const row=document.createElement('small');row.dataset.live='';
      const level=values[code+'-SILO-LEVEL'];
      const alarm=ALARMS.some(a=>a.deviceCode===code&&a.alarmNo?.startsWith('CSIM-')&&!['已关闭','已抑制','已作废'].includes(a.status));
      row.textContent='模拟 · '+(Number.isFinite(level)?'料位 '+level+'%':Object.keys(values).length+' 点更新')+(alarm?' · 有告警':'');
      cell.append(row);
    }
  }
  function sync(at){
    const windowId=Math.floor(at/1800);
    if(window.EhmLiveRead?.editing()||!state.backendConnected)return;
    if(!initialized&&['inspection','maintenance-plan'].includes(state.page)&&!state.maintenanceProgram.loading){
      initialized=true;void loadMaintenanceProgram();
    }
    if(state.page==='dashboard'&&overviewWindow!==windowId&&!state.visual.loading){
      overviewWindow=windowId;
      void loadVisualOverview();
    }
    if(state.page==='repair-retest'&&!state.caseFlow.loading&&!state.caseFlow.value&&!state.caseFlow.error){
      const item=ALARMS.find(a=>a.alarmNo?.startsWith('CSIM-'));
      if(item&&!state.caseFlow.alarmNo){state.caseFlow.alarmNo=item.alarmNo;void loadCaseFlow();}
    }
    if(lastWindow===windowId)return;
    const first=lastWindow===null;
    lastWindow=windowId;
    if(first)return;
    for(const key of ['tasks','handovers'])EHM_GOV.loaded[key]=false;
    if(['inspection','maintenance-plan'].includes(state.page))void loadMaintenanceProgram();
    void loadBackendData();
  }
  customElements.define('ehm-catalog-run',class extends HTMLElement{
    connectedCallback(){
      queueMicrotask(()=>this.update());
      this.timer=setInterval(()=>this.update(),15000);
    }
    disconnectedCallback(){clearInterval(this.timer);}
    async update(){
      if(document.hidden||!local()||!this.isConnected||this.busy)return;
      this.busy=true;
      try{
        const data=await board();
        if(!this.isConnected||!local())return;
        fill();
        const codes=Object.keys(data),at=data[codes[0]]?.at;
        if(!at){this.replaceChildren();return;}
        sync(at);
        if(!this.isConnected)return;
        const count=codes.reduce((n,k)=>n+Object.keys(data[k].values).length,0);
        const alarm=ALARMS.find(a=>a.alarmNo?.startsWith('CSIM-')&&data[a.deviceCode]);
        const work=WORK_ORDERS.find(o=>o.orderNo?.startsWith('CSIM-')&&data[o.deviceCode]);
        const time=new Date(at*1000).toLocaleTimeString('zh-CN',{hour12:false});
        const orderPage=['workorders','repair-retest','maintenance-plan','inspection'].includes(state.page);
        const selected=['measurement','bom'].includes(state.page)&&state.structure.assetCode;
        const code=(orderPage&&work?.deviceCode)||(data[selected]&&selected)||alarm?.deviceCode||codes[0];
        const eventPage=['alarm-center','dashboard','fault-codes'].includes(state.page);
        const point=eventPage&&alarm&&Object.keys(data[alarm.deviceCode].values).find(k=>alarm.summary.includes(k+' '));
        this.innerHTML=`<div class="notice-bar"><strong>运行模拟 · ${codes.length} 台 / ${count} 点</strong>
          <span>${time} · 每分钟更新，不计入现场在线率。</span>
          <button type="button" class="button" id="openCatalogMonitor">${point?'告警曲线 · '+esc(alarm.deviceCode):'查看模拟曲线'}</button>
          ${work&&orderPage?'<button type="button" class="button" id="catalogOrder">维修 · '+esc(work.deviceCode)+'</button><button type="button" class="button" id="catalogHistory">该设备日历</button>':''}</div>`;
        this.querySelector('#openCatalogMonitor').onclick=()=>{
          state.visual.assetCode=code;
          if(point){state.visual.pointCode=point;state.visual.hours=24;}
          setPage('realtime');
        };
        if(work&&orderPage){
          this.querySelector('#catalogOrder').onclick=e=>{
            e.currentTarget.dataset.action='openOrderRepair';e.currentTarget.dataset.id=work.orderNo;handleAction(e);
          };
          this.querySelector('#catalogHistory').onclick=()=>{state.maintenanceProgram.assetCode=work.deviceCode;setPage('maintenance-plan');};
        }
      }catch{this.replaceChildren();frames={};readAt=0;fill();}
      finally{this.busy=false;}
    }
  });
  const render=renderPage;
  renderPage=function(...args){
    const result=render.apply(this,args);
    const page=document.querySelector('#pageView .page');
    if(page&&local()&&pages.has(state.page)&&!page.querySelector('ehm-catalog-run')){
      const status=document.createElement('ehm-catalog-run');
      page.insertBefore(status,page.children[1]||null);
    }
    return result;
  };
})();
