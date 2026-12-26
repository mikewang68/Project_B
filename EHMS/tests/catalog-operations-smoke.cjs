// Read-only catalog acceptance. Never install old fixtures or issue equipment writes.
const {test}=require('node:test'), assert=require('node:assert/strict');
const {readFileSync}=require('node:fs'), path=require('node:path');
const {execFileSync}=require('node:child_process');
const {chromium}=require('playwright');

const origin='http://127.0.0.1:18295';
const runtime=path.resolve(__dirname,'../.local/stage2');
const conf=process.env.EHM_RUN_STAGE2_LOCAL_SMOKE==='1';
const api='/api/ehm/v1';


test('real loopback app: catalog business pages and repair links',
  {timeout:90000,skip:!conf},async()=>{
  const state=JSON.parse(readFileSync(path.join(runtime,'process.json'),'utf8'));
  assert.equal(state.deepSeekOptIn,false,'This smoke must use the offline launcher.');
  assert.equal(state.jar.toLowerCase(),path.join(runtime,'ehm-simulation.jar').toLowerCase());
  assert.ok(Number.isSafeInteger(state.pid)&&state.pid>0);
  const listener=execFileSync('powershell.exe',['-NoProfile','-Command',
    'Get-NetTCPConnection -State Listen -LocalPort 18295 | ForEach-Object { "$($_.LocalAddress) $($_.OwningProcess)" }'],
    {encoding:'utf8',timeout:10000}).trim();
  assert.equal(listener,'127.0.0.1 '+state.pid);
  assert.equal((await fetch(origin+'/actuator/health',{redirect:'error'})).status,200);
  const users=JSON.parse(readFileSync(path.join(runtime,'accounts.private.json'),'utf8'));
  const browser=await chromium.launch({headless:true,
    executablePath:process.env.EHM_TEST_BROWSER||'C:/Program Files/Google/Chrome/Application/chrome.exe'});
  const external=[];
  const page=async()=>{
    const context=await browser.newContext({viewport:{width:1440,height:1080},timezoneId:'Asia/Shanghai'});
    await context.route('**/*',route=>{
      if(new URL(route.request().url()).origin===origin)return route.continue();
      external.push(new URL(route.request().url()).origin);return route.abort();
    });
    const p=await context.newPage();
    p.setDefaultTimeout(12000);
    return p;
  };
  const login=async(p,username)=>{
    await p.goto(origin+'/?page=inspection');
    const chosen=users.find(x=>x.username===username);
    if(!chosen)throw Error('Expected local account is missing');
    await p.locator('#authUsername').fill(username);
    await p.locator('#authPassword').evaluate((el,secret)=>{el.value=secret;},chosen.password);
    await p.locator('#authSubmit').click();
    await p.locator('#ehmLoginForm').waitFor({state:'hidden'});
    await p.waitForFunction(()=>window.EhmAuth?.user);
  };
  try{
    const p=await page(),errors=[];
    p.on('pageerror',e=>errors.push(e.message.slice(0,120)));
    await login(p,'simadmin');
    const failed=[];
    for(const key of ['dashboard','fleet','bom','measurement','my-tasks','shift-handover','alarm-center','fault-codes','maintenance-plan','inspection','repair-retest','workorders']){
      await p.goto(origin+'/?page='+key);
      await p.waitForFunction(()=>state.backendConnected&&EQUIPMENT.length===248);
      const ok=await p.waitForFunction(key=>{
        const main=document.querySelector('#pageView');
        return main?.querySelector('ehm-catalog-run')?.innerText.includes('2269')
          &&(key==='dashboard'?state.summary.openAlarms>0&&state.summary.activeWorkOrders>0:
            ['bom','measurement'].includes(key)?main.querySelector('[data-sim-value]')?.innerText.includes('模拟'):
            key==='fleet'?main.querySelector('[data-live]'):main.innerText.includes('CSIM-')||main.innerText.includes('[模拟]'));
      },key,{timeout:2500}).then(()=>true,()=>false);
      console.log(key,ok);
      if(!ok)failed.push(key);
      if(key==='dashboard'){
        await p.waitForFunction(()=>state.visual.overview?.dailyEvents?.some(d=>d.alarmsCreated>0&&d.workOrdersCreated>0));
      }
      if(key==='alarm-center'){
        await p.locator('#openCatalogMonitor').click();
        await p.waitForFunction(()=>state.page==='realtime'&&state.visual.points.some(x=>x.catalogSim&&
          x.pointCode===state.visual.pointCode&&ALARMS.some(a=>a.summary.includes(x.pointCode+' '))));
      }
      if(key==='workorders'){
        assert.ok(await p.locator('[data-action="advanceWork"][data-id^="CSIM-"]:not([disabled])').count()>0);
      }
    }
    await p.locator('#catalogOrder').click({timeout:3000});
    await p.locator('#rwBackToOrders').waitFor({timeout:3000});
    assert.deepEqual(errors,[]);
    assert.deepEqual(failed,[]);
    assert.deepEqual(external,[]);
  }finally{await browser.close();}
});
