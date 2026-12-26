// Only the loopback planning catalog has this read model. Never mutate the quality snapshot.
(function(){
  if(location.origin!=='http://127.0.0.1:18295')return;
  window.catalogReadings=async function(code,options={}){
    if(!/^CAT-[PS]\d{2}-\d+$/.test(code)||EhmAuth.mode!=='local')return null;
    const data=await apiRequest('/data-quality/catalog-preview?assetCode='+encodeURIComponent(code),options);
    if(!data?.running||!data.frame)return null;
    return data;
  };
  window.catalogOverlay=function(rows,code,data){
    if(!data?.frame)return rows;
    const frame=data.frame,ts=new Date(frame.at*1000).toISOString();
    return rows.map(p=>{
      const value=frame.values?.[p.pointCode];
      if(p.assetCode!==code||p.enabled||p.sourceProtocol!=='未映射'||p.sourceAddress!=='待确认（未接入）'
         ||!Number.isFinite(value)||!p.pointCode.startsWith(code+'-'))return p;
      return {...p,catalogSim:true,lastValue:value,sourceTimestamp:ts,qualityStatus:'SYNTHETIC_GOOD',
        qualityLabel:'模拟值',message:'清单运行模拟 · 未接入现场，不参与安全或健康判定'};
    });
  };
  // Keep draft ranges and the user's scroll position intact. The detail map polls separately.
  setInterval(async()=>{
    if(document.hidden||state.page!=='realtime'||!EhmAuth.user||EhmAuth.mode!=='local'
        ||window.EhmLiveRead?.editing()||state.visual.pointsLoading||state.visual.samplesLoading
        ||state.visual.hours==='custom'||state.visual.hours==='stored')return;
    const content=document.getElementById('content'),top=content?.scrollTop,code=state.visual.assetCode;
    if(!code?.startsWith('CAT-'))return;
    await loadVisualPoints();
    if(content&&state.page==='realtime'&&state.visual.assetCode===code)content.scrollTop=top;
  },60000);
})();
