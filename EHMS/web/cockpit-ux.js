/* Cockpit drilldowns over existing authorized business queries. No separate data source. */
(function(root){
  const metrics={
    registered:{label:'登记设备',field:'totalDevices',unit:'台',page:'fleet',hint:'当前授权范围内未归档的设备。点击查看设备台账。'},
    online:{label:'在线设备',field:'onlineDevices',unit:'台',page:'fleet',hint:'按设备状态快照统计，排除离线、停机和已归档。不等同于现场采集心跳。'},
    healthy:{label:'健康设备',field:'healthyDevices',unit:'台',page:'fleet',hint:'登记健康分达到80分的设备。不等同于当前规则评估或寿命预测。'},
    risk:{label:'高风险设备',field:'highRiskDevices',unit:'台',page:'fleet',hint:'风险快照标记为严重或高危（severe / critical）的设备，不以健康分反推风险。'},
    alarms:{label:'活动告警',field:'openAlarms',unit:'项',page:'alarm-center',hint:'排除已关闭、已抑制和无效告警。点击查看当前仍在处置范围内的告警。'},
    orders:{label:'活动工单',field:'activeWorkOrders',unit:'单',page:'workorders',hint:'排除已关闭和已取消工单；待审批、待执行等状态分别显示。'},
    quality:{label:'数据质量',field:'dataQuality',unit:'%',page:'data-quality',hint:'有登记质量值的设备快照取平均。点击按设备查看快照及测点质量；不等同于全场测点的加权可用率。'}
  };
  const filters={...metrics,area:{page:'fleet'},healthBand:{page:'fleet'}};
  const healthBand=d=>d.health==null?'未登记评分':d.health>=80?'健康 80–100':d.health>=60?'关注 60–79':'异常 0–59';
  function matches(filter,row){
    switch(filter?.kind){
      case 'online':return !['离线','停机','已归档'].includes(row.condition);
      case 'healthy':return row.health!=null&&row.health>=80;
      case 'risk':return ['severe','critical'].includes(row.riskClass);
      case 'alarms':return !['CLOSED','SUPPRESSED','INVALID','已关闭','已抑制','无效告警'].includes(row.status);
      case 'orders':return !['CLOSED','CANCELLED','已关闭','已取消'].includes(row.status);
      case 'area':return (row.area??'未分类')===filter.value;
      case 'healthBand':return healthBand(row)===filter.value;
      default:return true;
    }
  }
  function pagination(rows,requested=1,size=10){
    const count=rows.length,pages=Math.max(1,Math.ceil(count/size));
    const page=Math.min(pages,Math.max(1,Math.trunc(Number(requested)||1)));
    return {page,pages,count,rows:rows.slice((page-1)*size,page*size)};
  }
  const newestFirst=rows=>Array.from(rows||[]).sort((a,b)=>String(b.date).localeCompare(String(a.date)));
  const qualityOrder=rows=>[...rows].sort((a,b)=>(a.quality==null?Infinity:a.quality)-(b.quality==null?Infinity:b.quality)||String(a.code).localeCompare(String(b.code)));
  const sm=(a)=>typeof a==='number'&&Number.isFinite(a)?a:'—';
  const time=value=>{const d=new Date(value);return value&&Number.isFinite(d.getTime())?d.toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false}):'—';};
  const api={metrics,filters,matches,healthBand,pagination,newestFirst,qualityOrder};
  if(typeof module==='object'&&module.exports){module.exports=api;return;}
  const can=page=>!root.EhmCentralPolicy.enabled(root.EhmAuth)||root.EhmCentralPolicy.page(root.EhmAuth,page);
  const by=(key)=>filters[key];
  function allowed(key){const target=Object.hasOwn(filters,key)?by(key):null;return !!target&&can(target.page)&&(key!=='quality'||['fleet','asset-tree','asset-profile'].some(can));}
  const filter=page=>state.cockpitFilter?.page===page?state.cockpitFilter:null;
  const drill=(key,value)=>{if(allowed(key))setPage(by(key).page,{cockpitFilter:{kind:key,page:by(key).page,value}});};
  const accessHint='当前账号未获该明细的查看权限';
  function cards(summary){
    const notes={registered:'未归档台账',online:summary.onlineRate==null?'状态快照':'在线占比 '+sm(summary.onlineRate)+'%',healthy:'登记评分 ≥ 80',risk:'严重或高危风险',alarms:'严重告警 '+sm(summary.criticalOpenAlarms),orders:'待审批 / 待执行 '+sm(summary.pendingWorkOrders),quality:'设备质量快照均值'};
    return '<div class="cockpit-metrics">'+Object.entries(metrics).map(([key,m])=>{
      const enabled=allowed(key),hint=esc(m.hint+(enabled?'':' '+accessHint+'。'));
      return `<article class="panel cockpit-metric cockpit-${key}">
        <button type="button" class="cockpit-metric-link" data-cockpit-drill="${key}" aria-label="${m.label}，${sm(summary[m.field])}${m.unit}，${enabled?'查看明细':accessHint}" ${enabled?'':'disabled'}>
          <span class="cockpit-metric-label">${m.label}</span><strong>${sm(summary[m.field])}<small>${m.unit}</small></strong>
          <span class="cockpit-foot">${notes[key]}</span><span class="cockpit-link-label">${enabled?'查看明细 <span aria-hidden="true">›</span>':'明细未授权'}</span>
        </button>
        <div class="cockpit-help"><button type="button" data-cockpit-help aria-label="${m.label}说明" aria-describedby="cockpit-help-${key}" aria-controls="cockpit-help-${key}" aria-expanded="false">?</button>
          <span id="cockpit-help-${key}" role="tooltip">${hint}</span></div></article>`;
    }).join('')+'</div>';
  }
  function distributions(values,kind){
    const entries=Object.entries(values||{}),total=entries.reduce((sum,[,n])=>sum+(Number(n)||0),0);
    return '<div class="cockpit-distribution">'+(entries.map(([label,value])=>{
      const n=Number(value)||0,bar=`<span class="cockpit-bar" aria-hidden="true"><i style="width:${total?Math.max(0,Math.min(100,100*n/total)):0}%"></i></span><b>${n}</b>`;
      return allowed(kind)?`<button type="button" class="cockpit-distribution-row" data-cockpit-drill="${kind}" data-value="${esc(label)}"><span>${esc(label)}</span>${bar}</button>`:
        `<div class="cockpit-distribution-row"><span>${esc(label)}</span>${bar}</div>`;
    }).join('')||'<p class="muted">当前范围没有可统计记录。</p>')+'</div>';
  }
  function pageControls(p,key,unit){
    return `<nav class="cockpit-pagination" aria-label="${key==='daily'?'每日业务事件':'设备质量'}分页"><span aria-live="polite">共 ${p.count} ${unit} · 第 ${p.page} / ${p.pages} 页 · 每页 10 ${unit}</span>
      <div><button type="button" class="button" data-cockpit-page="${key}" data-step="-1" ${p.page===1?'disabled':''}>上一页</button>
      <button type="button" class="button" data-cockpit-page="${key}" data-step="1" ${p.page===p.pages?'disabled':''}>下一页</button></div></nav>`;
  }
  function daily(overview){
    const p=pagination(newestFirst(overview.dailyEvents),state.cockpitDailyPage);state.cockpitDailyPage=p.page;
    return `<div class="table-wrap"><table class="data-table cockpit-events"><thead><tr><th scope="col" aria-sort="descending">日期（北京时间）↓</th><th scope="col">新告警</th><th scope="col">新工单</th><th scope="col">关闭工单</th></tr></thead><tbody>
      ${p.rows.map(d=>`<tr><td>${esc(d.date)}</td><td>${sm(d.alarmsCreated)}</td><td>${sm(d.workOrdersCreated)}</td><td>${sm(d.workOrdersClosed)}</td></tr>`).join('')||'<tr><td colspan="4">当前统计窗口内暂无每日事件记录。</td></tr>'}
      </tbody></table></div>${pageControls(p,'daily','天')}<p class="muted">按业务记录时间统计；0 表示当天没有该类记录。趋势图仍按时间正序展示。</p>`;
  }
  function dashboard(summary,overview){
    const heading=pageHead('综合驾驶舱','查看当前授权范围的运行概况。选择任一指标可下钻到对应业务明细。',button('刷新数据','refreshBackend')+(root.EhmMobileEntry?.qrButton()||''));
    const siteMap='<ehm-cockpit-site-map></ehm-cockpit-site-map>';
    if(!summary||!overview)return `<div class="page dashboard-page">${heading}${siteMap}<section class="panel"><div class="panel-body">暂无可用汇总，请刷新重试。</div></section></div>`;
    return `<div class="page dashboard-page cockpit-page">${heading}
      <div class="notice-bar cockpit-scope"><strong>当前授权范围</strong><span>统计时间：${time(summary.updatedAt)}（北京时间）</span></div>
      ${cards(summary)}
      ${siteMap}
      <div class="grid cockpit-two-col">${panel('登记健康分分布',distributions(overview.healthDistribution,'healthBand'))}
      ${panel('业务作业区分布',distributions(overview.areaDistribution,'area'))}</div>
      ${panel('每日业务事件',daily(overview),'<span class="mini-badge">最新日期在前</span>')}
      ${panel('每日告警与工单变化',overview.dailyEvents?.length?eventChart({...overview,dailyEvents:newestFirst(overview.dailyEvents).reverse()}):'<p class="muted">暂无趋势记录。</p>')}
      </div>`;
  }
  function filterNotice(page){
    const f=filter(page);if(!f)return '';
    const label=metrics[f.kind]?.label||(f.kind==='area'?'作业区：':'登记健康分：')+(f.value||'');
    return `<div class="notice-bar cockpit-filter"><div><strong>驾驶舱筛选 · ${esc(label)}</strong><span>按当前授权范围读取；明细和汇总的读取时刻可能不同。${f.kind==='online'?' 明细依据台账返回的状态，未单独核验采集心跳。':''}</span></div><button type="button" class="button" data-cockpit-clear>查看全部</button></div>`;
  }
  function qualityOverview(){
    if(filter('data-quality')?.kind!=='quality')return '';
    const p=pagination(qualityOrder(EQUIPMENT),state.cockpitQualityPage);state.cockpitQualityPage=p.page;
    return panel('设备质量快照',`<p class="muted">按已登记质量从低到高排列；未登记不等于 0%。选择设备可查看其测点明细。</p>
      <div class="table-wrap"><table class="data-table"><thead><tr><th>设备</th><th>作业区</th><th>登记质量</th><th>操作</th></tr></thead><tbody>
      ${p.rows.map(d=>`<tr><td><strong>${esc(d.code)}</strong><small>${esc(d.name)}</small></td><td>${esc(d.area||'—')}</td><td>${d.quality==null?'未登记':sm(d.quality)+'%'}</td><td><button type="button" class="table-action" data-cockpit-point="${esc(d.code)}">查看测点质量</button></td></tr>`).join('')||'<tr><td colspan="4">当前授权范围暂无设备。</td></tr>'}
      </tbody></table></div>${pageControls(p,'quality','台')}`);
  }
  let help=null;
  function closeHelp(){if(help){help.setAttribute('aria-expanded','false');help.closest('.cockpit-help')?.classList.remove('help-open');help=null;}}
  document.addEventListener('click',e=>{
    const b=e.target.closest('button');
    if(!b||!b.hasAttribute('data-cockpit-help'))closeHelp();
    if(!b||b.disabled)return;
    if(b.hasAttribute('data-cockpit-help')){
      const open=help!==b,box=b.closest('.cockpit-help');closeHelp();box?.classList.toggle('help-dismissed',!open);
      if(open){help=b;b.setAttribute('aria-expanded','true');box?.classList.add('help-open');}return;
    }
    if(b.dataset.cockpitDrill&&state.page==='dashboard')return drill(b.dataset.cockpitDrill,b.dataset.value);
    if(b.hasAttribute('data-cockpit-clear')){state.cockpitFilter=null;renderPage(true);return;}
    const part=b.dataset.cockpitPage;
    if(part==='daily'&&state.page==='dashboard'||part==='quality'&&state.page==='data-quality'){
      const key=part==='daily'?'cockpitDailyPage':'cockpitQualityPage',delta=Number(b.dataset.step);
      state[key]=(state[key]||1)+delta;
      const content=document.getElementById('content'),scroll=content.scrollTop;renderPage(true);content.scrollTop=scroll;
      const next=document.querySelector(`[data-cockpit-page="${part}"][data-step="${delta}"]:not(:disabled)`)||document.querySelector(`[data-cockpit-page="${part}"]:not(:disabled)`);
      next?.focus({preventScroll:true});return;
    }
    if(b.dataset.cockpitPoint&&state.page==='data-quality'&&allowed('quality')&&EQUIPMENT.some(d=>d.code===b.dataset.cockpitPoint)){
      state.asset=state.visual.assetCode=b.dataset.cockpitPoint;
      const asset=state.asset;
      void loadVisualPoints().then(()=>{if(state.page==='data-quality'&&state.visual.assetCode===asset)document.getElementById('scopedQualityAsset')?.focus();});
    }
  });
  document.addEventListener('keydown',e=>{
    if(e.key!=='Escape')return;
    const box=help?.closest('.cockpit-help')||e.target.closest?.('.cockpit-help')||document.querySelector('.cockpit-help:hover');
    if(box){closeHelp();box.classList.add('help-dismissed');}
  });
  function releaseDismissal(e){
    const box=e.target.closest?.('.cockpit-help');
    if(box&&!box.contains(e.relatedTarget))box.classList.remove('help-dismissed');
  }
  document.addEventListener('pointerout',releaseDismissal);
  document.addEventListener('focusout',releaseDismissal);
  root.EhmCockpit={...api,allowed,dashboard,filter,filterNotice,qualityOverview};
})(typeof window==='object'?window:globalThis);
