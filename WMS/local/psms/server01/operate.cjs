const {chromium}=require(process.env.NODE_LIB+'/playwright')
const fs=require('fs')
const assert=require('node:assert/strict')
async function main(){
 const pass=fs.readFileSync(process.argv[2]+'/private/connect.env','utf8').split(/\r?\n/)[0].split('=')[1]
 const b=await chromium.launch({channel:'chrome',headless:true,args:['--no-proxy-server']})
 const p=await b.newPage()
 p.setDefaultTimeout(9000)
 try{
  await p.goto('http://127.0.0.1:18086/#/login?redirect=/stockin')
  for(const [field,value] of Object.entries({organization:'LAB',username:'operator','current-password':pass}))
    await p.locator('input[autocomplete="'+field+'"]').fill(value)
  await p.locator('button.login-submit').click()
  const [folder,action,task]=process.argv.slice(2)
  const pick=async (label,pattern)=>{
    await p.getByRole('combobox',{name:label,exact:true}).click()
    await p.locator('.el-select-dropdown__item:visible').filter({hasText:pattern}).first().click()
  }
  const audit=p.getByRole('region',{name:'01 跨收货对账'})
  if(action==='confirm'){
    await p.getByText('分配并确认',{exact:true}).first().click()
    await pick('负责人',/operator/)
    await pick('计划库位 01',/01-03/)
    await p.getByText('保存并确认仓库',{exact:true}).click()
    await audit.getByText('0 / 12 捆',{exact:true}).waitFor()
    console.log('PASS Chrome warehouse confirmation at 01-03')
    return
  }
  await p.getByText('入库单 / 收货',{exact:true}).first().click()
  await audit.getByText(task,{exact:false}).waitFor()
  await p.getByText('收货',{exact:true}).last().click()
  const end=Number(action),start=end===5?1:6
  const rows=[]
  for(let i=start;i<=end;i++)rows.push([task+'-'+i,1997+2*i,'TEST-'+i].join(','))
  await p.getByPlaceholder(/TAG-001/).fill(rows.join('\n'))
  const sent=p.waitForResponse(r=>r.request().method()==='POST' && r.url().endsWith('/receipts'))
  await p.getByText('确认收货',{exact:true}).click()
  const receipt=await sent
  assert.equal(receipt.status(),200)
  fs.writeFileSync(folder+'/browser-body.json',receipt.request().postData())
  await audit.getByText(end+' / 12 捆',{exact:true}).waitFor()
  if(end===12){
    for(let i=0;i<12 && !await audit.getByText('收齐且回调已确认').isVisible();i++){
      await audit.getByText('刷新对账').click()
      await p.waitForTimeout(400)
    }
    await audit.getByText('收齐且回调已确认').waitFor()
    await p.locator('.el-overlay:has(.el-dialog):visible').first().waitFor({state:'hidden'})
    await p.waitForTimeout(400)
    await audit.screenshot({path:'.run/stage2-audit.png'})
  }
  console.log('PASS Chrome warehouse receipt, cumulative',end)
 } catch(e){
  console.error('UI', (await p.locator('body').innerText()).slice(-380))
  throw e
 } finally{await b.close()}
}
main().catch(e=>{console.error(e.message.slice(0,450));process.exitCode=1})
