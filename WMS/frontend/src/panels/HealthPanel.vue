<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { apiFetch } from '@/api/http'
import { postPanel } from './board'

type Notice={eventId:string;assetCode:string;faultId:string;version:number;type:string;occurredAt:string;evidence:string}
type Device={asset:{code:string;group:string;name:string};sample:{online:boolean;occupied:boolean;quality:string;sampledAt:string;validUntil:string};restriction:string;active:Notice[]}
type Snapshot={devices:Device[];recent:{event:Notice;result:string;acceptedAt:string}[]}
const props=defineProps<{silo:boolean;writable:boolean;browser?:boolean}>()
const emit=defineEmits<{update:[values:Record<string,string> ]}>()
const data=ref<Snapshot>(), expanded=ref(false),busy=ref(false),error=ref(''), offline=ref(false)
const selected=ref('')
const matches=(code:string)=>props.silo===code.startsWith('SILO-')
const devices=computed(()=>data.value?.devices.filter(d=>matches(d.asset.code))??[])
const blocked=computed(()=>devices.value.filter(d=>d.restriction))
const current=computed(()=>devices.value.find(d=>d.asset.code===selected.value))
const recent=computed(()=>data.value?.recent.filter(r=>matches(r.event.assetCode)).slice(0,4))
watch(()=>props.silo,()=>{selected.value=props.silo?'SILO-03':'QC-07';error.value=''}, {immediate:true})
const next:Record<string,string>={FAULT:'MAINTENANCE',MAINTENANCE:'RECOVERED',RECOVERED:'RECHECK'}
const labels:Record<string,string>={FAULT:'模拟故障',MAINTENANCE:'开始检修',RECOVERED:'检修完成',RECHECK:'仓储复核',NORMAL:'恢复采样',STALE:'模拟过期',OCCUPIED:'模拟占用',OFFLINE:'模拟离线'}
// Shared deployments never post simulated device events to the operational API.
const faults=new Map<string,Notice>()
const signals=new Map<string,string>()
const history:Snapshot['recent']=[]
function simulation():Snapshot {
  const devices:Device[]=[]
  const now=Date.now()
  function add(code:string,group:string,name:string){
    const signal=signals.get(code), fault=faults.get(code)
    const online=signal!=='OFFLINE', occupied=signal==='OCCUPIED', stale=signal==='STALE'
    const t=now-(stale?90000:0)
    const restriction=!online||stale?'状态未知':occupied?'占用':fault?.type==='FAULT'?'故障':
      fault?.type==='MAINTENANCE'?'检修中':fault?'待复核':''
    devices.push({asset:{code,group,name},active:fault?[fault]:[],restriction,
      sample:{online,occupied,quality:stale?'STALE':'GOOD',sampledAt:new Date(t).toISOString(),validUntil:new Date(t+30000).toISOString()}})
  }
  for(let i=1;i<=(props.silo?40:13);i++){
    const n=String(i).padStart(2,'0'), id='SILO-'+n
    if(props.silo){add(id,id,'仓体');add(id+'-IN',id,'进料阀');add(id+'-OUT',id,'出料阀')}
    else add('QC-'+n,'SP-'+n,'桥吊')
  }
  return {devices,recent:history.slice()}
}
function simulate(type:string,id:string){
  const assetCode=selected.value, old=faults.get(assetCode), occurredAt=new Date().toISOString()
  const event={assetCode,type,eventId:id,faultId:old?.faultId??id,version:(old?.version??0)+1,occurredAt,evidence:'模拟'}
  if(['NORMAL','OCCUPIED','OFFLINE','STALE'].includes(type))signals.set(assetCode,type)
  else {
    if(type!==(old?next[old.type]:'FAULT'))throw Error('请按顺序处理故障')
    if(type==='RECHECK'){
      if(current.value?.restriction!=='待复核')throw Error('设备仍受限，请先恢复采样')
      faults.delete(assetCode)
    }else faults.set(assetCode,event)
  }
  history.unshift({event,acceptedAt:occurredAt,result:simulation().devices.find(d=>d.asset.code===assetCode)?.restriction||'正常'})
  history.splice(10)
}
let request=0,timer:number
async function refresh(){
  const ticket=++request
  try{
    const snapshot=props.browser?simulation():await apiFetch<Snapshot>('/api/v1/panels/health')
    if(ticket!==request)return
    data.value=snapshot
    offline.value=false
    const map:Record<string,string>={}
    for(const d of snapshot.devices){
      const key=d.asset.group
      map[key]??=''
      if(d.restriction)map[key]+=(map[key]?' · ':'')+d.asset.name+d.restriction
    }
    emit('update',map)
  }catch{
    if(ticket!==request)return
    offline.value=true
    emit('update',Object.fromEntries(Array.from({length:40},(_,i)=>['SILO-'+String(i+1).padStart(2,'0'),'状态未知'])
      .concat(Array.from({length:13},(_,i)=>['SP-'+String(i+1).padStart(2,'0'),'状态未知']))))
  }
}
async function act(type:string,prior?:Notice){
  if(busy.value||!current.value)return
  busy.value=true
  error.value=''
  const id=crypto.randomUUID()
  try{
    if(props.browser)simulate(type,id)
    else await postPanel(type==='RECHECK'?'health/recheck':type==='FAULT'||prior?'health/events':'health/signals',
      {eventId:id,assetCode:selected.value,faultId:prior?.faultId??id,version:(prior?.version??0)+1,
       occurredAt:new Date().toISOString(),type,evidence:'本机模拟 · '+labels[type]+' · '+id})
  }catch(e){error.value=(e as Error).message}
  finally{await refresh();busy.value=false}
}
onMounted(()=>{refresh();timer=window.setInterval(()=>{if(!busy.value)refresh()},10000)})
onUnmounted(()=>{request++;clearInterval(timer)})
</script>
<template>
  <section class="health-lab">
    <div class="health-line">
      <strong>设备健康</strong><span>{{browser?'当前标签页模拟':'本机模拟'}}</span>
      <span v-if="offline" class="risk">查询失败，状态未知</span>
      <template v-else-if="data">
        <span>{{ silo?'仓体及进出料阀':'桥吊' }} · {{ devices.length }} 个测点</span>
        <b :class="{risk:blocked.length}">{{ blocked.length?'模拟受限 '+blocked.length:'模拟信号正常' }}</b>
        <button v-for="d in blocked.slice(0,3)" :key="d.asset.code" class="risk" @click="selected=d.asset.code;expanded=true">{{ d.asset.code }} · {{ d.restriction }}</button>
      </template>
      <button class="toggle" @click="expanded=!expanded">{{ expanded?'收起':writable?'故障与检修演示':'查看设备' }}</button>
    </div>
    <template v-if="expanded && !offline">
      <div class="health-line controls">
        <select v-model="selected" aria-label="选择设备" :disabled="busy" @change="error=''">
          <option v-for="d in devices" :key="d.asset.code" :value="d.asset.code">{{ d.asset.code }} · {{ d.asset.name }} {{ d.restriction }}</option>
        </select>
        <template v-if="current">
          <b :class="{risk:current.restriction}">{{ current.restriction||'正常' }}</b>
          <span>EX07 采样 · {{ new Date(current.sample.sampledAt).toLocaleTimeString() }} · {{ !current.sample.online?'离线':current.sample.occupied?'占用':current.sample.quality==='GOOD'?'数据有效':'已过期' }}</span>
          <template v-if="writable">
            <button v-if="!current.active.length" :disabled="busy" @click="act('FAULT')">模拟故障</button>
            <button v-for="a in current.active" :key="a.faultId" :disabled="busy" @click="act(next[a.type]!,a)">{{ labels[next[a.type]!] }}</button>
            <button v-for="s in ['OCCUPIED','OFFLINE','STALE','NORMAL']" :key="s" :disabled="busy" @click="act(s)">{{ labels[s] }}</button>
          </template>
        </template>
      </div>
      <div v-if="error" class="risk" role="alert">{{ error }}</div>
      <p>{{ silo?'仓体受限影响进出仓，阀门按方向限制。':'桥吊受限时整跨暂停参与试算。' }}检修完成后需仓储复核，原有现场故障及业务锁定独立保留。{{ browser?'退出演示后清空设备记录。':'重启本机服务后清空模拟记录。' }}</p>
      <div class="health-line"><span v-for="r in recent" :key="r.event.eventId" :title="r.event.evidence">{{ new Date(r.acceptedAt).toLocaleTimeString() }} {{ r.event.assetCode }} · {{ labels[r.event.type] }} / {{ r.result }}</span></div>
    </template>
  </section>
</template>
<style scoped>
.health-lab{background:white;border:1px solid #dce5ef;border-radius:10px;padding:10px 16px;color:#536780;font-size:13px;margin-bottom:14px}
.health-line{display:flex;align-items:center;gap:8px 14px;flex-wrap:wrap}
strong{color:#223958;font-size:15px}
b{color:#08785f}
.health-lab button,.health-lab select{border:1px solid #cdddec;color:#215996;padding:6px 10px;background:#f5f9ff;cursor:pointer;border-radius:6px;font:inherit}
.health-lab button:hover{background:#e0efff}
.toggle{margin-left:auto}
.controls{margin:10px 0;padding-top:12px;border-top:1px solid #e2eaf2}
.health-lab .risk{color:#b53f21}
p{margin:8px 0;line-height:1.65}
</style>
