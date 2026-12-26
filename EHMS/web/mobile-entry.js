/* Shared mobile landing and QR. SessionStorage holds only a short-lived navigation intent. */
(function(root){
  const pages=['alarm-center','my-tasks','workorders'];
  const mobileBase='/ehm/mobile.html';
  const site='https://ehms.bproject.de5.net';
  const key='ehms.mobile.return.v1',ttl=15*60*1000;
  const mobilePath=page=>mobileBase+'?page='+(pages.includes(page)?page:pages[0]);
  const qrUrl=site+mobilePath(pages[0]);
  function readIntent(raw,now=Date.now()){
    try{const mark=JSON.parse(raw);return mark&&pages.includes(mark.page)&&Number.isFinite(mark.at)&&now>=mark.at&&now-mark.at<=ttl?mark.page:null;}catch{return null;}
  }
  const api={pages,mobilePath,qrUrl,readIntent};
  if(typeof module==='object'&&module.exports){module.exports=api;return;}
  const here=new URL(root.location.href);
  const onMobile=here.pathname===mobileBase;
  const onDesktop=['/ehm/','/ehm/index.html'].includes(here.pathname);
  const selected=()=>pages.includes(here.searchParams.get('page'))?here.searchParams.get('page'):pages[0];
  function allowed(auth,page){
    const policy=root.EhmCentralPolicy;
    const s=auth?.dataScope;
    const scoped=s?.mode==='SCOPED'&&Array.isArray(s.active)&&s.active.some(t=>t.projectId===auth.projectId&&t.subsystemCode==='EHMS'&&t.regionId);
    return auth?.mode==='iam'&&!!auth.user&&!!auth.projectId&&policy?.enabled(auth)&&s?.source==='IAM_VERIFIED_CONTEXT'&&
      (s.mode==='GLOBAL'||scoped)&&!!policy.page(auth,page);
  }
  function signIn(menu){
    const target=pages.includes(menu)?menu:'cockpit';
    try{root.sessionStorage.setItem(key,JSON.stringify({page:selected(),at:Date.now()}));}catch{}
    root.location.assign('/sso/start?page='+encodeURIComponent('EHMS:'+target));
  }
  function authRequired(){
    if(!onMobile)return false;
    const form=document.getElementById('ehmLoginForm');
    if(!form)return false;
    form.hidden=true;
    document.getElementById('authScopeTitle').textContent='使用统一账号登录';
    const intro=document.querySelector('#ehmLogin .login-intro');
    if(intro)intro.textContent='二维码只打开网页。手机需使用本人账号重新登录，登录后的数据范围由统一门户决定。';
    let actions=document.getElementById('mobileLoginActions');
    if(!actions){
      actions=document.createElement('div');actions.id='mobileLoginActions';actions.className='mobile-login-actions';
      actions.innerHTML='<button type="button" id="mobileSignIn">前往统一登录</button><details><summary>如果工作台入口没有权限</summary><p>用已授权的业务入口继续登录：</p><div class="mobile-login-links"><button type="button" data-mobile-login="alarm-center">告警</button><button type="button" data-mobile-login="my-tasks">待办</button><button type="button" data-mobile-login="workorders">工单</button></div></details>';
      form.after(actions);
      actions.querySelector('#mobileSignIn').onclick=()=>signIn('cockpit');
      actions.querySelectorAll('[data-mobile-login]').forEach(b=>b.onclick=()=>signIn(b.dataset.mobileLogin));
    }
    return true;
  }
  function qrButton(){
    if(!pages.some(p=>allowed(root.EhmAuth,p)))return '';
    return '<button type="button" class="button mobile-entry-button" id="ehmsMobileQr">手机扫码</button>';
  }
  function showQr(){
    if(!pages.some(p=>allowed(root.EhmAuth,p)))return;
    openDrawer('手机工作台','告警 · 待办 · 工单',`<section class="mobile-qr-panel"><img src="./mobile-workbench-qr.svg?v=EHMS-mobile-workbench-20261119-r1" width="224" height="224" alt="EHMS 手机工作台二维码"><p>用手机相机扫码，在浏览器打开并使用本人统一账号登录。</p><p class="muted">二维码只有网页地址，不含账号、令牌或业务数据。手机端仅查看当前授权范围内的记录。</p><a class="button primary" href="${qrUrl}" target="_blank" rel="noopener">打开手机工作台</a></section>`);
  }
  root.EhmMobileEntry={...api,onMobile,allowed,authRequired,qrButton};
  if(onDesktop){
    try{
      const page=readIntent(root.sessionStorage.getItem(key));
      // Consume once. A failed sign-in must never create a redirect loop.
      root.sessionStorage.removeItem(key);
      if(page&&here.searchParams.get('view')!=='desktop')root.location.replace(mobilePath(page));
    }catch{}
    document.addEventListener('click',e=>{if(e.target.closest('#ehmsMobileQr'))showQr();});
  }
})(typeof window==='object'?window:globalThis);
