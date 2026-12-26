// Poll existing authorized database reads. This module never produces business data.
(function(){
  let pending=false,stopped=false,timer,lastSuccess='',lastRead=0;
  const auth=window.EhmAuth;
  const allowed=()=>!!auth?.user&&window.EhmCentralPolicy?.enabled(auth);
  const editing=()=>!!document.querySelector('#modal.open, #drawer.open, #contextDrawer.open')
    || /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement?.tagName||'')
    || document.activeElement?.isContentEditable===true;
  const identity=()=>JSON.stringify([auth?.user,auth?.authorizationVersion,auth?.projectId,auth?.dataScope]);
  const fastPages=new Set(['realtime','area-map','alarm-center','fault-codes','data-quality','alarm-rules','sla']);
  const intervalFor=page=>fastPages.has(page)?15000:600000;
  const cadence=()=>intervalFor(state.page)===15000?'每15秒读取':'每10分钟读取';
  function status(message){
    const target=document.getElementById('runtimeStatus');
    if(target)target.title=message;
    let badge=document.getElementById('liveReadStatus');
    if(!badge&&target?.parentElement){badge=document.createElement('small');badge.id='liveReadStatus';badge.setAttribute('role','status');target.parentElement.appendChild(badge);}
    if(badge){badge.hidden=!allowed();badge.textContent=message;}
  }
  async function refresh(force=true){
    if(stopped||pending||document.hidden||!allowed()||editing())return;
    if(!force&&Date.now()-lastRead<intervalFor(state.page))return;
    const scope=identity();pending=true;
    try{
      const ok=await loadBackendData(false,true);
      if(stopped||scope!==identity()||!allowed())return;
      if(ok===true){lastRead=Date.now();lastSuccess=new Date().toLocaleTimeString('zh-CN',{hour12:false});}
      status(ok===true?cadence()+' · 最近成功 '+lastSuccess:ok===false?'读取失败，等待重试':'自动读取等待编辑完成');
    }catch{status('读取失败，等待重试');}
    finally{pending=false;}
  }
  async function tick(){await refresh(false);if(!stopped)timer=setTimeout(tick,intervalFor(state.page));}
  const schedule=()=>{clearTimeout(timer);timer=setTimeout(tick,intervalFor(state.page));};
  const visible=()=>{if(!document.hidden)void refresh(false);};
  document.addEventListener('visibilitychange',visible);
  window.addEventListener('focus',visible);
  window.addEventListener('pagehide',()=>{stopped=true;clearTimeout(timer);});
  window.addEventListener('pageshow',()=>{stopped=false;schedule();});
  document.addEventListener('ehm-auth-change',()=>{lastSuccess='';lastRead=Date.now();status(cadence()+' · 按当前授权范围');schedule();});
  const previousPage=setPage;
  setPage=function(...args){const result=previousPage.apply(this,args);lastRead=Date.now();lastSuccess='';status(cadence()+' · 支持手动刷新');schedule();return result;};
  window.EhmLiveRead={editing,refresh,intervalFor,managesBusinessPolling:true};
  status(cadence()+' · 支持手动刷新');
  schedule();
})();
