const {chromium}=require(process.env.NODE_LIB+'/playwright')
const assert=require('node:assert/strict')
const portal='https://bproject.de5.net', w='https://wms.bproject.de5.net'
async function test(){
 const b=await chromium.launch({channel:'chrome',headless:true})
 const page=await b.newPage({viewport:{width:1536,height:1050}})
 page.setDefaultTimeout(15000)
 try{
 const r=await page.request.post(portal+'/api/v1/portal/session/login',{data:{username:process.env.WMS_TEST_USER,password:require('fs').readFileSync(0,'utf8').trim()},headers:{Origin:portal,Referer:portal+'/portal/'},maxRedirects:0})
 console.log('portal login',r.status())
 assert.equal(r.status(),200)
 await page.goto(w+'/sso/start?page=WMS%3Ainventory')
 console.log('SSO',new URL(page.url()).origin)
 const me=await page.request.get(w+'/api/v1/auth/me')
 assert.equal(me.status(),200)
 const board=async()=>{const r=await page.request.get(w+'/api/v1/panels');assert.equal(r.status(),200);return (await r.json()).data.places}
 const before=await board()
 console.log('live locations',before.length)
 const writes=[],errors=[]
 page.on('request',r=>{if(r.url().includes('/api/v1/')&&r.method()!=='GET')writes.push(new URL(r.url()).pathname)})
 page.on('pageerror',e=>errors.push(e.message))
 const click=t=>page.getByText(t,{exact:true}).first().click()
 const wait=(s,t)=>page.locator(s).filter({hasText:t}).first().waitFor()
 for(const silo of [true,false]){
 const route=silo?'silos':'spans', card=silo?'[data-code="SILO-03"]':'.yard-bay[data-span="SP-07"]'
 await page.goto(w+'/#/'+route)
 await wait('.el-alert','尚未接入现场数据')
 await click('模拟演示')
 await click('故障与检修演示')
 await page.locator('.health-lab select').selectOption(silo?'SILO-03-IN':'QC-07')
 assert.equal(await page.locator(silo?'.silo-card':'.yard-bay').count(),silo?40:13)
 await click('模拟故障');await wait(card,'故障')
 await click('开始检修');await wait(card,'检修中')
 if(!silo)await wait(card,'0 / 10')
 await page.screenshot({path:'public-health-'+route+'.png'})
 await click('检修完成');await wait(card,'待复核')
 await click('模拟离线');await wait(card,'状态未知')
 await click('仓储复核');await wait('.health-lab','请先恢复采样')
 await click('恢复采样');await wait(card,'待复核')
 await click('仓储复核');await wait(card,silo?'仓阀正常':'桥吊正常')
 await click('返回实时台账');await wait('.el-alert','尚未接入现场数据')
 console.log(route,'PASS')
 }
 assert.deepEqual(writes,[]);assert.deepEqual(errors,[])
 assert.equal(JSON.stringify(await board()),JSON.stringify(before))
 console.log('no writes, live data unchanged')
 }catch(e){throw e}finally{await b.close()}
}
test().catch(e=>{console.error(e.message.slice(0,400));process.exitCode=1})
