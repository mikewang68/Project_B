// Real static assets, isolated IAM and business HTTP fixtures. No live account or mail is used.
const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs'),path=require('node:path'),http=require('node:http');
const {chromium,devices}=require('playwright');
const web=path.resolve(__dirname,'../web');

test('phone scan, IAM round trip, scoped reads, refresh, errors and no business writes',{timeout:45000},async()=>{
  let scope='EHMS_DEMO',grants=['cockpit','alarm-center','my-tasks','workorders'],authVersion=1,failOrders=false,alarmLabel='';
  const requests=[],errors=[],baseTime='2026-11-18T22:00:00Z';
  let appOrigin,iamOrigin,browser;
  const listen=server=>new Promise(r=>server.listen(0,'127.0.0.1',()=>r('http://127.0.0.1:'+server.address().port)));
  const redirect=(res,url)=>{res.writeHead(303,{Location:url});res.end();};
  const auth=()=>({mode:'iam',enabled:true,user:{id:'test-user',username:'mobile-fixture',role:'SUPER_ADMIN'},projectId:'PROJECT_B',projectIds:['PROJECT_B'],readOnly:true,permissions:[],authorizationVersion:authVersion,
    dataScope:{mode:'SCOPED',source:'IAM_VERIFIED_CONTEXT',active:[{projectId:'PROJECT_B',regionId:scope,subsystemCode:'EHMS'}]},
    menuOperations:Object.fromEntries(grants.map(name=>['EHMS:'+name,['VIEW']]))});
  const iam=http.createServer((_req,res)=>redirect(res,appOrigin+'/fixture-sso-complete'));
  const app=http.createServer((req,res)=>{
    const url=new URL(req.url,appOrigin),p=url.pathname;
    const json=(value,status=200)=>{res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});res.end(JSON.stringify(value));};
    const session=(req.headers.cookie||'').includes('fixture_session=1');
    if(p==='/sso/start'){
      assert.equal(url.searchParams.get('page'),'EHMS:cockpit');
      return redirect(res,iamOrigin+'/portal-login');
    }
    if(p==='/fixture-sso-complete'){
      res.setHeader('Set-Cookie','fixture_session=1; HttpOnly; Path=/; SameSite=Lax');
      return redirect(res,appOrigin+'/ehm/?page=dashboard');
    }
    if(p.startsWith('/api/ehm/v1/')){
      const r=p.slice('/api/ehm/v1/'.length);requests.push({r,method:req.method,page:url.searchParams.get('page'),project:req.headers['x-project-id']});
      if(r==='auth/me'){if(!session){res.setHeader('X-Platform-Login-Required','1');return json({},401);}return json(auth());}
      if(!session)return json({},401);
      if(r==='auth/logout'){res.setHeader('Set-Cookie','fixture_session=0; HttpOnly; Path=/; Max-Age=0');res.writeHead(204);return res.end();}
      const allowed={alarms:'alarm-center','my-tasks':'my-tasks','work-orders':'workorders'}[r];
      if(allowed&&!grants.includes(allowed))return json({},403);
      if(r==='alarms'){
        const old={alarmNo:'A-OLD',deviceCode:'DEMO-01',status:'NEW',summary:'虚拟温升告警',occurredAt:baseTime,levelClass:'severe',level:'L3 严重'};
        const newest={...old,alarmNo:'A-NEW',summary:alarmLabel};
        return json({content:Math.max(0,Number(url.searchParams.get('page')))===0?alarmLabel?[newest,old]:[old]:[{...old,alarmNo:'A-HISTORY'}],totalElements:22,totalPages:2});
      }
      if(r==='my-tasks')return json([{taskNo:'TASK-A',assetCode:scope+'-01',title:'到期点检',createdAt:baseTime,status:'OPEN',description:'按项目要求复核'}]);
      if(r==='work-orders')return failOrders?json({},503):json({content:[{orderNo:'WO-A',deviceCode:'DEMO-01',title:'核查工单',status:'SUBMITTED',createdAt:baseTime}],totalElements:1,totalPages:1});
      if(r==='dashboard/summary')return json({totalDevices:1,onlineDevices:1,dataQuality:99,updatedAt:baseTime});
      if(r==='analytics/overview')return json({dailyEvents:[],healthDistribution:{},areaDistribution:{},alarmStatus:{},workOrderStatus:{}});
      return json([],200);
    }
    const relative=p==='/ehm/'?'index.html':p.replace(/^\/ehm\//,'');
    const file=path.resolve(web,relative);
    if(!file.startsWith(web+path.sep)||!fs.existsSync(file)||!fs.statSync(file).isFile()){res.statusCode=404;return res.end();}
    const ext=path.extname(file);
    res.setHeader('Content-Type',({'.js':'application/javascript','.css':'text/css','.svg':'image/svg+xml','.html':'text/html; charset=utf-8'})[ext]||'application/octet-stream');
    res.end(fs.readFileSync(file));
  });
  try{
    appOrigin=await listen(app);iamOrigin=await listen(iam);
    browser=await chromium.launch({headless:true,executablePath:process.env.EHM_TEST_BROWSER||'C:/Program Files/Google/Chrome/Application/chrome.exe'});
    const context=await browser.newContext({...devices['iPhone 13'],defaultBrowserType:'chromium'});
    const page=await context.newPage();page.on('pageerror',error=>errors.push(error.message));
    await page.clock.install();
    const record=text=>page.locator('.mobile-record summary').filter({hasText:text});
    await page.goto(appOrigin+'/ehm/mobile.html?page=alarm-center');
    await page.waitForSelector('#mobileSignIn');
    assert.equal(await page.locator('#ehmLoginForm').isVisible(),false);
    assert.equal(requests.some(x=>['alarms','my-tasks','work-orders'].includes(x.r)),false);
    await page.locator('#mobileSignIn').click();
    await page.waitForURL('**/ehm/mobile.html?page=alarm-center');
    await record('虚拟温升告警').waitFor();
    assert.equal(await page.locator('#mobileScope').innerText(),'PROJECT_B / EHMS_DEMO');
    assert.equal(await page.evaluate(()=>sessionStorage.getItem('ehms.mobile.return.v1')),null);
    assert.ok(requests.some(x=>x.r==='alarms'&&x.project==='PROJECT_B'));
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
    await record('虚拟温升告警').click();
    assert.match(await page.locator('details[open]').innerText(),/L3 严重/);
    await page.locator('[data-mobile-step="1"]').click();await record('A-HISTORY').waitFor();
    await page.locator('[data-mobile-step="-1"]').click();await record('A-OLD').waitFor();
    alarmLabel='最新告警已经同步';await page.locator('#mobileRefresh').click();await record(alarmLabel).waitFor();
    alarmLabel='自动刷新后出现新告警';await page.clock.fastForward(31000);await record(alarmLabel).waitFor();
    assert.ok(await page.locator('.mobile-record[open]').count()===0);
    await page.locator('[data-mobile-tab="my-tasks"]').click();await record('到期点检').waitFor();
    assert.match(await page.locator('#mobileResults').innerText(),/EHMS_DEMO-01/);
    await page.locator('[data-mobile-tab="workorders"]').click();await record('核查工单').waitFor();
    assert.match(await page.locator('#mobileResults').innerText(),/待审批/);
    failOrders=true;await page.locator('#mobileRefresh').click();await page.getByText('服务读取失败').waitFor();
    assert.equal(await page.getByText('核查工单').count(),0);
    scope='SHEN_TIE';authVersion++;grants=['my-tasks'];
    await page.evaluate(()=>EhmAuth.refresh());await record('SHEN_TIE-01').waitFor();
    assert.doesNotMatch(await page.locator('#mobileShell').innerText(),/EHMS_DEMO-01|核查工单/);
    assert.equal(await page.locator('[data-mobile-tab="alarm-center"]').isDisabled(),true);
    assert.equal(await page.locator('[data-mobile-tab="workorders"]').isDisabled(),true);
    const reads=requests.length;
    await page.locator('[data-mobile-tab="alarm-center"]').evaluate(b=>b.click());
    assert.equal(requests.length,reads);
    const shots=path.resolve(__dirname,'../.local/verification');fs.mkdirSync(shots,{recursive:true});
    await page.screenshot({path:path.join(shots,'mobile-workbench.png'),fullPage:true});
    await page.locator('#mobileLogout').click();await page.waitForSelector('#mobileSignIn');
    assert.equal(await page.locator('#mobileShell').isVisible(),false);
    assert.equal(await page.getByText(/SHEN_TIE-01/).count(),0);
    assert.deepEqual(requests.filter(x=>x.method!=='GET').map(x=>x.r),['auth/logout']);
    assert.deepEqual(errors,[]);
    // Re-open as logged-in cockpit user to verify the desktop QR uses the same fixed target.
    scope='EHMS_DEMO';authVersion++;grants=['cockpit','alarm-center','my-tasks','workorders'];
    const desktop=await browser.newPage({viewport:{width:1440,height:960}});
    await desktop.goto(appOrigin+'/fixture-sso-complete');await desktop.waitForSelector('.cockpit-metrics');await desktop.locator('#ehmsMobileQr').click();
    await desktop.locator('.mobile-qr-panel img').waitFor();
    assert.equal(await desktop.locator('.mobile-qr-panel a').getAttribute('href'),'https://ehms.bproject.de5.net/ehm/mobile.html?page=alarm-center');
    await desktop.waitForFunction(()=>{const i=document.querySelector('.mobile-qr-panel img');if(!i?.complete||!i.naturalWidth)return false;const b=i.getBoundingClientRect();return b.right<innerWidth-6&&b.left>=0;});
    await desktop.screenshot({path:path.join(shots,'desktop-mobile-qr.png'),animations:'disabled'});
  }finally{if(browser)await browser.close();await Promise.all([app,iam].map(s=>new Promise(r=>s.close(r))));}
});
