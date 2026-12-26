(function(root){
  'use strict';
  // Only the quality of the readings is reported here, not a guessed equipment health score.
  const labels={simulated:'运行模拟',alarm:'活动告警',pending:'待接入',usable:'数值可用',partial:'部分接入',attention:'质量待核',range:'超量程',missing:'缺测 / 过期'};
  function classify(p,now=Date.now()){
    if(p.catalogSim)return 'simulated';
    if(!p.enabled||p.qualityStatus==='DISABLED')return 'pending';
    const when=Date.parse(p.sourceTimestamp);
    if(!Number.isFinite(when)||!Number.isFinite(p.lastValue)||p.qualityStatus==='MISSING'||
       now-when>Math.max(30,5*p.sampleIntervalSeconds)*1000)return 'missing';
    if(when>now+2000||!Number.isFinite(p.sampleIntervalSeconds)||p.sampleIntervalSeconds<=0)return 'attention';
    if(p.qualityStatus==='OUT_OF_RANGE')return 'range';
    return p.qualityStatus==='GOOD'?'usable':'attention';
  }
  function partState(points,now=Date.now()){
    const observed=points.map(p=>classify(p,now));
    for(const state of ['range','attention','missing'])if(observed.includes(state))return state;
    if(observed.includes('simulated'))return 'simulated';
    if(!observed.includes('usable'))return 'pending';
    return observed.includes('pending')?'partial':'usable';
  }
  function activeAlarms(code,rows){
    return rows.filter(a=>a.deviceCode===code&&!a.closedAt&&
      ['新建','待确认','已确认','处理中','待验证','NEW','PENDING_ACKNOWLEDGEMENT','ACKNOWLEDGED','INVESTIGATING','WAITING_VERIFICATION'].includes(a.status));
  }
  function join(code,parts,points,anchors,alerts=[]){
    const local=points.filter(p=>p.assetCode===code);
    const items=parts.filter(c=>c.assetCode===code&&!c.archived).map(c=>{
      const key=c.code.startsWith(code+'-')?c.code.slice(code.length+1):'';
      const readings=local.filter(p=>p.componentCode===c.code);
      const alarms=activeAlarms(code,alerts).filter(a=>a.component===c.code||
        readings.some(p=>p.pointCode&&p.pointCode===a.component)||
        (a.component&&a.component===c.name&&parts.filter(b=>b.assetCode===code&&b.name===a.component).length===1));
      return {...c,key,alarms,statusText:c.status,xy:Object.hasOwn(anchors,key)?anchors[key]:null,readings,status:alarms.length?'alarm':partState(readings)};
    });
    return items.sort((a,b)=>(a.xy?.[1]??999)-(b.xy?.[1]??999)||(a.xy?.[0]??999)-(b.xy?.[0]??999));
  }
  if(typeof module==='object'&&module.exports){module.exports={classify,partState,join,activeAlarms};return;}
  const policy=page=>!EhmCentralPolicy.enabled(EhmAuth)||EhmCentralPolicy.page(EhmAuth,page);
  const scope=()=>JSON.stringify([EhmAuth.user?.username,EhmAuth.projectId,EhmAuth.authorizationVersion,EhmAuth.dataScope]);
  const date=at=>Number.isFinite(Date.parse(at))?new Date(at).toLocaleString('zh-CN',{hour12:false}):'未采集';
  const badge=s=>`<span class="eq-tag eq-${s}">${labels[s]}</span>`;
  function reference(r){
    if(!r)return '';
    const url=/^https:\/\//.test(r.sourceUrl)?`<a target="_blank" rel="noopener noreferrer" href="${esc(r.sourceUrl)}">查看资料 ↗</a>`:'';
    return `<section class="eq-ref"><div class="eq-head"><h3>参考选型 · ${esc(r.model)}</h3>${url}</div>
      <dl>${[['资料来源',r.supplier],['工艺位置',r.station],['清单规格',r.requirement],['样本参数',r.specification],['巡检重点',r.inspection],['适用限制',r.limitation]].map(([k,v])=>`<div><dt>${k}</dt><dd>${esc(v)}</dd></div>`).join('')}</dl></section>`;
  }
  function schematic(drawing,items,selected){
    return `<svg viewBox="0 0 600 320" role="group" aria-label="可选择的设备部件示意图">
      <defs><linearGradient id="ehmSteel"><stop stop-color="#688ea6"/><stop offset=".45" stop-color="#dcebf5"/><stop offset="1" stop-color="#82a3be"/></linearGradient></defs>
      <path d="M40 295H560" stroke="#7496ad" stroke-width="2"/>${drawing.geometry}
      ${items.map((c,i)=>!c.xy?'':`<g transform="translate(${c.xy})" class="eq-pin eq-${c.status}" data-part="${i}" tabindex="0" role="button"
          aria-pressed="${c===selected}" aria-label="${esc(c.name)}，${labels[c.status]}">
          <title>${esc(c.name)} · ${labels[c.status]}</title><circle r="17" class="eq-outline"/><circle r="13" class="eq-dot"/>
          <text text-anchor="middle" y="5">${i+1}</text></g>`).join('')}</svg>`;
  }
  function details(c){
    if(!c)return '<p>未登记部件。</p>';
    const list=c.readings.map(p=>{
      const s=classify(p),valid=['range','usable','simulated'].includes(s);
      return `<div class="eq-point"><header><b>${esc(p.name)}</b>${badge(s)}</header>
        <strong>${valid?esc(p.lastValue):'—'} <small>${esc(p.unit)}</small></strong>
        <code>${esc(p.pointCode)}</code><small>源时间 · ${date(p.sourceTimestamp)}</small>
        <small>${s==='pending'?'规划点或已停用，不参与判断':esc(p.message||labels[s])}</small></div>`;
    }).join('');
    return `<div class="eq-head"><h3>${esc(c.name)}</h3>${badge(c.status)}</div>
       <code>${esc(c.code)}</code><p>${esc(c.position)} · ${esc(c.statusText||c.category)}</p>
       ${c.alarms.map(a=>`<p class="eq-warning">${esc(a.level)} · ${esc(a.alarmNo)} · ${esc(a.status)}<br>${esc(a.summary)}</p>`).join('')}
       ${c.xy?'':'<p>此部件暂未标定图中位置。</p>'}${list||'<p>尚未配置测点</p>'}`;
  }
  class EquipmentMap extends HTMLElement{
    connectedCallback(){
      this.code=this.dataset.code;
      this.identity=scope();
      this.onclick=e=>{
        const manage=e.target.closest('[data-manage-structure]');
        if(manage){
          e.stopPropagation();
          const page=manage.dataset.manageStructure;
          if(!this.current()||!policy(page))return;
          state.asset=this.code;
          setPage(page,{componentCode:manage.dataset.component||''});
          return;
        }
        const item=e.target.closest('[data-part]');
        if(item){
          e.stopPropagation();
          this.selected=this.items[+item.dataset.part].code;
          this.paint();
        }else if(e.target.closest('[data-map-refresh]')){
          e.stopPropagation();this.load(true);
        }
      };
      this.onkeydown=e=>{
        if(e.target.matches('g[data-part]')&&['Enter',' '].includes(e.key)){
          e.preventDefault();e.target.dispatchEvent(new MouseEvent('click',{bubbles:true}));
        }
      };
      this.load(true);
      this.timer=setInterval(()=>{if(!document.hidden&&this.items)this.load(false);},15000);
    }
    disconnectedCallback(){clearInterval(this.timer);this.controller?.abort();}
    current(){return this.isConnected&&this.identity===scope()&&EhmAuth.user&&this.code===this.dataset.code;}
    async load(full){
      if(!this.current()||this.busy)return;
      const code=encodeURIComponent(this.code);
      const view=policy('asset-profile'), parts=policy('bom')||policy('asset-tree');
      const quality=policy('data-quality')&&policy('measurement');
      if(!view||!parts||!quality){
        this.innerHTML='<p>查看部件图需要设备档案、部件、测点和数据质量查看权限。</p>';return;
      }
      this.busy=true;
      this.controller=new AbortController();
      const options={signal:this.controller.signal,timeoutMs:12000};
      if(!this.items)this.innerHTML='<p class="eq-load">正在读取设备结构和测点…</p>';
      try{
        const [d,components,raw,alerts,preview]=await Promise.all([
          full?apiRequest('/devices/'+code+'/dossier',options):this.dossier,
          full?apiList('/assets/'+code+'/components',options):this.parts,
          apiList('/data-quality/points?assetCode='+code,options),
          policy('alarm-center')?apiList('/alarms?keyword='+code,options).catch(()=>null):null,
          window.catalogReadings?.(this.code,options).catch(()=>null)
        ]);
        if(!this.current())return;
        if(d.assetCode!==this.code)throw Error('档案与设备不一致');
        const points=window.catalogOverlay?.(raw,this.code,preview)||raw;
        const ref=d.planningReference;
        if(!ref||!this.code.startsWith('CAT-'+ref.family+'-')){this.replaceChildren();return;}
        this.dossier=d;this.parts=components;this.points=points.filter(p=>p.assetCode===this.code);
        this.drawing=EhmSchematic(ref.family);
        this.alerts=alerts?activeAlarms(this.code,alerts):null;
        this.items=join(this.code,components,points,this.drawing.anchors,this.alerts||[]);
        this.readAt=new Date().toLocaleTimeString('zh-CN',{hour12:false});
        this.paint();
      }catch(e){
        if(!this.current())return;
        this.innerHTML='<p class="eq-load">未能读取本设备状态，没有沿用旧值。 <button type="button" class="button" data-map-refresh>重试</button></p>';
      }finally{this.busy=false;}
    }
    paint(){
      const items=this.items, current=items.find(c=>c.code===this.selected)||items[0];
      const focused=this.contains(document.activeElement)?document.activeElement:null;
      const focus=focused?.hasAttribute('data-part')?focused.localName+'[data-part="'+focused.dataset.part+'"]':null;
      const count=items.reduce((n,c)=>n+c.readings.length,0);
      const active=this.points.filter(p=>p.assetCode===this.code&&p.enabled).length;
      this.innerHTML=`<section class="eq-map panel">
        <div class="eq-head"><div><h2>部件与测点</h2><small>${items.length} 个部件 · ${count} 个关联测点 · ${active} 个现场启用 · ${this.points.filter(p=>p.catalogSim).length} 个模拟 · ${this.alerts?this.alerts.length+' 条活动告警':'告警未读取'}</small></div>
        <div class="eq-controls"><small>${this.readAt} 读取 · 每 15 秒更新</small><button type="button" data-map-refresh class="button">刷新状态</button></div></div>
        ${this.alerts?.filter(a=>!items.some(c=>c.alarms.includes(a))).map(a=>`<p class="eq-warning">设备级告警 · 未定位部件 · ${esc(a.alarmNo)} · ${esc(a.summary)}</p>`).join('')||''}
        <div class="eq-grid"><div><div class="eq-canvas">${schematic(this.drawing,items,current)}
          <div>结构示意 · 选择编号查看测点</div></div>
        <div class="eq-parts">${items.map((c,i)=>`<button type="button" class="eq-${c.status}" data-part="${i}" aria-pressed="${c===current}" title="${esc(c.name)} · ${labels[c.status]}"><b>${i+1}</b>${esc(c.name)}</button>`).join('')}</div></div>
        <div class="eq-detail"><div class="eq-controls">
          ${policy('bom')?'<button type="button" class="button" data-manage-structure="bom">部件 BOM</button>':''}
          ${current&&policy('measurement')?`<button type="button" class="button" data-manage-structure="measurement" data-component="${esc(current.code)}">查看本部件测点</button>`:''}
        </div>${details(current)}</div></div>
        <div class="eq-caption">${Object.keys(labels).map(badge).join('')}<small>告警优先显示，紫色为模拟，其他颜色表示测点质量，不代表设备已通过安全检查。</small></div>
        ${reference(this.dossier.planningReference)}</section>`;
      if(focus)this.querySelector(focus)?.focus({preventScroll:true});
    }
  }
  customElements.define('ehm-equipment-map',EquipmentMap);
  root.equipmentMapPanel=code=>/^CAT-[PS]\d{2}-\d+$/.test(code)?`<ehm-equipment-map data-code="${esc(code)}"></ehm-equipment-map>`:'';
  const prior=renderAssetTab;
  renderAssetTab=function(asset){
    return (state.assetTab==='prediction'?equipmentMapPanel(asset.code):'')+prior(asset);
  };
})(globalThis);
