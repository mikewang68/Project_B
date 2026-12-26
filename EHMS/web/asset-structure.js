// 资产/BOM/测点/数据质量扩展模块。保留原型主脚本，按可拆卸方式覆盖对应页面。
const STRUCTURE_PAGES = new Set(['bom', 'measurement', 'data-quality']);
state.structure = {
  loadedAssetCode: null,
  components: [],
  points: [],
  qualityPoints: [],
  summary: null,
  loading: false,
  error: ''
};

function isStructureView(){return ['bom','measurement'].includes(state.page);}
function allPointView(){return state.page==='measurement'&&!state.structure.assetCode;}
function canReadStructure(page){
  return !window.EhmCentralPolicy?.enabled(window.EhmAuth)||window.EhmCentralPolicy.page(window.EhmAuth,page);
}
function currentStructureAsset(){
  if(allPointView())return;
  if(!window.EhmAuth?.user||(!window.EhmCentralPolicy?.enabled(window.EhmAuth)&&!state.backendConnected))return;
  if(isStructureView()&&state.structure.assetCode)return EQUIPMENT.find(item=>item.code===state.structure.assetCode);
  return EQUIPMENT.find(item=>item.code===state.asset)||EQUIPMENT[0];
}

function pageContent(value){
  return Array.isArray(value) ? value : (value?.content || []);
}

function resetStructure(){
  const s=state.structure;
  s.controller?.abort();
  s.controller=null;
  Object.assign(s,{requestSeq:(s.requestSeq||0)+1,loadedAssetCode:null,components:[],points:[],qualityPoints:[],summary:null,loading:false,error:'',warning:''});
}
document.addEventListener('ehm-auth-change',resetStructure);

async function loadStructureData(showMessage=false){
  resetStructure();
  const asset=currentStructureAsset(),s=state.structure;
  const all=allPointView(),page=state.page;
  const ready=window.EhmAuth?.user&&(window.EhmCentralPolicy?.enabled(window.EhmAuth)||state.backendConnected);
  if(!ready||(!all&&!asset)){
    if(STRUCTURE_PAGES.has(state.page))renderPage();
    return;
  }
  if(isStructureView()&&!all){
    state.asset=s.assetCode=asset.code;
    if(new URLSearchParams(location.search).get('asset')!==asset.code)syncPageUrl(state.page,true);
  }
  s.loading=true;
  s.controller=new AbortController();
  const {signal}=s.controller;
  const seq=s.requestSeq;
  const valid=()=>seq===s.requestSeq&&page===state.page&&(all?allPointView():currentStructureAsset()?.code===asset.code);
  if(STRUCTURE_PAGES.has(state.page))renderPage();
  const code=encodeURIComponent(asset?.code||'');
  const prefix=all?'':'/assets/'+code;
  const devices=new Set(EQUIPMENT.map(d=>d.code));
  const quality=state.page==='data-quality'&&canReadStructure('data-quality');
  const bom=canReadStructure('bom')||canReadStructure('asset-tree'),points=canReadStructure('measurement');
  const read=async path=>{
    const rows=await apiList(path,{signal});
    if(all){
      if(new Set(rows.map(row=>row.code)).size!==rows.length)throw Error('目录变更，请刷新。');
      return rows.filter(row=>devices.has(row.assetCode));
    }
    if(rows.some(row=>row.assetCode!==asset.code))throw Error('设备编码不一致，请重新读取。');
    return rows;
  };
  const [parts,config,samples,summary]=await Promise.allSettled([
    bom?read(prefix+'/components'):[],
    points?read(prefix+'/measurement-points'):[],
    quality?read('/data-quality/points?assetCode='+code):[],
    quality?apiRequest('/data-quality/summary?assetCode='+code):null
  ]);
  if(!valid())return;
  s.loading=false;
  s.loadedAssetCode=all?'':asset.code;
  s.components=parts.value||[];
  s.points=config.value||[];
  s.qualityPoints=samples.value||[];
  s.summary=summary.value||null;
  s.hasParts=bom&&parts.status==='fulfilled';
  s.hasPoints=points&&config.status==='fulfilled';
  const failed=state.page==='bom'?!s.hasParts:state.page==='measurement'?!s.hasPoints:
    [samples,summary].some(r=>r.status==='rejected');
  if(failed)s.error='当前数据未能读取，请检查权限或重新加载。';
  else if(!s.hasParts||!s.hasPoints)s.warning=(!s.hasParts?'部件清单':'测点配置')+'未读取，关联信息暂不可用。';
  if(STRUCTURE_PAGES.has(state.page))renderPage();
  if(showMessage)toast(s.error||s.warning||(all?'测点总表':asset.name)+' 已刷新。');
}

function structureOptions(list,asset){
  return list.map(item=>`<option value="${esc(item.code)}" ${item.code===asset?.code?'selected':''}>${esc(item.name)} · ${esc(item.code)}</option>`).join('');
}
function structureAssetSelector(){
  const asset=currentStructureAsset();
  const ready=window.EhmAuth?.user&&(window.EhmCentralPolicy?.enabled(window.EhmAuth)||state.backendConnected);
  const list=ready?EQUIPMENT:[];
  return `<select class="control" id="structureAssetSelect" aria-label="选择设备" ${!list.length?'disabled':''}>
    ${asset?'':'<option value="">请选择设备</option>'}${structureOptions(list,asset)}</select>`;
}

function structureLoadState(){
  const s=state.structure,asset=currentStructureAsset();
  if(!asset&&isStructureView()){
    const msg=state.backendError?'设备目录读取失败':state.backendLoading||!state.backendConnected&&!EQUIPMENT.length?'正在读取设备目录…':
      s.assetCode?'未在当前范围找到该设备，请重新选择。':'当前范围暂无设备。';
    return `<section class="empty-state">${msg}${button('刷新目录','refreshBackend')}</section>`;
  }
  if(s.loading||isStructureView()&&s.loadedAssetCode!==asset.code)return '<section class="empty-state" role="status">正在读取部件与测点…</section>';
  if(s.error)return `<section class="empty-state" role="alert">${esc(s.error)}${button('重新加载','reloadStructure')}</section>`;
  return '';
}
function structureHeader(title,description,primaryAction,primaryLabel){
  const asset=currentStructureAsset(),s=state.structure;
  if(!isStructureView())return pageHead(title,description,structureAssetSelector()+button('刷新','reloadStructure')+button(primaryLabel,primaryAction,'primary'));
  const bom=state.page==='bom',other=bom?'measurement':'bom';
  const loaded=asset&&s.loadedAssetCode===asset.code&&!s.error;
  const create=loaded&&s.hasParts&&!window.EhmAuth.readOnly?button(primaryLabel,primaryAction,'primary'):'';
  const links=asset&&canReadStructure(other)?gotoButton(bom?'本机测点':'部件 BOM',other):'';
  const catalog=bom?'':'<button type="button" class="button" id="allPoints">全部设备测点</button>';
  const profile=asset&&canReadStructure('asset-profile')?gotoButton('设备档案','asset-profile'):'';
  return pageHead(title,description,catalog+profile+links+button('刷新','reloadStructure')+create)+`
    <div class="structure-tools">
      <input type="search" class="control" id="structureSearch" aria-label="查找设备" placeholder="输入设备名称或编码"/>
      ${structureAssetSelector()}<span id="structureCount">共 ${EQUIPMENT.length} 台</span>
      ${asset?`<strong>${esc(asset.name)} · ${esc(asset.code)}</strong>`:''}
    </div>${s.warning&&loaded?`<p class="notice-bar">${esc(s.warning)}</p>`:''}`;
}
function structureActions(item,point){
  if(window.EhmAuth.readOnly)return '仅查看';
  const action=(key,label,extra='')=>`<button class="table-action ${extra}" data-action="${key}" data-id="${esc(item.code)}">${label}</button>`;
  const kind=point?'Point':'Component';
  return (point&&item.enabled?action('simulatePoint','录入样本'):'')+
    (state.structure.hasParts?action('edit'+kind,'编辑'):'')+action('archive'+kind,'归档','danger-link');
}
function renderBomLive(){
  const header=structureHeader('部件 BOM','查看设备组成、安装位置和关联测点。选择测点数量可查看该部件的采集配置。','newComponent','新建部件');
  const pending=structureLoadState();
  if(pending)return '<div class="page">'+header+pending+'</div>';
  const {components,points,hasPoints}=state.structure;
  const grouped=new Map(components.map(c=>[c.code,[]]));
  for(const p of points)grouped.get(p.componentCode)?.push(p);
  const linked=points.filter(p=>grouped.has(p.componentCode)).length;
  const rows=components.map(c=>{
    const list=grouped.get(c.code);
    return `<tr data-component="${esc(c.code)}">
      <td><strong>${esc(c.name)}</strong><small>${esc(c.code)}</small></td>
      <td>${esc(c.category)}<small>${esc(c.parentCode||'设备根节点')}</small></td>
      <td>${hasPoints?`<button type="button" class="table-action" data-part-points="${esc(c.code)}">${list.length} 个测点 ›</button><small>${list.map(p=>esc(p.name)+'<span data-sim-value="'+esc(p.code)+'" data-unit="'+esc(p.unit)+'"></span>').join('、')}</small>`:'—'}</td>
      <td>${esc(c.position)}</td>
      <td>${tag(c.status,c.status==='在役'?'good':'maintenance')}<small>关键度：${esc(c.criticality)}</small></td>
      <td>${esc(c.manufacturer)} / ${esc(c.model)}<small>序列号：${esc(c.serialNumber||'—')}</small></td>
      <td>${structureActions(c,false)}</td></tr>`;
  }).join('');
  return `<div class="page">${header}
    <div class="grid cols-4 mb-12">${metric('部件总数',String(components.length),'项','当前设备')}${metric('A 类关键部件',String(components.filter(c=>c.criticality==='A类').length),'项','已确认关键度','risk')}${metric('关联测点',hasPoints?String(linked):'—','点','含待接入测点')}${metric('未关联测点',hasPoints?String(points.length-linked):'—','点','找不到所属部件','purple')}</div>
    <section class="panel structure-panel"><div class="panel-head"><h2>部件清单</h2></div>
    <div class="table-wrap"><table class="data-table"><thead><tr><th>部件 / 编码</th><th>分类 / 上级</th><th>关联测点</th><th>安装位置</th><th>状态 / 关键度</th><th>厂家 / 型号</th><th>操作</th></tr></thead>
    <tbody>${rows||'<tr><td colspan="7">该设备尚未建立部件。</td></tr>'}</tbody></table></div></section></div>`;
}

function structureUnmapped(p){
  const protocol=p.sourceProtocol?.trim(),address=p.sourceAddress?.trim();
  return !protocol||!address||['未映射','待确认'].includes(protocol)||address.startsWith('待确认');
}

const POINT_PAGE_SIZE=25;
function renderPointCatalog(){
  const s=state.structure;
  const head=pageHead('测点管理','汇总当前授权范围内所有设备的测点。点击设备名称进入单机管理，可新建或修改测点。',button('刷新总表','refreshBackend'));
  if(state.backendError||s.error)return head+'<p class="notice-bar" role="alert">'+esc(state.backendError||s.error)+'，请刷新总表。</p>';
  if(s.loading||s.loadedAssetCode!=='')return head+'<div class="empty-state" role="status">正在读取全场测点…</div>';
  const devices=new Map(EQUIPMENT.map(d=>[d.code,d]));
  const parts=new Map(s.components.map(c=>[c.code,c]));
  const types=new Map();
  for(const d of devices.values()){
    const type=d.type||'未分类';
    if(!types.has(type))types.set(type,{devices:0,points:0});
    types.get(type).devices++;
  }
  const key=(s.pointQuery||'').toLowerCase();
  const rows=[];
  for(const p of s.points){
    const d=devices.get(p.assetCode);
    if(!d)continue;
    const type=d.type||'未分类';
    types.get(type).points++;
    if(s.pointType&&s.pointType!==type)continue;
    const part=parts.get(p.componentCode);
    const name=part?.assetCode===d.code?part.name:'';
    if(key&&![d.name,d.code,type,p.code,p.name,p.componentCode,name,p.metric].some(v=>v?.toLowerCase().includes(key)))continue;
    rows.push({p,d,name});
  }
  const count=rows.length,pages=Math.max(1,Math.ceil(count/POINT_PAGE_SIZE));
  const page=s.pointPage=Math.min(s.pointPage||1,pages),offset=(page-1)*POINT_PAGE_SIZE;
  const body=rows.slice(offset,offset+POINT_PAGE_SIZE).map(({p,d,name})=>`<tr data-point="${esc(p.code)}">
    <td><button class="table-action" type="button" data-point-device="${esc(d.code)}">${esc(d.name)} ›</button><small>${esc(d.code)}</small></td>
    <td>${esc(name||'—')}<small>${esc(p.componentCode)}</small></td>
    <td><strong>${esc(p.name)}</strong><small>${esc(p.code)}</small><small data-sim-value="${esc(p.code)}" data-unit="${esc(p.unit)}"></small></td>
    <td>${esc(p.metric)} / ${esc(p.unit)}</td><td>${esc(p.sampleIntervalSeconds)} s</td>
    <td>${esc(p.sourceProtocol)}<small>${esc(p.sourceAddress)}</small></td>
    <td>${tag(p.enabled?'启用':structureUnmapped(p)?'待接入':'停用',p.enabled?'good':'offline')}</td>
    <td><button class="table-action" type="button" data-point-device="${esc(d.code)}" data-point-part="${esc(p.componentCode)}">部件测点</button></td>
    </tr>`).join('');
  const choices=Array.from(types,([type,n])=>`<option value="${esc(type)}" ${s.pointType===type?'selected':''}>${esc(type)}（${n.devices} 台 / ${n.points} 点）</option>`).join('');
  const matched=new Set(rows.map(r=>r.d.code)).size;
  const pager=`<div class="point-pager">
    <span>共 ${count} 条 · 每页 ${POINT_PAGE_SIZE} 条</span>
    <button type="button" class="button" data-point-pager="${page-1}" ${page<=1?'disabled':''}>上一页</button>
    <select class="control" aria-label="测点页码" id="pointPage">${Array.from({length:pages},(_,i)=>`<option value="${i+1}" ${page===i+1?'selected':''}>第 ${i+1} / ${pages} 页</option>`).join('')}</select>
    <button type="button" class="button" data-point-pager="${page+1}" ${page>=pages?'disabled':''}>下一页</button></div>`;
  return `<div class="page point-catalog">${head}<ehm-catalog-run></ehm-catalog-run>
    <div class="grid cols-4 mb-12">
    ${metric('全部测点',String(s.points.length),'点',devices.size+' 台设备 · 含待接入')}
    ${metric('已启用',String(s.points.filter(p=>p.enabled).length),'点','全部设备','good')}
    ${metric('筛选设备',String(matched),'台','当前结果中有测点的设备')}
    ${metric('筛选测点',String(count),'点','当前筛选下所有页合计','purple')}</div>
    ${s.warning?`<p class="notice-bar">${esc(s.warning)}</p>`:''}
    <div class="structure-tools">
    <select id="pointType" class="control" aria-label="设备类型"><option value="">全部设备类型</option>
    ${s.pointType&&!types.has(s.pointType)?'<option selected value="'+esc(s.pointType)+'">该类型不在当前目录</option>':''}${choices}</select>
    <select class="control" id="structureAssetSelect" aria-label="选择设备"><option value="">全部设备 · 选择单台管理</option>
    ${structureOptions(EQUIPMENT.filter(d=>!s.pointType||(d.type||'未分类')===s.pointType))}</select>
    <input class="control" type="search" aria-label="搜索测点" placeholder="设备、部件、测点名称或编码" id="pointQuery" value="${esc(s.pointQuery||'')}"/>
    <button class="button primary" id="applyPointQuery">查询</button><button class="button" id="clearPointQuery">重置</button></div>
    <section class="panel structure-panel"><div class="panel-head"><h2>测点总表 · ${esc(s.pointType||'全部类型')}</h2>${pager}</div>
    <div class="table-wrap"><table class="data-table"><thead><tr><th>设备 / 编码</th><th>所属部件</th><th>测点 / 编码</th><th>指标 / 单位</th><th>周期</th><th>协议 / 源地址</th><th>状态</th><th>操作</th></tr></thead>
    <tbody>${body||'<tr><td colspan="8">当前条件下没有测点，请调整筛选条件。</td></tr>'}</tbody></table></div></section></div>`;
}

function bindPointCatalog(){
  const all=$('#allPoints');
  if(all)all.onclick=()=>setPage('measurement');
  const type=$('#pointType'),query=$('#pointQuery');
  if(!type||!query)return;
  const update=(values)=>{
    Object.assign(state.structure,values);
    syncPageUrl('measurement',true);
    renderPage();
  };
  const filter=()=>update({pointType:type.value,pointQuery:query.value.trim(),pointPage:1});
  type.onchange=filter;
  query.onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)filter();};
  $('#applyPointQuery').onclick=filter;
  $('#clearPointQuery').onclick=()=>update({pointType:'',pointQuery:'',pointPage:1});
  $('#pointPage').onchange=e=>update({pointPage:Number(e.target.value)});
  document.querySelectorAll('[data-point-pager]').forEach(b=>b.onclick=e=>{
    e.stopPropagation();update({pointPage:Number(b.dataset.pointPager)});
  });
  document.querySelectorAll('[data-point-device]').forEach(b=>b.onclick=e=>{
    e.stopPropagation();
    setPage('measurement',{assetCode:b.dataset.pointDevice,componentCode:b.dataset.pointPart||''});
  });
}

function renderMeasurementLive(){
  if(allPointView())return renderPointCatalog();
  const header=structureHeader('测点管理','按设备和部件查看测点、量程及采集映射。待接入测点不参与健康评价。','newPoint','新建测点');
  const pending=structureLoadState();
  if(pending)return '<div class="page">'+header+pending+'</div>';
  const {components,points,componentCode}=state.structure;
  const names=new Map(components.map(c=>[c.code,c.name]));
  for(const p of points)if(!names.has(p.componentCode))names.set(p.componentCode,p.componentCode);
  if(componentCode&&!names.has(componentCode))names.set(componentCode,'部件未找到');
  const list=points.filter(p=>!componentCode||p.componentCode===componentCode);
  const filters=`<select class="control" id="structureComponent" aria-label="筛选部件"><option value="">全部部件（${points.length} 点）</option>
    ${Array.from(names,([code,name])=>`<option value="${esc(code)}" ${componentCode===code?'selected':''}>${esc(name)} · ${esc(code)}</option>`).join('')}</select>`;
  const rows=list.map(p=>`<tr data-point="${esc(p.code)}">
    <td><strong>${esc(p.name)}</strong><small>${esc(p.code)}</small><small data-sim-value="${esc(p.code)}" data-unit="${esc(p.unit)}"></small></td>
    <td>${esc(names.get(p.componentCode))}<small>${esc(p.componentCode)}</small></td>
    <td>${esc(p.metric)} / ${esc(p.unit)}</td><td>${esc(p.sourceProtocol)}<small>${esc(p.sourceAddress)}</small></td>
    <td>${esc(p.sampleIntervalSeconds)} s</td><td>${esc(p.lowerLimit??'—')} ～ ${esc(p.upperLimit??'—')}</td>
    <td>${tag(p.enabled?'启用':structureUnmapped(p)?'待接入':'停用',p.enabled?'good':'offline')}</td>
    <td>${structureActions(p,true)}</td></tr>`).join('');
  return `<div class="page">${header}
    <div class="grid cols-4 mb-12">${metric('整机测点',String(points.length),'点','含待接入测点')}${metric('启用测点',String(points.filter(p=>p.enabled).length),'点','整机参与质量评价','good')}${metric('待确认映射',String(points.filter(structureUnmapped).length),'点','整机协议或地址待核','warn')}${metric('当前显示',String(list.length),'点',componentCode?esc(names.get(componentCode)):'全部部件')}</div>
    <section class="panel structure-panel"><div class="panel-head"><h2>测点配置与接入映射</h2>${filters}</div>
    <div class="table-wrap"><table class="data-table"><thead><tr><th>测点 / 编码</th><th>所属部件</th><th>指标 / 单位</th><th>协议 / 源地址</th><th>采样周期</th><th>量程</th><th>状态</th><th>操作</th></tr></thead>
    <tbody>${rows||'<tr><td colspan="8">当前选择下没有测点。</td></tr>'}</tbody></table></div></section></div>`;
}

function qualityClass(status){
  return ({GOOD:'good',DELAYED:'warn',MISSING:'critical',OUT_OF_RANGE:'severe',INVALID:'limited',DISABLED:'offline'})[status]||'info';
}

function formatInstant(value){
  if(!value) return '—';
  const date=new Date(value);
  return Number.isNaN(date.getTime())?esc(value):date.toLocaleString('zh-CN',{hour12:false});
}

function renderDataQualityLive(){
  const pending=structureLoadState();
  if(pending) return `<div class="page">${structureHeader('数据质量','逐测点检查新鲜度、链路延迟、时间顺序和物理量程，并控制健康评估是否允许运行。','newPoint','新增测点')}${pending}</div>`;
  const s=state.structure.summary||{};
  const rows=state.structure.qualityPoints.map(item=>`<tr class="${item.qualityStatus==='MISSING'?'row-limited':''}">
    <td><strong>${esc(item.pointCode)}</strong><small>${esc(item.name)}</small></td><td>${esc(item.componentCode)}</td>
    <td>${esc(item.lastValue??'—')} ${esc(item.unit)}</td><td>${tag(item.qualityLabel||item.qualityStatus,qualityClass(item.qualityStatus),true)}</td>
    <td>${formatInstant(item.sourceTimestamp)}</td><td>${formatInstant(item.receivedAt)}</td>
    <td>${esc(item.message)}</td><td class="num">${esc(item.consecutiveFailures)}</td>
    <td><button class="table-action" data-action="simulatePoint" data-id="${esc(item.pointCode)}">录入样本</button></td>
  </tr>`).join('');
  return `<div class="page">${structureHeader('数据质量','逐测点检查新鲜度、链路延迟、时间顺序和物理量程，并控制健康评估是否允许运行。','newPoint','新增测点')}
    <div class="notice-bar ${s.healthAssessmentAllowed?'':'warning'}"><strong>${s.healthAssessmentAllowed?'允许健康评估':'健康评估受限'}</strong><span>${esc(s.assessmentMessage||'尚未形成质量结论')}</span>${tag(s.healthAssessmentAllowed?'门槛通过':'需处置',s.healthAssessmentAllowed?'good':'limited')}</div>
    <div class="grid cols-4 mb-12">${metric('可用率',String(s.availabilityPercent??0),'%',`${s.goodPoints??0} / ${s.enabledPoints??0} 正常`,s.healthAssessmentAllowed?'good':'risk')}${metric('断流',String(s.missingPoints??0),'点','超过新鲜度窗口','risk')}${metric('延迟',String(s.delayedPoints??0),'点','链路延迟超阈值','warn')}${metric('越界 / 无效',String((s.outOfRangePoints??0)+(s.invalidPoints??0)),'点','量程、时间或内容异常','purple')}</div>
    <section class="panel"><div class="panel-head"><h2>逐测点质量快照</h2><span class="mini-badge">采样后立即判定</span></div><div class="table-wrap"><table class="data-table"><thead><tr><th>测点</th><th>部件</th><th>最新值</th><th>质量</th><th>源时间</th><th>接收时间</th><th>判定说明</th><th>连续异常</th><th>操作</th></tr></thead><tbody>${rows||'<tr><td colspan="9">当前设备没有可评价测点。</td></tr>'}</tbody></table></div>${pager(String(state.structure.qualityPoints.length))}</section>
    <div class="grid cols-3 mt-12">${panel('判定顺序','<ol class="condition-list"><li>测点是否启用、值和时间戳是否完整。</li><li>源时间是否晚于接收时间。</li><li>是否超过5个采样周期或30秒新鲜度窗口。</li><li>链路延迟是否超过3个采样周期。</li><li>数值是否超出配置量程。</li></ol>')}${panel('健康评估门槛','<p class="muted no-margin">启用测点可用率需达到95%，且不能存在断流或无效数据；未通过时暂停评分或降低置信度。</p>')}${panel('数据落点','<p class="muted no-margin">原始时序写入openGemini，设备、BOM、测点配置和质量事件写入openGauss；质量事件可通过RocketMQ发布，页面接口保持不变。</p>')}</div>
  </div>`;
}

function openNewComponentLive(){
  const parents=state.structure.components;
  openModal('资产中心','新建BOM部件',`<div class="form-grid"><div class="field"><label>部件编码</label><input id="componentCode" placeholder="例如 GT01-BEARING-A"/></div><div class="field"><label>部件名称</label><input id="componentName" placeholder="例如 起升减速机高速轴轴承"/></div><div class="field"><label>上级部件</label><select id="componentParent"><option value="">设备根节点</option>${parents.map(x=>`<option value="${esc(x.code)}">${esc(x.code)} · ${esc(x.name)}</option>`).join('')}</select></div><div class="field"><label>分类</label><input id="componentCategory" value="机械部件"/></div><div class="field"><label>关键度</label><select id="componentCriticality"><option>A类</option><option selected>B类</option><option>C类</option></select></div><div class="field"><label>安装位置</label><input id="componentPosition" value="待确认"/></div><div class="field"><label>厂家</label><input id="componentManufacturer" value="待确认"/></div><div class="field"><label>型号</label><input id="componentModel" value="待确认"/></div></div>`,'保存部件',createComponentLive);
}

async function createComponentLive(){
  const asset=currentStructureAsset();
  const payload={code:$('#componentCode')?.value,name:$('#componentName')?.value,parentCode:$('#componentParent')?.value||null,category:$('#componentCategory')?.value,criticality:$('#componentCriticality')?.value,position:$('#componentPosition')?.value,manufacturer:$('#componentManufacturer')?.value,model:$('#componentModel')?.value,status:'在役'};
  try{await apiRequest(`/assets/${encodeURIComponent(asset.code)}/components`,{method:'POST',body:JSON.stringify(payload)});await loadStructureData();toast('部件已保存并进入BOM。');}catch(error){toast('部件保存失败：'+error.message);}
}

function openNewPointLive(){
  if(!state.structure.components.length){toast('请先为当前设备建立BOM部件。');return;}
  openModal('资产中心','新建测点配置',`<div class="form-grid"><div class="field"><label>测点编码</label><input id="pointCode" placeholder="例如 GT01-BEARING-TEMP"/></div><div class="field"><label>测点名称</label><input id="pointName" placeholder="例如 高速轴轴承温度"/></div><div class="field"><label>所属部件</label><select id="pointComponent">${state.structure.components.map(x=>`<option value="${esc(x.code)}" ${x.code===state.structure.componentCode?'selected':''}>${esc(x.code)} · ${esc(x.name)}</option>`).join('')}</select></div><div class="field"><label>指标</label><input id="pointMetric" value="温度"/></div><div class="field"><label>单位</label><input id="pointUnit" value="℃"/></div><div class="field"><label>协议</label><select id="pointProtocol"><option>未映射</option><option>OPC UA</option><option>Modbus TCP</option><option>Modbus RTU</option><option>MQTT</option></select></div><div class="field"><label>源地址</label><input id="pointAddress" value="待确认"/></div><div class="field"><label>采样周期（秒）</label><input id="pointInterval" type="number" value="5" min="1" max="86400"/></div><div class="field"><label>量程下限</label><input id="pointLower" type="number" step="0.1"/></div><div class="field"><label>量程上限</label><input id="pointUpper" type="number" step="0.1"/></div><div class="field full"><label><input type="checkbox" id="pointEnabled"/> 启用并参与数据质量评价（需先确认协议和源地址）</label></div></div>`,'保存测点',createPointLive);
}

function numericOrNull(selector){const value=$(selector)?.value;return value===''||value==null?null:Number(value);}

async function createPointLive(){
  const asset=currentStructureAsset();
  const payload={code:$('#pointCode')?.value,name:$('#pointName')?.value,componentCode:$('#pointComponent')?.value,metric:$('#pointMetric')?.value,unit:$('#pointUnit')?.value,sourceProtocol:$('#pointProtocol')?.value,sourceAddress:$('#pointAddress')?.value,sampleIntervalSeconds:numericOrNull('#pointInterval'),lowerLimit:numericOrNull('#pointLower'),upperLimit:numericOrNull('#pointUpper'),enabled:$('#pointEnabled').checked};
  if(payload.enabled&&structureUnmapped(payload)){toast('请先确认采集协议和源地址，或取消勾选启用。');return false;}
  try{await apiRequest(`/assets/${encodeURIComponent(asset.code)}/measurement-points`,{method:'POST',body:JSON.stringify(payload)});await loadStructureData();toast(payload.enabled?'测点已保存；等待首个样本后形成质量快照。':'测点已保存，未启用采集。');}catch(error){toast('测点保存失败：'+error.message);return false;}
}

function openSampleLive(pointCode){
  const point=state.structure.points.find(x=>x.code===pointCode);
  const quality=state.structure.qualityPoints.find(x=>x.pointCode===pointCode);
  if(!point){toast('未找到测点配置。');return;}
  openModal('数据质量','录入一条Demo样本',`<div class="notice-bar"><strong>${esc(point.code)}</strong><span>${esc(point.name)} · 允许量程 ${esc(point.lowerLimit??'—')}～${esc(point.upperLimit??'—')} ${esc(point.unit)}</span></div><div class="form-grid mt-12"><div class="field"><label>采样值</label><input id="sampleValue" type="number" step="0.01" value="${esc(quality?.lastValue??point.lowerLimit??0)}"/></div><div class="field"><label>源时间</label><input value="提交时的当前UTC时间" disabled/></div></div><div class="callout purple mt-12"><h3>判定规则</h3><p>提交后由后端检查时间顺序、新鲜度、传输延迟和量程，前端不自行决定质量状态。</p></div>`,'提交并判定',()=>submitSampleLive(pointCode));
}

async function submitSampleLive(pointCode){
  const payload={value:numericOrNull('#sampleValue'),sourceTimestamp:new Date().toISOString()};
  try{const result=await apiRequest(`/data-quality/points/${encodeURIComponent(pointCode)}/sample`,{method:'POST',body:JSON.stringify(payload)});await loadStructureData();toast(`${pointCode} 判定为“${result.qualityLabel}”：${result.message}`);}catch(error){toast('样本判定失败：'+error.message);}
}

function confirmArchiveLive(kind, code){
  const isPoint=kind==='point';
  openModal('资产配置',`归档${isPoint?'测点':'部件'} ${code}`,`<div class="risk-confirm"><strong>影响检查：</strong>${isPoint?'归档后该测点不再参与质量和健康评估，历史快照仍保留。':'存在活动测点的部件会被后端拒绝归档，请先迁移或归档关联测点。'}</div>`,'确认归档',async()=>{
    try{await apiRequest(`/${isPoint?'measurement-points':'components'}/${encodeURIComponent(code)}`,{method:'DELETE'});await loadStructureData();toast(`${code} 已归档。`);}catch(error){toast('归档失败：'+error.message);}
  });
}

const baseRenderAssetsV4=renderAssets;
renderAssets=function(){
  if(state.page==='bom') return renderBomLive();
  if(state.page==='measurement') return renderMeasurementLive();
  return baseRenderAssetsV4();
};

const baseRenderEdgeV4=renderEdge;
renderEdge=function(){
  if(state.page==='data-quality') return renderDataQualityLive();
  return baseRenderEdgeV4();
};

const baseSetPageV4=setPage;
setPage=function(page,options){
  baseSetPageV4(page,options);
  if(STRUCTURE_PAGES.has(page)) loadStructureData();
};

const baseHandleActionV4=handleAction;
handleAction=function(event){
  const button=event.currentTarget;
  const action=button.dataset.action;
  if(action==='reloadStructure') return loadStructureData(true);
  if(action==='newComponent') return openNewComponentLive();
  if(action==='newPoint') return openNewPointLive();
  if(action==='simulatePoint') return openSampleLive(button.dataset.id);
  if(action==='archiveComponent') return confirmArchiveLive('component',button.dataset.id);
  if(action==='archivePoint') return confirmArchiveLive('point',button.dataset.id);
  return baseHandleActionV4(event);
};

const baseBindPageEventsV4=bindPageEvents;
bindPageEvents=function(){
  baseBindPageEventsV4();
  if(state.page==='measurement')bindPointCatalog();
  const selector=$('#structureAssetSelect'),search=$('#structureSearch'),part=$('#structureComponent');
  if(selector)selector.onchange=()=>{
    if(!selector.value)return;
    if(allPointView())return setPage('measurement',{assetCode:selector.value});
    state.asset=selector.value;
    state.structure.componentCode='';
    if(isStructureView())state.structure.assetCode=selector.value;
    loadStructureData();
  };
  if(search&&selector&&!selector.disabled){
    search.oninput=()=>{
      const q=search.value.trim().toLowerCase();
      const list=EQUIPMENT.filter(e=>(e.name+' '+e.code).toLowerCase().includes(q));
      selector.innerHTML=structureOptions(list,currentStructureAsset());
      if(!list.some(item=>item.code===state.asset)){
        selector.insertBefore(new Option(list.length?'请选择匹配设备':'未找到设备','',true,true),selector.firstChild);
      }
      $('#structureCount').textContent='共 '+list.length+' 台';
    };
    search.onkeydown=e=>{
      if(e.key==='Enter'&&!e.isComposing&&selector.querySelectorAll('option:not([value=""])').length===1){
        selector.selectedIndex=selector.options.length-1;
        selector.onchange();
      }
    };
  }
  if(part)part.onchange=()=>{
    state.structure.componentCode=part.value;
    syncPageUrl(state.page,true);
    renderPage();
  };
  document.querySelectorAll('[data-part-points]').forEach(b=>b.onclick=e=>{
    e.stopPropagation();
    if(canReadStructure('measurement'))setPage('measurement',{componentCode:b.dataset.partPoints});
  });
};
