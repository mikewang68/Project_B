<script setup lang="ts">
import { computed, ref, onMounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { loadBoard, time, names, states, bulk, type Place, type Board, type Mode, type Result } from './board'
import { locationMatchTokens, parseDtsQuery } from '@/utils/dtsDeepLink'
import SysPreview from './SysPreview.vue'
import SiloBoard from './SiloBoard.vue'
import {flows,type Flow} from './spanLayout'
import {siloDemo} from './siloDemo'
import {steelDemo} from './steelDemo'
import SpanBoard from './SpanBoard.vue'
import DetailDrawer from './DetailDrawer.vue'
import TrialDrawer from './TrialDrawer.vue'
import DeviceLab from './DeviceLab.vue'
import './panels.scss'
import HealthPanel from './HealthPanel.vue'
const health=ref<Record<string,string>>()

const route=useRoute(), router=useRouter(), auth=useAuthStore()
const silo=computed(()=>route.path==='/silos')
const board=ref<Board>(), stamp=ref(''), error=ref(''), busy=ref(false)
const selected=ref(''), keyword=ref(''), history=ref(false)
const devices=ref(false)
const isLive=computed(()=>import.meta.env.VITE_WMS_SHARED==='1' || !!board.value?.liveMode)
const dtsContext=computed(()=>parseDtsQuery(route.query as Record<string,unknown>))
const hasDtsBanner=computed(()=>dtsContext.value.fromDts || !!dtsContext.value.locationCode || !!dtsContext.value.exceptionId || !!dtsContext.value.taskId)
const localDevices=computed(()=>!isLive.value && import.meta.env.VITE_PANEL_LAB==='1' && import.meta.env.VITE_WMS_JOINT!=='1'
  && ['localhost','127.0.0.1'].includes(location.hostname) && auth.user?.companyCode==='LAB'
  && auth.user.tenant.currentWarehouse.code==='LAB-01' && auth.user.tenant.currentOwner.code==='LAB-A')
function locateDevice(code:string,label:string){
  const p=board.value?.places.find(x=>x.code===code)
  if(p){devices.value=false;show(p,label)}
}
function applyRouteDeepLink(){
  const target=dtsContext.value.locationCode
  if(!target || !board.value?.places.length) return
  const tokens=locationMatchTokens(target)
  const candidates=board.value.places.filter(p=>silo.value ? bulk(p) : !bulk(p))
  const exact=candidates.find(p=>tokens.includes(p.code.toUpperCase()))
    ?? candidates.find(p=>tokens.includes(p.area.toUpperCase()))
  if(exact) show(exact, dtsContext.value.batchNo)
}
function clearDtsLink(){
  selected.value=''
  keyword.value=''
  void router.replace({ path: route.path })
}
const trial=ref<{mode:Mode;label?:string|undefined}>()
const preview=ref<Board>()
const target=ref<Board>()
watch([silo,board,dtsContext],()=>{target.value=undefined})
function inspect(data:Board|undefined){
  selected.value='';keyword.value='';target.value=data
}
function toggleDemo(){
  selected.value='';keyword.value=''
  health.value=undefined
  preview.value=preview.value?undefined:silo.value?siloDemo():steelDemo()
}
function reloadSpans(){preview.value=steelDemo()}
watch([silo,dtsContext,board],()=>{preview.value=undefined})
const place=computed(()=>(target.value??preview.value??board.value)?.places.find(p=>p.code===selected.value))
const modes=computed<Mode[]>(()=>silo.value?['IN','OUT']:['STEEL','MOVE'])
const writable=computed(()=>!isLive.value && auth.canWrite('inventory:write'))
function show(p:Place, match=''){ selected.value=p.code;keyword.value=match }
function openTrial(mode:Mode,label?:string){ selected.value='';trial.value={mode,label} }
watch([silo,localDevices],()=>{selected.value='';trial.value=undefined;history.value=false;devices.value=false;applyRouteDeepLink()})
watch(dtsContext,async (next, prev)=>{
  if(next.warehouseCode && next.warehouseCode !== prev?.warehouseCode){
    await refresh()
    return
  }
  applyRouteDeepLink()
})
async function switchToWarehouseIfAvailable(code:string):Promise<boolean>{
  const tenant=auth.user?.tenant
  if(!tenant || !code || tenant.currentWarehouse.code===code) return false
  if(!tenant.warehouses.some(w=>w.code===code)) return false
  try {
    await auth.selectTenant(code, tenant.currentOwner.code)
    return true
  } catch {
    return false
  }
}
async function refresh(){
  busy.value=true
  try {
    if(dtsContext.value.warehouseCode){
      await switchToWarehouseIfAvailable(dtsContext.value.warehouseCode)
    }
    let data=await loadBoard()
    if(!data.revision && isLive.value && (dtsContext.value.fromDts || dtsContext.value.locationCode)
      && !dtsContext.value.warehouseCode && await switchToWarehouseIfAvailable('default')){
      data=await loadBoard()
    }
    board.value=data
    stamp.value=time(Date.now())
    error.value=''
    applyRouteDeepLink()
  }
  catch(e){ error.value=(e as Error).message;board.value=undefined;selected.value='';trial.value=undefined; history.value=false }
  finally { busy.value=false }
}
onMounted(refresh)
const logs=computed(()=>(board.value?.history??[]).map(h=>{
  const x=JSON.parse(h.input)
  const r=JSON.parse(h.result) as Result
  const g=board.value?.goods.find(v=>v.code===x.product)
  const input=h.mode==='SPAN_LAYOUT'?[x.area,x.count+' 位',x.columns+' 列',flows[x.flow as Flow],
      x.remove.length?'撤下 '+x.remove.join('、'):''].filter(Boolean).join(' · '):
    h.mode==='SILO_CONFIG'?x.code+' · '+states[x.scenario]+' · 预警 '+x.threshold+' m':
    h.mode==='STEEL_CONFIG'?[x.code,x.limitKg+' kg',x.material||'不限品种',x.locked?'锁定':'未锁定',x.isolated?'跨隔离':'未隔离'].join(' · '):
    h.mode==='MOVE'?x.label+' → '+x.target:[g?.name,g?.spec,x.batch,x.trip,x.quantity+(h.mode==='STEEL'?' 捆':' t'),x.weight&&x.weight+' kg',x.pairOnly?'双仓场景':''].filter(Boolean).join(' · ')
  const first=r.options?.[0]
  return {...h,input,summary:!first?'已保存':first.ok?first.code+' · '+first.reason:h.mode==='MOVE'?first.reason:'无合适仓位',options:r.options}
}))
</script>
<template>
  <div class="lab">
    <header class="lab-head">
      <div>
        <div class="lab-line"><h1>{{ silo?'筒仓管理':'钢材跨位管理' }}</h1><span class="lab-demo">{{ target?'SYS 预览':isLive&&!preview?'实时台账':'模拟演示' }}</span><span v-if="!writable && !preview" class="lab-pill gray">只读</span></div>
        <div v-if="target" class="lab-sub">目标布局使用模拟库存，仅供核对</div>
        <div v-else-if="preview" class="lab-sub">模拟库存与布局 · 修改仅保留在当前浏览器标签页，不影响共享台账</div>
        <div v-else class="lab-sub">WMS 库存余额 · {{ isLive?(silo?'账面容量与料位状态（未接物理测点时留空）':'桥吊与在库明细'):(silo?'模拟测点':'单捆标签与示例布局') }}<span v-if="stamp">　更新于 {{ stamp }}</span></div>
      </div>
      <div v-if="!target" class="lab-actions">
        <RouterLink to="/inventory" class="el-button">库存中心</RouterLink>
        <el-button v-if="localDevices && board?.revision" @click="devices=true">设备模拟</el-button>
        <el-button v-if="isLive && board" type="primary" @click="toggleDemo">{{ preview?'返回实时台账':'模拟演示' }}</el-button>
        <el-button v-if="!preview" :loading="busy" @click="refresh">刷新</el-button>
        <el-button v-if="!isLive" :disabled="!board?.revision" @click="history=true">试算记录</el-button>
        <template v-if="writable && board?.revision">
          <el-button v-for="(mode,i) in modes" :key="mode" :type="i===0?'primary':'default'" @click="openTrial(mode)">{{ names[mode] }}</el-button>
        </template>
      </div>
    </header>
    <el-alert v-if="hasDtsBanner && !preview" type="info" show-icon :closable="false"
      :title="`来自数字孪生（DTS）联查定位：${[dtsContext.locationCode && '库位 ' + dtsContext.locationCode, dtsContext.batchNo && '批次 ' + dtsContext.batchNo, dtsContext.taskId && '任务 ' + dtsContext.taskId, dtsContext.exceptionId && '异常 ' + dtsContext.exceptionId].filter(Boolean).join(' · ') || '已打开看板'}`">
      <template #default><el-button link type="primary" size="small" @click="clearDtsLink">清除定位筛选</el-button></template>
    </el-alert>
    <el-alert v-if="error" type="error" :closable="false" :title="error+'，请刷新重试'" />
    <el-skeleton v-else-if="!board" :rows="10" animated />
    <el-empty v-else-if="!board.revision && !preview" :description="isLive?'当前仓库尚未配置筒仓或钢材跨库位，请切换至含一期库位的仓库':'当前仓库与货主下没有演示数据，请切换至 LAB-01 和 LAB-A'" />
    <template v-else>
      <SysPreview v-if="!silo && !preview" :board="board" :active="!!target" @inspect="inspect" @applied="refresh" />
      <DeviceLab v-if="devices && localDevices && !target" :board="board" :writable="writable" :silo="silo" @close="devices=false" @locate="locateDevice" />
      <HealthPanel v-if="localDevices && !target && !preview" :silo="silo" :writable="writable" @update="health=$event" />
      <HealthPanel v-if="preview" browser :silo="silo" writable @update="health=$event" />
      <el-alert v-else-if="isLive && !target" :closable="false" type="info" title="设备健康 · 尚未接入现场数据，点击「模拟演示」体验故障和检修流程" />
      <SiloBoard v-if="silo" :health="localDevices||preview?health:undefined" :board="preview??board" :initial-query="dtsContext.locationCode" @show="show" />
      <SpanBoard v-else-if="target" :board="target" @show="show" />
      <SpanBoard v-else-if="preview" :board="preview" :health="health" editable @refresh="reloadSpans" @show="show" />
      <SpanBoard v-else :health="localDevices?health:undefined" :board="board" :editable="localDevices && auth.canWrite('master:write')" @refresh="refresh" :initial-span="dtsContext.locationCode" :initial-query="dtsContext.batchNo" @show="show" />
      <DetailDrawer v-if="place" :key="place.code" :board="target??preview??board" :p="place" :keyword="keyword" :live-mode="isLive" @close="selected=''" @refresh="refresh" @move="openTrial('MOVE',$event)" />
      <TrialDrawer v-if="trial" :board="board" :mode="trial.mode" :label="trial.label" @refresh="refresh" @close="trial=undefined" />
      <el-drawer v-model="history" size="min(600px,100%)" title="试算记录" append-to-body>
        <div class="lab lab-drawer">
          <p class="lab-sub">当前仓库与货主最近 30 次试算及配置，按保存时间倒序。</p>
          <el-empty v-if="!logs.length" description="暂无操作记录" />
          <article v-for="h in logs" :key="h.id" class="lab-log">
            <div class="lab-between"><b>{{ names[h.mode] }}</b><small>{{ h.who }} · {{ time(h.time) }}</small></div>
            <div>{{ h.input }}</div><strong>{{ h.summary }}</strong>
            <details v-if="h.options"><summary>查看当时的校验结果</summary>
              <div v-for="o in h.options" :key="o.code" class="lab-between"><span>{{ o.code }}</span><span>{{ o.reason }}</span></div>
            </details>
          </article>
        </div>
      </el-drawer>
    </template>
  </div>
</template>
