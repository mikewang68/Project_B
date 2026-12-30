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
  await p.getByText('详情',{exact:true}).last().click()
  const download=p.waitForEvent('download')
  await p.getByText('导出逐捆收货对账 CSV',{exact:true}).click()
  const csv=fs.readFileSync(await (await download).path(),'utf8')
  assert.equal(csv.trim().split(/\r?\n/).length,6)
  console.log('PASS Chrome partial receipt export: header + 5 labels')
  await p.getByText('收货',{exact:true}).last().click()
  await p.getByText('逐捆登记',{exact:false}).first().waitFor()
  assert.equal(await p.getByPlaceholder(/TAG-001/).count(),1)
  await p.getByText('确认收货',{exact:true}).click()
  await p.getByText(/每捆一行，填写唯一标签/).waitFor()
  console.log('PASS Chrome operator login, bundle entry and incomplete data rejection')
 } finally{await b.close()}
}
main().catch(e=>{console.error(e.message.slice(0,450));process.exitCode=1})
