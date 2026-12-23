<script setup lang="ts">
import { computed, ref, onMounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { loadBoard, time, names, states, type Place, type Board, type Mode, type Result } from './board'
import SiloBoard from './SiloBoard.vue'
import SpanBoard from './SpanBoard.vue'
import DetailDrawer from './DetailDrawer.vue'
import TrialDrawer from './TrialDrawer.vue'
import DeviceLab from './DeviceLab.vue'
import './panels.scss'

const route=useRoute(), auth=useAuthStore()
const silo=computed(()=>route.path==='/silos')
const board=ref<Board>(), stamp=ref(''), error=ref(''), busy=ref(false)
const selected=ref(''), keyword=ref(''), history=ref(false)
const devices=ref(false)
const localDevices=computed(()=>import.meta.env.VITE_PANEL_LAB==='1' && import.meta.env.VITE_WMS_JOINT!=='1'
  && ['localhost','127.0.0.1'].includes(location.hostname) && auth.user?.companyCode==='LAB'
  && auth.user.tenant.currentWarehouse.code==='LAB-01' && auth.user.tenant.currentOwner.code==='LAB-A')
function locateDevice(code:string,label:string){
  const p=board.value?.places.find(x=>x.code===code)
  if(p){devices.value=false;show(p,label)}
}
const trial=ref<{mode:Mode;label?:string|undefined}>()
const place=computed(()=>board.value?.places.find(p=>p.code===selected.value))
const modes=computed<Mode[]>(()=>silo.value?['IN','OUT']:['STEEL','MOVE'])
const writable=computed(()=>auth.canWrite('inventory:write'))
function show(p:Place, match=''){ selected.value=p.code;keyword.value=match }
function openTrial(mode:Mode,label?:string){ selected.value='';trial.value={mode,label} }
watch([silo,localDevices],()=>{selected.value='';trial.value=undefined;history.value=false;devices.value=false})
async function refresh(){
  busy.value=true
  try { board.value=await loadBoard(); stamp.value=time(Date.now()); error.value='' }
  catch(e){ error.value=(e as Error).message;board.value=undefined;selected.value='';trial.value=undefined; history.value=false }
  finally { busy.value=false }
}
onMounted(refresh)
const logs=computed(()=>(board.value?.history??[]).map(h=>{
  const x=JSON.parse(h.input)
  const r=JSON.parse(h.result) as Result
  const g=board.value?.goods.find(v=>v.code===x.product)
  const input=h.mode==='SILO_CONFIG'?x.code+' · '+states[x.scenario]+' · 预警 '+x.threshold+' m':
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
        <div class="lab-line"><h1>{{ silo?'筒仓管理':'钢材跨位管理' }}</h1><span class="lab-demo">模拟演示</span><span v-if="!writable" class="lab-pill gray">只读</span></div>
        <div class="lab-sub">WMS 库存余额 · {{ silo?'模拟测点':'单捆标签与示例布局' }}<span v-if="stamp">　更新于 {{ stamp }}</span></div>
      </div>
      <div class="lab-actions">
        <el-button v-if="localDevices && board?.revision" @click="devices=true">设备模拟</el-button>
        <el-button :loading="busy" @click="refresh">刷新</el-button>
        <el-button :disabled="!board?.revision" @click="history=true">试算记录</el-button>
        <template v-if="writable && board?.revision">
          <el-button v-for="(mode,i) in modes" :key="mode" :type="i===0?'primary':'default'" @click="openTrial(mode)">{{ names[mode] }}</el-button>
        </template>
      </div>
    </header>
    <el-alert v-if="error" type="error" :closable="false" :title="error+'，请刷新重试'" />
    <el-skeleton v-else-if="!board" :rows="10" animated />
    <el-empty v-else-if="!board.revision" description="当前仓库与货主下没有演示数据，请切换至 LAB-01 和 LAB-A" />
    <template v-else>
      <DeviceLab v-if="devices && localDevices" :board="board" :writable="writable" :silo="silo" @close="devices=false" @locate="locateDevice" />
      <SiloBoard v-if="silo" :board="board" @show="show" />
      <SpanBoard v-else :board="board" @show="show" />
      <DetailDrawer v-if="place" :key="place.code" :board="board" :p="place" :keyword="keyword" @close="selected=''" @refresh="refresh" @move="openTrial('MOVE',$event)" />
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
