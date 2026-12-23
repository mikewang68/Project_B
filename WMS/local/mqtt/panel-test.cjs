// 本机端到端验证。写入 LAB3 模拟事件，不执行收货、发货或库存调整。
const {chromium}=require(process.env.NODE_LIB ? process.env.NODE_LIB+'/playwright':'playwright')
const assert=require('node:assert/strict')
const url='http://127.0.0.1:18761/'
async function verify(){
  const browser=await chromium.launch({channel:'chrome',headless:true,args:['--no-proxy-server']})
  const page=await browser.newPage({viewport:{width:1460,height:960}})
  page.setDefaultTimeout(8000)
  const errors=[]
  page.on('pageerror',e=>errors.push(e.message))
  const find=sel=>page.locator(sel)
  const click=text=>page.getByText(text,{exact:true}).first().click()
  const card=k=>find('[data-device="'+k+'"]')
  const row=k=>find('[data-kind="'+k+'"]').first()
  async function api(path,data,status=200,method='POST'){
    const base=url+'api/v1/'
    const csrf=(await (await page.request.get(base+'auth/csrf')).json()).data
    const r=data?await page.request.fetch(base+path,{data,method,headers:{[csrf.headerName]:csrf.token}}):await page.request.get(base+path)
    const body=await r.json()
    assert.equal(r.status(),status,path+' '+body.message)
    return body.data
  }
  async function open(){
    await click('设备模拟')
    await clickReady()
  }
  const clickReady=()=>page.getByText('MQTT 已连接',{exact:true}).first().waitFor()
  async function send(all=false) {
    const posted=page.waitForResponse(r=>r.url().endsWith('/panels/devices')&&r.request().method()==='POST')
    await click(all?'四类各发一条':'发送当前读数')
    const response=await posted
    const body=await response.json()
    assert.equal(response.status(),200,body.message)
    const ids=body.data
    assert.equal(ids.length,all?4:1)
    await find('.devices .result').filter({hasText:'WMS 已接收 '+ids.length}).waitFor()
    const feed=await api('panels/devices')
    return ids.map(id=>{const r=feed.readings.find(x=>x.id===id);assert.ok(r);return r})
  }
  const shot=async name=>page.screenshot({path:'.run/mqtt3-'+name+'.png'})
  try{
    await page.goto(url+'#/silos')
    await click('筒仓管理 →')
    await open()
    const normal=await send(true)
    assert.deepEqual(normal.map(x=>x.kind),['HAND','BUNDLE','SCALE','SILO'])
    assert.deepEqual(normal.map(x=>x.status),['OK','OK','OK','OK'])
    assert.equal(normal[0].location,normal[1].location)
    assert.equal(normal[2].value,'24.12 t')
    assert.equal(normal[3].value,'12.6 m')
    console.log('PASS four real MQTT receipts:',normal.map(x=>x.value).join(', '))
    await click('模拟高料位')
    assert.equal((await send())[0].status,'HIGH')
    await shot('silo')
    await card('SCALE').click()
    await page.getByLabel('稳定状态').selectOption({label:'未稳定'})
    assert.match((await send())[0].detail,/未稳定/)
    await page.getByLabel('稳定状态').selectOption({label:'稳定'})
    await card('HAND').click()
    await page.getByLabel('扫码内容').fill('UNKNOWN-LAB3')
    assert.equal((await send())[0].status,'UNKNOWN')
    await click('使用所选捆标签')
    await card('BUNDLE').click()
    await page.getByLabel('模拟质量异常').check()
    assert.equal((await send())[0].status,'BAD')
    await page.getByLabel('模拟质量异常').uncheck()
    console.log('PASS high level, unstable scale, unrecognized code, bad tag quality')
    await api('panels/devices',[{kind:'SILO',silo:'SILO-41',level:21}],400)
    await api('panels/devices',[{kind:'SCALE',gross:18000,tare:20000,stable:true}],400)
    await api('panels/devices',[{kind:'SILO',silo:'SILO-01',level:31}],400)
    await card('SILO').click()
    await page.getByLabel('实时料位').fill('14')
    await click('连续采样 6 次')
    await card('SILO').filter({hasText:'15 m'}).waitFor({timeout:28000})
    await find('.devices').getByText('连续采样 6 次',{exact:true}).waitFor()
    console.log('PASS validation and 6 live samples')
    await send(true)
    await page.setViewportSize({width:390,height:850})
    await find('.devices').waitFor()
    assert.ok(await find('.devices').evaluate(e=>e.scrollWidth<=e.clientWidth+1))
    await shot('mobile')
    await page.setViewportSize({width:1460,height:960})
    await row('SILO').getByText('查看仓卡').click()
    await find('.lab-drawer').waitFor()
    await page.keyboard.press('Escape')
    await find('.el-drawer:visible').waitFor({state:'hidden'})
    await page.goto(url+'#/spans')
    await find('.lab-head h1').filter({hasText:'钢材'}).waitFor()
    await open()
    await card('BUNDLE').click()
    await page.getByLabel('在库钢材捆').selectOption({index:2})
    const tag=(await send())[0]
    assert.equal(tag.status,'OK')
    await shot('steel')
    await row('BUNDLE').getByText('查看货位').click()
    await find('.lab-drawer').filter({hasText:tag.label}).waitFor()
    console.log('PASS mobile width and silo / steel location drilldown')
    await api('auth/tenant',{warehouseCode:'LAB-01',ownerCode:'LAB-B'},200,'PUT')
    try{
      await api('panels/devices',null,403)
      await api('panels/devices',[{kind:'HAND',label:'LAB-OTHER'}],403)
    }finally{await api('auth/tenant',{warehouseCode:'LAB-01',ownerCode:'LAB-A'},200,'PUT')}
    await page.context().clearCookies()
    await page.goto(url+'?mqtt3=auditor#/silos')
    await click('只读体验');await open()
    assert.equal(await find('.devices form').count(),0)
    await api('panels/devices',[{kind:'HAND',label:'LAB-READONLY'}],403)
    assert.deepEqual(errors,[])
    console.log('PASS tenant isolation and read-only user')
  }catch(e){
    await shot('failure')
    console.error((await find('body').innerText()).slice(-350),errors);throw e
  }finally{await browser.close()}
}
verify().catch(e=>{console.error(e);process.exitCode=1})
