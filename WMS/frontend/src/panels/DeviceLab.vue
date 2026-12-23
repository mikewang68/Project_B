<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, reactive, ref } from 'vue'
import { apiFetch } from '@/api/http'
import { type Board, fmt, time, openSilo, bulk, postPanel } from './board'

const props=defineProps<{board:Board;writable:boolean;silo:boolean}>()
const emit=defineEmits<{close:[];locate:[code:string,label:string]}>()
const kinds=['HAND','BUNDLE','SCALE','SILO'] as const
type Kind=typeof kinds[number]
type Sample={id:string;kind:Kind;time:number;value:string;detail:string;status:'OK'|'HIGH'|'UNKNOWN'|'BAD';location?:string;label?:string}
type Feed={connected:boolean;readings:Sample[]}
const title={HAND:'手持扫码终端',BUNDLE:'钢材捆标签',SCALE:'地磅称重',SILO:'筒仓料位'}
const status={OK:'正常',HIGH:'高料位',UNKNOWN:'未匹配',BAD:'异常'}
const colors={OK:'green',HIGH:'amber',UNKNOWN:'amber',BAD:'red'}
const type=ref<Kind>(props.silo?'SILO':'HAND')
const silos=computed(()=>props.board.places.filter(p=>bulk(p)&&openSilo(p)))
const bundles=computed(()=>props.board.places.flatMap(p=>p.lots.flatMap(l=>l.labels.map(b=>({...b,place:p.code})))))
const initial=bundles.value[0]?.label??'SIM-01-01-01'
const form=reactive({hand:initial,bundle:initial,gross:36120,tare:12000,stable:true,silo:silos.value[0]?.code??'',level:12.6})
const bad=ref(false)
const active=computed(()=>silos.value.find(p=>p.code===form.silo))
const feed=ref<Feed>(), error=ref(''), report=ref(''), sending=ref(false), now=ref(Date.now())
const remaining=ref(0)
let poll:number|undefined, timer:number|undefined, disposed=false, latest=0
const connected=computed(()=>!!feed.value?.connected)
const rows=computed(()=>feed.value?.readings??[])
const newest=(kind:Kind)=>rows.value.find(r=>r.kind===kind)
const stale=(r:Sample)=>now.value-r.time>120000
function stop(){remaining.value=0;window.clearTimeout(timer)}
function close(){disposed=true;stop();window.clearInterval(poll);emit('close')}
onBeforeUnmount(()=>{disposed=true;stop();window.clearInterval(poll)})
async function refresh(){
  const n=++latest
  try {
    const result=await apiFetch<Feed>('/api/v1/panels/devices')
    if(n===latest && !disposed){
      feed.value=result;now.value=Date.now()
      if(!result.connected)stop()
    }
    return result
  } catch(e){
    if(n===latest){feed.value=undefined;error.value='读取失败，请核对本机 MQTT 是否启用。'+(e as Error).message;stop()}
  }
}
onMounted(()=>{void refresh();poll=window.setInterval(()=>{if(!sending.value)void refresh()},3500)})
function choose(k:Kind){if(!sending.value){stop();type.value=k;bad.value=false;report.value='';error.value=''}}
function build(k:Kind,step:number){
  const base={kind:k,badQuality:bad.value&&type.value===k}
  if(k==='HAND'||k==='BUNDLE')return {...base,label:k==='HAND'?form.hand.trim():form.bundle}
  if(k==='SCALE')return {...base,gross:form.gross+step*10,tare:form.tare,stable:form.stable}
  return {...base,silo:form.silo,level:Math.min(30,Math.round((form.level+step*0.2)*100)/100)}
}
async function send(all=false,step=0){
  if(sending.value||disposed||!props.writable||!connected.value)return false
  sending.value=true;error.value='';report.value='正在发送…'
  try {
    const ids=await postPanel<string[]>('devices',(all?kinds:[type.value]).map(k=>build(k,step)))
    report.value='已发送，等待 WMS 接收…'
    for(let i=0;i<8&&!disposed;i++){
      const data=await refresh()
      if(!data)return false
      const found=ids.map(id=>data.readings.find(r=>r.id===id))
      if(found.every(r=>!!r)){
        report.value='WMS 已接收 '+ids.length+' 条'+(all?'':' · '+found[0]!.value)
        return true
      }
      await new Promise(resolve=>window.setTimeout(resolve,350))
    }
    error.value='接收超时，请先核对下方记录。'
  } catch(e){error.value=(e as Error).message}
  finally {sending.value=false}
  report.value=''
  return false
}
async function sequence(){
  remaining.value=6
  async function tick(){
    if(!remaining.value || disposed)return
    if(!await send(false,6-remaining.value)||!remaining.value){stop();return}
    if(--remaining.value>0)timer=window.setTimeout(tick,3000)
  }
  await tick()
}
function locate(r:Sample){if(r.location){stop();emit('locate',r.location,r.label??'')}}
</script>

<template>
  <el-drawer :model-value="true" title="设备模拟" size="min(920px,100%)" append-to-body @close="close">
    <div class="lab devices">
      <div class="lab-between">
        <div class="lab-line"><span class="lab-pill" :class="connected?'green':'gray'"><i class="lab-dot"/> {{ connected?'MQTT 已连接':feed?'MQTT 已断开':'检查连接中' }}</span>
          <b>LAB-01 / LAB-A</b><small>本机模拟 · 不过账</small></div>
        <button class="lab-link" @click="error='';refresh()">刷新接收记录</button>
      </div>
      <div class="device-grid">
        <button v-for="k in kinds" :key="k" class="device" :data-device="k" :aria-pressed="type===k" :disabled="sending" @click="choose(k)">
          <div class="lab-between"><b>{{title[k]}}</b>
            <svg viewBox="0 0 24 24" width="23" height="23" stroke="currentColor" stroke-width="1.65" fill="none" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true">
              <path v-if="k==='HAND'" d="M3 8V3h5 M16 3h5v5 M3 16v5h5 M16 21h5v-5 M6 8v8 M10 8v8 M13 8v8 M18 8v8 M3 12h18"/>
              <g v-else-if="k==='BUNDLE'"><path d="M3 4h10l9 9-9 9-10-10Z"/><circle cx="8" cy="9" r="1.6"/><path d="m12 16 4-4m-2 6 4-4"/></g>
              <path v-else-if="k==='SCALE'" d="M2 19h20v2H2z M4 16l2-9h12l2 9z M9 7a3 3 0 0 1 6 0 M12 14l2-3"/>
              <path v-else d="M6 6l6-4 6 4v10l-5 4v2h-2v-2l-5-4zM6 7h12M6 13h12M6 16v6m12-6v6"/>
            </svg>
          </div>
          <template v-for="r in [newest(k)]" :key="r?.id??k">
            <template v-if="r"><strong>{{r.value}}</strong>
              <small><span class="lab-pill" :class="colors[r.status]">{{status[r.status]}}</span> {{stale(r)?'历史读数':time(r.time).slice(-8)}}</small>
            </template>
            <template v-else><strong>—</strong><small>暂无读数</small></template>
          </template>
        </button>
      </div>
      <section class="lab-surface">
        <div class="lab-between"><h2>{{title[type]}}</h2><small>SIM-LAB-{{type}} · QoS 1</small></div>
        <form v-if="writable" @submit.prevent="send()">
          <fieldset class="fields" :disabled="sending||!!remaining">
            <template v-if="type==='HAND'">
              <label>扫码内容<input v-model="form.hand" aria-label="扫码内容" maxlength="96" required /></label>
              <button type="button" class="lab-link" @click="form.hand=form.bundle">使用所选捆标签</button>
            </template>
            <template v-if="type==='BUNDLE'">
              <label>在库钢材捆<select v-model="form.bundle" aria-label="在库钢材捆"><option v-for="b in bundles" :key="b.label" :value="b.label">{{b.label}} · {{b.place}} · {{fmt(b.kg)}} kg</option></select></label>
            </template>
            <template v-if="type==='SCALE'">
              <label>毛重 kg<input v-model.number="form.gross" aria-label="毛重" type="number" required min="1" max="200000"/></label>
              <label>皮重 kg<input v-model.number="form.tare" aria-label="皮重" type="number" required min="1" max="199999"/></label>
              <label>稳定状态<select v-model="form.stable" aria-label="稳定状态"><option :value="true">稳定</option><option :value="false">未稳定</option></select></label>
              <b>净重 {{form.gross>form.tare?fmt((form.gross-form.tare)/1000)+' t':'无效'}}</b>
            </template>
            <template v-if="type==='SILO'">
              <label>一期仓号<select v-model="form.silo" aria-label="一期仓号"><option v-for="p in silos" :key="p.code">{{p.code}}</option></select></label>
              <label>实时料位 m<input v-model.number="form.level" aria-label="实时料位" type="number" min="0" max="30" step="0.01" required/></label>
              <span>预警线 {{active?.threshold}} m</span>
              <button type="button" class="lab-link" @click="form.level=Math.min(30,(active?.threshold??27)+0.5)">模拟高料位</button>
            </template>
            <label class="quality"><input v-model="bad" type="checkbox" />模拟质量异常</label>
          </fieldset>
          <p class="lab-sub">只写设备接收记录，保留原库存和试算参数。{{type==='SILO'?'连续采样每次增高 0.2 m，上限 30 m。':type==='SCALE'?'连续采样每次增加毛重 10 kg。':'点击记录中的货位可定位钢材。'}}</p>
          <div class="lab-actions">
            <el-button type="primary" :loading="sending&&!remaining" :disabled="!connected||!!remaining" native-type="submit">发送当前读数</el-button>
            <el-button :disabled="!connected||!!remaining||sending" @click="send(true)">四类各发一条</el-button>
            <el-button v-if="remaining" @click="stop">停止采样（剩 {{remaining}} 次）</el-button>
            <el-button v-else-if="type==='SCALE'||type==='SILO'" :disabled="!connected||sending" @click="sequence">连续采样 6 次</el-button>
            <span class="result" role="status">{{report}}</span>
          </div>
        </form>
        <p v-else class="lab-sub">只读账号仅可查看接收记录。</p>
        <el-alert v-if="error" type="error" :closable="false" :title="error"/>
      </section>
      <div class="lab-between"><h2>WMS 接收记录</h2><small>各设备最近 10 条 · 点击展开事件编号</small></div>
      <div v-if="rows.length" class="timeline">
        <details v-for="r in rows" :key="r.id" :data-kind="r.kind">
          <summary><time :title="time(r.time)">{{time(r.time).slice(5)}}</time><b>{{title[r.kind]}}</b>
            <span class="lab-pill" :class="colors[r.status]">{{status[r.status]}}</span>
            <strong>{{r.value}}</strong><span>{{r.detail}}</span>
            <button v-if="r.location" class="lab-link" @click.stop.prevent="locate(r)">查看{{r.kind==='SILO'?'仓卡':'货位'}}</button>
          </summary>
          <code>{{r.id}}</code>
        </details>
      </div>
      <el-empty v-else :image-size="60" description="暂无接收记录"/>
    </div>
  </el-drawer>
</template>

<style scoped lang="scss">
.devices{gap:18px}
.device-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}
.lab button.device{display:flex;flex-direction:column;gap:14px;text-align:left;border:1px solid var(--line);border-radius:12px;padding:14px;min-width:0;
  .lab-between{width:100%;gap:0}svg{color:var(--brand)}strong{font-size:18px;max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
  &[aria-pressed=true]{background:var(--shade);border-color:var(--brand);box-shadow:inset 0 0 0 1px var(--brand)}
  small{display:flex;gap:6px;align-items:center;flex-wrap:wrap}
}
.fields{display:flex;flex-wrap:wrap;align-items:end;gap:14px;margin:18px 0 12px;
  label{display:grid;gap:5px;max-width:100%}input[type=number]{width:115px}
  label.quality{display:flex;align-items:center;margin-left:auto}
  .quality,b,button,span{line-height:34px}
}
.lab-actions,.el-alert{margin-top:16px}.result{color:var(--brand);font-size:13px}
.timeline{border-top:1px solid var(--line);font-size:13px;
  details{border-bottom:1px solid var(--line);padding:12px 0}
  summary{display:grid;grid-template-columns:102px 90px 62px minmax(94px,1fr) 2fr auto;align-items:center;gap:8px;cursor:pointer;overflow-wrap:anywhere}
  time,code{font-size:12px;color:var(--muted)} code{display:block;overflow-wrap:anywhere;margin-top:10px}
  .lab-pill{justify-self:start}
}
@media(max-width:740px){
  .device-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
  .lab button.device{padding:10px;gap:8px;strong{font-size:14px}svg{width:18px}}
  .fields label.quality{margin-left:0}
  .timeline summary{grid-template-columns:1fr 1fr auto;strong{grid-column:span 2}span:not(.lab-pill){grid-row:3;grid-column:span 3}}
}
</style>
