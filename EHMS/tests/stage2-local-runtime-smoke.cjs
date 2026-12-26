// Read-only catalog acceptance. Never install old fixtures or issue equipment writes.
const {test}=require('node:test'), assert=require('node:assert/strict');
const {readFileSync}=require('node:fs'), path=require('node:path');
const {execFileSync}=require('node:child_process');
const {chromium}=require('playwright');

const origin='http://127.0.0.1:18295';
const runtime=path.resolve(__dirname,'../.local/stage2');
const conf=process.env.EHM_RUN_STAGE2_LOCAL_SMOKE==='1';
const api='/api/ehm/v1';
const asset='CAT-S14-02';

test('real loopback app: catalog-only fleet, role gates and no fabricated telemetry',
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
    const anonymous=await page();
    assert.equal((await anonymous.request.get(origin+api+'/process-checks?line=STEEL&taskRef=LOCAL-CODEX-SMOKE')).status(),401);
    assert.equal((await anonymous.request.post(origin+api+'/devices/'+asset+'/ai-health',{data:{evidenceIds:[]}})).status(),401);
    const admin=await page();
    await login(admin,'simadmin');
    assert.equal(await admin.evaluate(()=>EhmAuth.readOnly),false);
    const csrf=await admin.evaluate(()=>EhmAuth.csrf);
    assert.ok(csrf.length>0,'Missing local CSRF value');
    const status=await admin.request.get(origin+api+'/system/sample-data');
    assert.equal(status.status(),200);
    const samples=await status.json();
    assert.equal(samples.storageAdapter,'H2-local-preview');
    assert.equal(samples.synthetic,true);
    assert.equal(samples.enabled,false);
    assert.equal(samples.imported,false);
    const devices=[];
    for(let i=0;i<2;i++){
      const batch=await admin.request.get(origin+api+'/devices?page='+i+'&size=200');
      assert.equal(batch.status(),200);
      devices.push(...(await batch.json()).content);
    }
    assert.equal(new Set(devices.map(d=>d.code)).size,248);
    assert.ok(devices.every(d=>d.code.startsWith('CAT-')));
    assert.equal(devices.filter(d=>d.code.startsWith('CAT-P01-')).length,40);
    const viewer=await page();
    await login(viewer,'simviewer');
    assert.equal(await viewer.evaluate(()=>EhmAuth.readOnly),true);
    const viewCsrf=await viewer.evaluate(()=>EhmAuth.csrf);
    for(const route of ['ai-health','ai-diagnosis']){
      const url=origin+api+'/devices/'+asset+'/'+route;
      assert.equal((await viewer.request.post(url,{headers:{'X-EHM-CSRF':viewCsrf},data:{}})).status(),403);
    }
    await admin.goto(origin+'/?page=fleet');
    const search=admin.locator('#deviceKeyword');
    await search.fill('CAT-');
    await admin.getByText(/显示 248 \/ \d+ 台/).waitFor();
    await search.fill('CAT-P01-');
    await admin.getByText(/显示 40 \/ \d+ 台/).waitFor();
    await admin.locator('#deviceNext').click();
    await admin.locator('#deviceNext').click();
    const planned='CAT-P01-40';
    await admin.locator('.table-link[data-id="'+planned+'"]').click();
    await admin.locator('ehm-equipment-map .eq-map').waitFor();
    await admin.locator('[data-action="assetHealth"]').first().click();
    const panel=admin.locator('[data-device-ai="HEALTH"]');
    await panel.getByText(/CAT-P01-40/).first().waitFor();
    const analyze=async (route,button)=>{
      const wait=admin.waitForResponse(r=>r.url()===origin+api+'/devices/'+route);
      await button.click();
      const response=await wait;
      assert.equal(response.status(),200);
      const result=await response.json();
      assert.equal(result.status,'RULES_MANUAL');
      assert.ok(!result.report);
      return result;
    };
    const health=panel.locator('[data-action="runDeviceAiHealth"]');
    assert.equal((await analyze(planned+'/ai-health',health)).reasonCode,'NO_EVIDENCE');
    await admin.getByLabel('选择设备',{exact:true}).selectOption(asset);
    await panel.getByText(/CAT-S14-02/).first().waitFor();
    const report=await analyze(asset+'/ai-health',health);
    assert.equal(Date.parse(report.to)-Date.parse(report.from),90*86400000);
    assert.equal(report.reasonCode,'NO_EVIDENCE');
    assert.equal(report.citations.length,0);
    await panel.getByText('数据库取数覆盖').waitFor();
    await admin.goto(origin+'/?page=diagnosis');
    await admin.getByLabel('监测设备').selectOption(asset);
    await admin.locator('[data-device-ai="DIAGNOSIS"]').getByText(/当前没有可选的已启用测点/).waitFor();
    if(process.env.EHM_VERIFY_CATALOG_RUN==='1'){
      await admin.getByText('运行模拟 · 非现场数据',{exact:true}).waitFor();
      await admin.goto(origin+'/?page=realtime');
      await admin.getByLabel('监测设备').selectOption('CAT-P01-40');
      await admin.waitForFunction(()=>state.visual.samples.length>0&&state.visual.assetCode==='CAT-P01-40');
      await admin.locator('#visualPoint').selectOption('CAT-P01-40-SILO-LEVEL');
      await admin.waitForFunction(()=>state.visual.samples.length>0&&state.visual.samples.every(
        r=>r.pointCode==='CAT-P01-40-SILO-LEVEL'&&r.simulated&&r.quality==='SYNTHETIC_GOOD'));
      const history=await admin.evaluate(()=>state.visual.samples);
      assert.ok(history.length>=95&&new Set(history.map(r=>r.value)).size>10);
      await admin.getByText('运行模拟 · 非现场数据',{exact:true}).waitFor();
      if(process.env.EHM_SCREEN_CHECK==='1')await admin.screenshot({path:path.join(runtime,'catalog-simulation.png')});
    }
    await admin.goto(origin+'/?page=measurement');
    const catalog=admin.locator('.point-catalog');
    await catalog.waitFor();
    assert.equal(await catalog.locator('[data-point]').count(),25);
    assert.equal(await catalog.locator('#pointPage option').count(),91);
    assert.equal(await admin.locator('#structureAssetSelect option').count(),249);
    assert.equal(await admin.locator('#pointType option').count(),19);
    assert.equal(await admin.evaluate(()=>new Set(state.structure.points.map(p=>p.code)).size),2269);
    if(process.env.EHM_SCREEN_CHECK==='1')await admin.screenshot({path:path.join(runtime,'all-points.png')});
    await admin.locator('#pointType').selectOption('筒仓');
    assert.equal(await catalog.locator('#pointPage option').count(),15);
    const silos=new Set();
    for(let i=1;i<=15;i++){
      await catalog.locator('#pointPage').selectOption(String(i));
      for(const code of await catalog.locator('[data-point]').evaluateAll(rows=>rows.map(r=>r.dataset.point))){
        assert.match(code,/^CAT-P01-/);
        silos.add(code);
      }
    }
    assert.equal(silos.size,360);
    assert.equal(await catalog.locator('[data-point]').count(),10);
    await admin.reload();
    await catalog.waitFor();
    assert.equal(await catalog.locator('#pointPage').inputValue(),'15');
    assert.equal(await catalog.locator('#pointType').inputValue(),'筒仓');
    await catalog.locator('#pointQuery').fill('CAT-P01-40');
    await catalog.locator('#applyPointQuery').click();
    assert.equal(await catalog.locator('[data-point]').count(),9);
    await catalog.locator('td:first-child [data-point-device]').first().click();
    await admin.locator('#structureComponent').waitFor();
    assert.equal(await admin.locator('#structureAssetSelect').inputValue(),'CAT-P01-40');
    await admin.goBack();
    await catalog.waitFor();
    assert.equal(await catalog.locator('[data-point]').count(),9);
    await catalog.locator('#clearPointQuery').click();
    await catalog.locator('#structureAssetSelect').selectOption(asset);
    await admin.locator('#structureComponent').waitFor();
    assert.equal(await admin.locator('[data-point]').count(),20);
    await admin.locator('#allPoints').click();
    await catalog.waitFor();
    assert.equal(await catalog.locator('#pointPage option').count(),91);
    await admin.goto(origin+'/?page=asset-profile');
    const familyCodes=[...new Set(devices.map(d=>d.code.split('-')[1]))].sort();
    assert.equal(familyCodes.length,18);
    for(const family of familyCodes){
      const code='CAT-'+family+'-01';
      await admin.locator('#dossierDevice').selectOption(code);
      const map=admin.locator('ehm-equipment-map[data-code="'+code+'"]');
      await map.locator('.eq-ref h3').waitFor();
      const parts=await map.locator('.eq-parts button').count();
      assert.ok(parts>=5,code);
      assert.equal(await map.locator('.eq-pin').count(),parts,code);
      await map.locator('g.eq-pin').last().click();
      assert.equal(await map.locator('g.eq-pin').last().getAttribute('aria-pressed'),'true',code);
      assert.ok((await map.locator('.eq-detail code').first().innerText()).startsWith(code+'-'));
      assert.ok(await map.locator('.eq-point').count());
      if(process.env.EHM_SCREEN_CHECK==='1'&&['S14','P01','S15','P09'].includes(family))
        await map.screenshot({path:path.join(runtime,'map-'+family+'.png')});
    }
    // Read-only drill-down from a real dossier; compare rows to the persisted point definitions.
    await admin.locator('#dossierDevice').selectOption(asset);
    const diagram=admin.locator('ehm-equipment-map[data-code="'+asset+'"]');
    await diagram.locator('.eq-parts button').last().click();
    const selected=await diagram.locator('.eq-detail code').first().innerText();
    const definitions=(await (await admin.request.get(origin+api+'/assets/'+asset+'/measurement-points?page=0&size=200')).json()).content;
    const partRows=async code=>{
      await admin.locator('[data-point^="'+asset+'-"]').first().waitFor();
      assert.equal(await admin.locator('#structureComponent').inputValue(),code);
      assert.deepEqual((await admin.locator('[data-point]').evaluateAll(rows=>rows.map(r=>r.dataset.point))).sort(),
        definitions.filter(p=>!code||p.componentCode===code).map(p=>p.code).sort());
    };
    await diagram.locator('[data-manage-structure="measurement"]').click();
    await partRows(selected);
    await admin.locator('[data-action="newPoint"]').click();
    assert.equal(await admin.locator('#pointComponent').inputValue(),selected);
    assert.equal(await admin.locator('#pointEnabled').isChecked(),false);
    await admin.locator('#modalClose').click();
    await admin.reload();
    await partRows(selected);
    await admin.locator('#structureComponent').selectOption('');
    await partRows('');
    assert.equal(await admin.locator('[data-point]').count(),20);
    await admin.locator('[data-action="editPoint"]').first().click();
    assert.equal(await admin.locator('#editPointProtocol').inputValue(),'未映射');
    assert.equal(await admin.locator('#editPointEnabled').isChecked(),false);
    await admin.locator('#modalClose').click();
    await admin.locator('#pageView .page-actions [data-goto="bom"]').click();
    const crane=admin.locator('[data-component^="'+asset+'-"]');
    await crane.first().waitFor();
    assert.equal(await crane.count(),12);
    if(process.env.EHM_SCREEN_CHECK==='1')await admin.screenshot({path:path.join(runtime,'catalog-bom.png')});
    assert.equal(await admin.locator('#structureAssetSelect option').count(),248);
    await admin.locator('[data-action="editComponent"]').first().click();
    assert.equal(await admin.locator('#editComponentStatus').inputValue(),'规划 / 未核实');
    assert.equal(await admin.locator('#editComponentCriticality').inputValue(),'待确认');
    await admin.locator('#modalClose').click();
    await admin.locator('[data-part-points="'+selected+'"]').click();
    await partRows(selected);
    await admin.goBack();
    await crane.first().waitFor();
    await admin.locator('#structureSearch').fill('CAT-P01-40');
    await admin.locator('#structureSearch').press('Enter');
    const silo=admin.locator('[data-component^="CAT-P01-40-"]');
    await silo.first().waitFor();
    assert.equal(await silo.count(),7);
    await admin.reload();
    await silo.first().waitFor();
    await admin.locator('#pageView .page-actions [data-goto="measurement"]').click();
    await admin.locator('[data-point^="CAT-P01-40-"]').first().waitFor();
    assert.equal(await admin.locator('[data-point]').count(),9);
    if(process.env.EHM_SCREEN_CHECK==='1')await admin.screenshot({path:path.join(runtime,'catalog-points.png')});
    // A delayed response for the previous selection must never populate the current device.
    const delayPath='**/assets/CAT-S15-01/measurement-points?*';
    let release;
    const held=new Promise(resolve=>{release=resolve;});
    await admin.route(delayPath,async route=>{await held;await route.continue();});
    const requested=admin.waitForRequest(delayPath);
    await admin.locator('#structureAssetSelect').selectOption('CAT-S15-01');
    const previousRequest=await requested;
    // A superseded fetch may abort before the server's response reaches the browser.
    const late=previousRequest.response();
    await admin.locator('#structureAssetSelect').selectOption(asset);
    await partRows('');
    release();
    const previousResponse=await late;
    if(previousResponse)await previousResponse.finished();
    else assert.match(previousRequest.failure()?.errorText||'',/ABORTED|CANCELLED/);
    await admin.unroute(delayPath);
    await partRows('');
    await admin.locator('#structureAssetSelect').selectOption('CAT-P01-40');
    await admin.locator('[data-point^="CAT-P01-40-"]').first().waitFor();
    await admin.locator('#pageView .page-actions [data-goto="asset-profile"]').click();
    await admin.locator('ehm-equipment-map[data-code="CAT-P01-40"] .eq-map').waitFor();
    await viewer.goto(origin+'/?page=bom&asset='+asset);
    await viewer.locator('[data-component^="'+asset+'-"]').first().waitFor();
    assert.equal(await viewer.locator('[data-action="editComponent"]:enabled').count(),0);
    await viewer.locator('[data-part-points="'+selected+'"]').click();
    await viewer.locator('[data-point]').first().waitFor();
    assert.equal(await viewer.locator('[data-action="editPoint"]:enabled').count(),0);
    await viewer.goto(origin+'/?page=bom&asset=ABSENT-SMOKE');
    await viewer.getByText(/未在当前范围找到该设备/).first().waitFor();
    assert.equal(await viewer.locator('[data-component]').count(),0);
    await admin.goto(origin+'/?page=asset-detail&asset=CAT-S14-02&tab=prediction');
    const direct=admin.locator('ehm-equipment-map[data-code="CAT-S14-02"] .eq-map');
    await direct.waitFor();
    if(process.env.EHM_VERIFY_CATALOG_RUN==='1')assert.equal(await direct.locator('.eq-pin.eq-simulated').count(),12);
    await admin.reload();
    await direct.waitFor();
    // Isolated response intercepts; no readings or alarm events are written to the preview.
    const component=asset+'-HOIST-MTR';
    await admin.route('**/data-quality/points?assetCode=CAT-S14-02*',async route=>{
      const response=await route.fetch();
      const data=await response.json();
      for(const p of data.content.filter(p=>p.componentCode===component)){
        Object.assign(p,{enabled:true,qualityStatus:'GOOD',sourceTimestamp:new Date().toISOString(),lastValue:12.7});
      }
      await route.fulfill({response,json:data});
    });
    await direct.locator('.eq-parts button').filter({hasText:'起升电机'}).click();
    await direct.locator('[data-map-refresh]').click();
    await direct.locator('.eq-detail .eq-usable').first().waitFor();
    assert.match(await direct.locator('.eq-detail').innerText(),/12\.7/);
    await admin.route('**/alarms?keyword=CAT-S14-02*',route=>route.fulfill({json:{
      content:[{deviceCode:asset,component,alarmNo:'TEST-ALERT-01',status:'待确认',summary:'test only'}],totalPages:1
    }}));
    await direct.locator('[data-map-refresh]').click();
    await direct.locator('.eq-pin.eq-alarm[aria-pressed=true]').waitFor();
    assert.match(await direct.locator('.eq-detail').innerText(),/TEST-ALERT-01/);
    assert.deepEqual(external,[]);
  }finally{await browser.close();}
});
