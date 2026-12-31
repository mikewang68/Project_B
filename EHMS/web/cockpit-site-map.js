(function(root){
  "use strict";
  const states={RISK:"异常 / 高风险",WATCH:"关注",GOOD:"健康",UNKNOWN:"待核实"};
  const key=row=>JSON.stringify([row.regionId,row.code]);
  const inside=([a,b,c,d],x,y)=>Number.isFinite(x)&&Number.isFinite(y)&&a<=x&&x<=c&&b<=y&&y<=d;
  const scenePosition=(scene,row)=>row.position&&scene&&row.position.sceneId===scene.id
    &&inside(scene.bounds,row.position.cadX,row.position.cadY)?row.position:null;
  function status(row,now,unavailable){
    if(unavailable)return "UNKNOWN";
    if(row.severeAlarms>0)return "RISK";
    if(Date.parse(row.validUntil)>now&&Object.hasOwn(states,row.band))return row.band;
    return row.alarms>0?"WATCH":"UNKNOWN";
  }
  const projection=(box)=>({width:box[2]-box[0],height:box[3]-box[1],at:(x,y)=>[x-box[0],box[3]-y]});
  async function loadFeed(request,signal){
    const records=new Map();
    let n=1,total=null,placementStatus=null,readAt=null;
    for(let i=0;i<n;i++){
      const value=await request("/dashboard/site-health?page="+i+"&size=200",{signal,cache:"no-store",timeoutMs:12000});
      const p=value?.devices;
      if(!p||p.page!==i||!Number.isSafeInteger(p.totalPages)||p.totalPages<0||!Number.isSafeInteger(p.totalElements)
        ||p.totalElements<0||!Array.isArray(p.content)||(total!==null&&(total!==p.totalElements||n!==p.totalPages
        ||placementStatus!==value.placementStatus)))throw Error("数据范围有变化，请重新读取");
      total=p.totalElements;n=p.totalPages;placementStatus=value.placementStatus;readAt??=value.readAt;
      for(const row of p.content){
        if(!row||typeof row.code!=="string"||!row.code||typeof row.regionId!=="string"||!row.regionId||records.has(key(row)))
          throw Error("设备清单不完整或存在重复标识");
        records.set(key(row),row);
      }
    }
    if(records.size!==total||!Number.isFinite(Date.parse(readAt)))throw Error("设备清单或读取时间不完整");
    return {rows:[...records.values()],placementStatus,readAt};
  }
  if(typeof module!=="undefined"){module.exports={key,status,scenePosition,projection,loadFeed};return;}
  const e=value=>esc(String(value??""));
  const date=value=>value&&Number.isFinite(Date.parse(value))?new Date(value).toLocaleString("zh-CN",{hour12:false}):"—";
  const S={identity:null,feed:null,scene:null,sceneError:false,layoutDone:false,layoutRequest:null,error:"",request:null,selected:"",region:"",filter:"",search:"",view:0,offset:0,at:0};
  const board=()=>document.querySelector("ehm-cockpit-site-map");
  const auth=()=>root.EhmAuth;
  const authKey=()=>JSON.stringify([auth()?.user,auth()?.projectId,auth()?.authorizationVersion,auth()?.dataScope,auth()?.menuOperations]);
  const authed=()=>Boolean(auth()?.user||auth()?.enabled===false);
  function clear(){
    S.request?.abort();S.layoutRequest?.abort();
    Object.assign(S,{identity:null,feed:null,scene:null,sceneError:false,layoutDone:false,layoutRequest:null,error:"",request:null,selected:"",region:"",filter:"",search:"",view:0,offset:0,at:0});
  }
  async function readGeometry(force=false){
    if(S.layoutRequest||(!force&&S.layoutDone))return;
    const id=S.identity, req=new AbortController();S.layoutRequest=req;
    try{
      const scene=await apiRequest("/dashboard/site-health/layout",{signal:req.signal,cache:"no-store",timeoutMs:12000});
      if(S.layoutRequest===req&&id===authKey()){S.scene=scene;S.sceneError=false;S.layoutDone=true;}
    }catch{
      if(S.layoutRequest===req&&id===authKey()){S.scene=null;S.sceneError=true;S.layoutDone=true;}
    }finally{if(S.layoutRequest===req){S.layoutRequest=null;board()?.paint();}}
  }
  async function refresh(force=false){
    if(!board()||document.hidden||!authed())return;
    const id=authKey();
    if(S.identity!==id){clear();S.identity=id;}
    void readGeometry(force);
    if(S.request||(!force&&S.at&&Date.now()-S.at<29000))return;
    const req=new AbortController();S.request=req;board()?.paint();
    try{
      const data=await loadFeed(apiRequest,req.signal);
      if(S.request!==req||id!==authKey())return;
      S.feed=data;S.at=Date.now();S.error="";
    }catch(err){
      if(S.request!==req||id!==authKey())return;
      if(err.status===401||err.status===403){S.feed=null;S.selected="";}
      S.error=err.message||"无法读取健康状态";
    }finally{if(S.request===req){S.request=null;board()?.paint();}}
  }
  const badge=band=>'<span class="yard-status" data-band="'+band+'">'+e(states[band])+'</span>';
  function drawing(scene,box,grouped,selected){
    const {width,height,at}=projection(box);
    const pt=(x,y)=>at(x,y).map(n=>+n.toFixed(3)).join(",");
    const rect=([a,b,c,d],cls)=>{const [x,y]=at(a,d);return '<rect class="'+cls+'" x="'+x+'" y="'+y+'" width="'+(c-a)+'" height="'+(d-b)+'"/>';};
    const line=(points,cls)=>'<polyline class="'+cls+'" points="'+points.map(p=>pt(...p)).join(" ")+'"/>';
    const label=(name,x,y,cls,size)=>{const [sx,sy]=at(x,y);return '<text class="'+cls+'" x="'+sx+'" y="'+sy+'" font-size="'+size+'">'+e(name)+'</text>';};
    const ends=scene.tracks.flatMap(([a,b,y1,y2])=>[line([[a,y1],[b,y1]],"yard-rail"),line([[a,y2],[b,y2]],"yard-rail")]);
    const bay=scene.bayBoundsX.map(([a,b],i)=>rect([a,scene.bayBoundsY[0],b,scene.bayBoundsY[1]],"yard-bay")
      +label(String(i+1),(a+b)/2,1698,"yard-bay-label",8));
    const zones=scene.zones.map(([name,z,kind])=>rect(z,"yard-zone-"+kind)+label(name,(z[0]+z[2])/2,(z[1]+z[3])/2,"yard-zone-label",11));
    const conduit=scene.conveyor?line([[scene.conveyor[0],scene.conveyor[2]],[scene.conveyor[1],scene.conveyor[2]]],"yard-conveyor"):"";
    const inView=points=>{
      let x1=Infinity,y1=Infinity,x2=-Infinity,y2=-Infinity;
      for(const [x,y] of points){x1=Math.min(x1,x);y1=Math.min(y1,y);x2=Math.max(x2,x);y2=Math.max(y2,y);}
      return x2>=box[0]&&x1<=box[2]&&y2>=box[1]&&y1<=box[3];
    };
    const cad=["outline","road","rail","equipment"].map(k=>{
      const d=(scene.cadPaths?.[k]||[]).filter(inView).map(points=>"M"+points.map(p=>pt(...p)).join("L")).join("");
      return d?'<path class="yard-cad-'+k+'" d="'+d+'"/>':"";
    }).join("")+(scene.cadLabels||[]).filter(([name,x,y])=>inside(box,x,y)
      &&(width<1000||!/^(货[1-4]|粉煤灰筒仓|地磅)$/.test(name)))
      .map(([name,x,y])=>label(name,x,y,"yard-cad-label",width>800?13:8)).join("");
    const hasDot=(x,y)=>grouped.some(m=>m.x===x&&m.y===y);
    const anchors=scene.anchors.filter(([,x,y])=>!hasDot(x,y)).map(([id,x,y])=>{
      const [ax,ay]=at(x,y);
      return '<g class="yard-reference" role="button" tabindex="0" aria-label="'+e(id+" · 布置参考点")+'" data-yard-anchor="'+e(id)
        +'" transform="translate('+ax+','+ay+')"><title>'+e(id+" · 仅底图参考，未与设备绑定")+'</title>'
        +'<rect x="-9" y="-13" width="18" height="26" rx="2"/><text text-anchor="middle" x="0" y="26" font-size="10">'+e(id)+'</text></g>';
    });
    const dots=grouped.map((m,i)=>{
      const [x,y]=at(m.x,m.y),r=width>800?10:7;
      const title=m.rows.length===1?m.rows[0].name+" · "+states[m.band]:"同位置 "+m.rows.length+" 台设备";
      return '<g class="yard-pin" tabindex="0" role="button" aria-label="'+e(title)+'" data-band="'+m.band
        +'" data-yard-dot="'+i+'" aria-pressed="'+(m.id===selected)+'" transform="translate('+x+','+y+')"><title>'+e(title)
        +'</title><circle class="yard-pin-hit" r="'+(r+6)+'"/><circle class="yard-pin-dot" r="'+r+'"/>'
        +(m.rows.length>1?'<text text-anchor="middle" dy=".35em" font-size="'+(r+1)+'">'+m.rows.length+'</text>':"")+'</g>';
    });
    return '<svg class="yard-canvas" viewBox="0 0 '+width+" "+height+'" aria-label="'+e(scene.name)+'">'
        +'<defs><pattern id="yard-grid" width="40" height="40" patternUnits="userSpaceOnUse"><path d="M 40 0 L 0 0 0 40" fill="none" stroke="#dbe5e8"/></pattern></defs>'
        +'<rect width="100%" height="100%" fill="#edf3f2"/><rect width="100%" height="100%" fill="url(#yard-grid)"/>'
        +rect(scene.bounds,"yard-boundary")+scene.green.map(b=>rect(b,"yard-green")).join("")
        +scene.roads.map(r=>line(r,"yard-road")+line(r,"yard-road-center")).join("")+zones.join("")+bay.join("")
        +ends.join("")+conduit+cad
        +scene.labels.map(([name,x,y])=>label(name,x,y,"yard-line-label",15)).join("")+anchors.join("")+dots.join("")+"</svg>";
  }
  class CockpitSiteMap extends HTMLElement{
    connectedCallback(){
      if(this.ready)return;
      this.ready=true;
      if(S.identity&&S.identity!==authKey())clear();
      this.innerHTML='<section class="yard-health-map panel" aria-label="站场设备健康分布"><header class="yard-head"><div>'
      +'<h2>全场设备健康分布</h2>'
      +'</div><button class="button" type="button" data-yard="refresh">刷新健康状态</button></header>'
      +'<div class="yard-tools"><div class="yard-views" data-out="views"></div><label>授权区域 <select class="control" data-yard="region"></select></label>'
      +'<label>设备 <input class="control" data-yard="search" type="search" placeholder="搜名称或编码"></label>'
      +'<label>状态 <select class="control" data-yard="filter"><option value="">全部</option>'
      +Object.entries(states).map(([k,v])=>'<option value="'+k+'">'+v+'</option>').join("")+'</select></label></div>'
      +'<div class="yard-meta" data-out="meta"></div><div class="yard-split"><div class="yard-frame" data-out="map"></div>'
      +'<aside class="yard-info" data-out="detail" aria-label="点位与设备状态"></aside></div><div class="yard-pending" data-out="pending"></div></section>';
      const region=this.querySelector('[data-yard="region"]'),filter=this.querySelector('[data-yard="filter"]'),search=this.querySelector('[data-yard="search"]');
      filter.value=S.filter;search.value=S.search;
      region.onchange=()=>{S.region=region.value;S.offset=0;S.selected="";this.clearHover();this.paint();};
      filter.onchange=()=>{S.filter=filter.value;S.offset=0;this.clearHover();this.paint();};
      search.oninput=()=>{S.search=search.value;S.offset=0;this.clearHover();this.paint();};
      this.addEventListener("click",ev=>this.activate(ev));
      this.addEventListener("keydown",ev=>{if(["Enter"," "].includes(ev.key)&&ev.target.matches("g[data-yard-dot],g[data-yard-anchor]")){ev.preventDefault();this.activate(ev);}});
      for(const name of ["pointerover","focusin"])this.addEventListener(name,ev=>{
        const item=ev.target.closest("[data-yard-dot],[data-yard-anchor],[data-device-key]");
        if(item){this.hover=item.dataset.deviceKey||this.targetKey(item);this.detail();}
      });
      for(const name of ["pointerout","focusout"])this.addEventListener(name,ev=>{
        const item=ev.target.closest("[data-yard-dot],[data-yard-anchor],[data-device-key]");
        if(item&&!item.contains(ev.relatedTarget)){this.clearHover();this.detail();}
      });
      this.paint();void refresh();
    }
    clearHover(){this.hover="";}
    targetKey(el){return el.dataset.yardAnchor?"anchor:"+el.dataset.yardAnchor:(this.grouped?.[Number(el.dataset.yardDot)]?.id||"");}
    activate(ev){
      const el=ev.target.closest("button[data-yard],[data-yard-dot],[data-yard-anchor]");if(!el)return;
      ev.stopPropagation();
      if(el.dataset.yard==="refresh")return void refresh(true);
      if(el.dataset.yard==="view"){S.view=Number(el.dataset.index);S.selected="";this.clearHover();return this.paint();}
      if(el.dataset.yard==="page"){S.offset=Math.max(0,S.offset+Number(el.dataset.step)*12);return this.paint();}
      const target=el.dataset.deviceKey||this.targetKey(el);
      S.selected=S.selected===target?"":target;
      this.querySelectorAll("[data-yard-dot]").forEach(dot=>dot.setAttribute("aria-pressed",String(this.targetKey(dot)===S.selected)));
      this.clearHover();this.detail();
    }
    out(name,html){const x=this.querySelector('[data-out="'+name+'"]');if(x.yardMarkup!==html){x.yardMarkup=html;x.innerHTML=html;}}
    paint(){
      const current=authed()&&S.identity===authKey(), feed=current?S.feed:null;
      this.scene=current&&S.scene?.projectId===(auth()?.projectId||"PROJECT_B")?S.scene:null;
      const all=feed?.rows||[], age=S.at?Date.now()-S.at:Infinity;
      const now=(Date.parse(feed?.readAt)||Date.now())+(Number.isFinite(age)?Math.max(0,age):0);
      this.now=now;this.stale=Boolean(current&&S.error)||age>75000;
      const regions=[...new Set(all.map(a=>a.regionId))].sort(), region=this.querySelector('[data-yard="region"]');
      const opts='<option value="">全部授权区域</option>'+regions.map(r=>'<option value="'+e(r)+'">'+e(r)+'</option>').join("");
      if(region.yardMarkup!==opts){region.yardMarkup=opts;region.innerHTML=opts;region.value=regions.includes(S.region)?S.region:"";}
      const filtered=all.filter(a=>!S.region||a.regionId===S.region);
      const counts=Object.fromEntries(Object.keys(states).map(s=>[s,0]));filtered.forEach(row=>counts[status(row,now,this.stale)]++);
      const search=S.search.trim().toLowerCase(), visible=filtered.filter(row=>(!S.filter||status(row,now,this.stale)===S.filter)
        &&(!search||[row.code,row.name,row.type,row.area].some(x=>String(x||"").toLowerCase().includes(search))));
      const scene=this.scene, views=scene?.views||[], box=views[S.view]?.[1]||scene?.bounds;
      this.all=filtered;
      const grouped=new Map(), pending=[];
      for(const row of visible){
        const pos=scenePosition(scene,row);
        if(!pos){pending.push(row);continue;}
        if(!inside(box,pos.cadX,pos.cadY))continue;
        const coord="pin:"+pos.cadX+","+pos.cadY;
        if(!grouped.has(coord))grouped.set(coord,{id:coord,x:pos.cadX,y:pos.cadY,rows:[]});
        grouped.get(coord).rows.push(row);
      }
      this.grouped=[...grouped.values()].map(m=>({...m,band:["RISK","WATCH","UNKNOWN","GOOD"].find(b=>m.rows.some(a=>status(a,now,this.stale)===b))}));
      this.out("views",views.map(([title],i)=>'<button class="button" type="button" data-yard="view" data-index="'+i+'" aria-pressed="'+(i===S.view)+'">'+e(title)+'</button>').join(""));
      const located=filtered.filter(a=>scenePosition(scene,a)).length;
      const msg=current&&S.error?"读取失败: "+S.error:!feed?"正在读取已授权设备…":this.stale?"状态已过期":"读取于 "+date(feed.readAt);
      this.out("meta",Object.keys(states).map(b=>badge(b)+' <b>'+counts[b]+'</b>').join("")
        +(filtered.some(row=>row.simulated)?'<span class="yard-demo">范围含演示设备</span>':"")
        +'<span class="yard-read">'+e(msg)+'</span>');
      this.out("map",scene?drawing(scene,box,this.grouped,S.selected)+'<div class="yard-legend"><span>已定位 '+located+' / '+filtered.length+' 台</span></div>'
        :'<p class="yard-empty">'+(S.sceneError?"底图读取失败":S.layoutDone?"当前项目未配置站场底图":"底图载入中…")+'</p>');
      this.detail();
      S.offset=Math.min(S.offset,Math.floor(Math.max(0,pending.length-1)/12)*12);
      const end=Math.min(pending.length,S.offset+12);
      const pendingRows=pending.slice(S.offset,end).map(row=>'<li><button type="button" data-yard="device" data-device-key="'+e(key(row))+'">'
        +e(row.name||row.code)+'<small>'+e(row.regionId+" / "+row.code)+'</small></button>'+badge(status(row,now,this.stale))+'</li>').join("");
      const pager=pending.length>12
        ?'<div class="yard-pager"><button type="button" class="button" data-yard="page" data-step="-1" '+(!S.offset?"disabled":"")+'>上一页</button>'
          +'<button type="button" class="button" data-yard="page" data-step="1" '+(end>=pending.length?"disabled":"")+'>下一页</button></div>'
        :"";
      this.out("pending",'<h3>待定位设备 <span>'+pending.length+' 台</span></h3>'
        +(feed?.placementStatus==="INVALID"?'<p role="alert">点位配置不可用</p>':"")
        +(pendingRows?'<ul>'+pendingRows+'</ul>':"")+pager);
    }
    detail(){
      const id=this.hover||S.selected;
      if(id.startsWith("anchor:")){
        this.out("detail",'<h3>'+e(id.slice(7))+'</h3><p>参考点 · 未绑定设备</p>');
        return;
      }
      const rows=this.grouped?.find(m=>m.id===id)?.rows||this.all?.filter(row=>key(row)===id)||[];
      this.out("detail",rows.length?rows.map(row=>{
        const band=status(row,this.now,this.stale), present=!this.stale&&Date.parse(row.validUntil)>this.now&&row.score!=null;
        const pos=scenePosition(this.scene,row);
        const alarmText=this.stale?"—":row.alarms+" 条"+(row.severeAlarms>0?"（严重/紧急 "+row.severeAlarms+" 条）":"");
        return '<div class="yard-device"><h3>'+e(row.name||row.code)+'</h3>'+badge(band)
          +(row.simulated?' <span class="yard-demo">演示设备</span>':"")
          +'<dl><dt>设备编号</dt><dd>'+e(row.code)+'</dd><dt>授权区域</dt><dd>'+e(row.regionId)+'</dd><dt>健康评估</dt><dd>'
          +e(present?row.grade+" · "+row.score+" 分":"暂无有效评估")+'</dd><dt>评估时间</dt><dd>'+e(present?date(row.assessedAt):"—")
          +'</dd><dt>活动告警</dt><dd>'+e(alarmText)+'</dd></dl>'
          +(pos?"":"<small>未定位</small>")+'</div>';
      }).join(""):'<h3>设备状态</h3><p>悬停或点击设备查看</p>');
    }
  }
  customElements.define("ehm-cockpit-site-map",CockpitSiteMap);
  setInterval(()=>{if(board()&&!document.hidden){board().paint();void refresh();}},5000);
  document.addEventListener("ehm-auth-change",()=>{if(!authed()||S.identity!==authKey())clear();board()?.paint();void refresh();});
  document.addEventListener("ehm-fleet-asset-changed",()=>{S.at=0;void refresh(true);});
})(globalThis);
