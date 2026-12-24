<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { type Board, type Mode, type Result, names, postPanel, bulk, qty, known, fmt, usable } from './board'
const props=defineProps<{board:Board;mode:Mode;label?:string|undefined}>()
const emit=defineEmits<{close:[];refresh:[]}>()
const mode=props.mode, silo=mode==='IN'||mode==='OUT'
const type=ref('螺纹钢')
const form=reactive({product:silo?'ASH':mode==='STEEL'?'R16':'',batch:mode==='STEEL'?'PC-DEMO-01':'',
  quantity:silo?'25':mode==='STEEL'?'2':'',weight:mode==='STEEL'?'4000':'',trip:mode==='OUT'?'TC-001':'',
  label:mode==='MOVE'?(props.label||'SIM-01-01-01'):'',target:mode==='MOVE'?(props.board.places.find(p=>usable(p)&&!qty(p))?.code??''):'',pairOnly:false})
const result=ref<Result>(), error=ref(''), waiting=ref(false), filter=ref('')
const goods=computed(()=>props.board.goods.filter(g=>silo?['CEM','ASH'].includes(g.code):g.name===type.value))
const targets=computed(()=>props.board.places.filter(p=>!bulk(p)))
const source=computed(()=>targets.value.find(p=>p.lots.some(l=>l.labels.some(b=>b.label.toLowerCase()===form.label.toLowerCase()))))
const changes=computed(()=>targets.value.filter(p=>[result.value?.source,result.value?.target].includes(p.code))
 .map(p=>({p,change:p.code===result.value?.source?-1:1})).sort((a,b)=>a.change-b.change))
const eligible=computed(()=>result.value?.options.filter(o=>o.ok)??[])
const rejected=computed(()=>result.value?.options.filter(o=>!o.ok)??[])
const options=computed(()=>{
  const rows=result.value?.options.filter(o=>o.code.toLowerCase().includes(filter.value.toLowerCase())||o.reason.includes(filter.value))??[]
  if(form.pairOnly)rows.sort((a,b)=>Number(a.reason==='不在双仓演示范围')-Number(b.reason==='不在双仓演示范围'))
  return rows
})
watch(form,()=>{result.value=undefined;error.value='';filter.value=''})
function pair(){
  if(form.pairOnly){form.product='ASH';form.quantity='25'}
}
async function run(){
  if(waiting.value)return
  result.value=undefined;error.value='';waiting.value=true;filter.value=''
  try{
    result.value=await postPanel<Result>('trial',{mode,...form,revision:props.board.revision})
    emit('refresh')
  }catch(e){error.value=(e as Error).message}
  finally{waiting.value=false}
}
</script>
<template>
  <el-drawer :model-value="true" size="min(570px,100%)" append-to-body @close="emit('close')" :title="names[mode]">
    <div class="lab lab-drawer">
      <p class="lab-info">模拟演示 · 仅保存校验结果，不锁定仓位、不改库存、不发送设备指令。</p>
      <form @submit.prevent="run">
        <fieldset class="lab-form" :disabled="waiting">
          <template v-if="mode==='MOVE'">
            <label>单捆标签<input v-model.trim="form.label" maxlength="64" /></label>
            <label>目标货位<select v-model="form.target" required><option value="" disabled>请选择目标货位</option><option v-for="p in targets" :key="p.code" :value="p.code">{{ p.code }} · {{ names[p.kind] }}</option></select></label>
          </template>
          <template v-else>
            <label v-if="!silo">品种<select v-model="type" @change="form.product=type==='盘条'?'W08':'R16'"><option>螺纹钢</option><option>盘条</option></select></label>
            <label>{{ silo?'料种':'规格' }}<select v-model="form.product"><option v-for="g in goods" :key="g.code" :value="g.code">{{ silo?g.name:g.spec }}</option></select></label>
            <label>{{ silo?'计划吨数（t）':'捆数' }}<input v-model.trim="form.quantity" inputmode="decimal" /></label>
            <label v-if="mode==='OUT'">车辆趟次<input v-model.trim="form.trip" maxlength="64" /></label>
            <template v-if="!silo">
              <label>批次<input v-model.trim="form.batch" maxlength="64" /></label>
              <label>总实重（kg）<input v-model.trim="form.weight" inputmode="decimal" /></label>
            </template>
          </template>
        </fieldset>
        <label v-if="mode==='OUT'" class="lab-check"><input v-model="form.pairOnly" type="checkbox" :disabled="waiting" @change="pair">仅用 39、40 号仓演示（各 15 t 粉煤灰）</label>
        <p class="lab-hint" v-if="mode==='MOVE'">{{ source?'当前货位 '+source.code+' · '+source.area+' 跨':'未定位到在库标签' }}</p>
        <p class="lab-hint" v-else>{{ mode==='OUT'?'要求单仓一次满足整趟需求，禁止拼仓。':silo?'优先空仓，其次同料种且余量充足的筒仓。':'优先同型号同规格集中存放，其次匹配的空位。' }}</p>
        <el-button type="primary" :loading="waiting" native-type="submit">{{ mode==='MOVE'?'开始预检':'开始试算' }}</el-button>
      </form>
      <p class="lab-error" v-if="error" role="alert">{{ error }}</p>
      <section v-if="result" class="lab-result" aria-live="polite">
        <div class="lab-outcome" :class="eligible.length?'green':'red'">
          <template v-if="mode==='MOVE'">
            <strong>{{ result.source }} → {{ result.target }} · {{ eligible.length?'预检通过':'预检未通过' }}</strong>
            <div>{{ result.options[0]?.reason }}</div>
          </template>
          <template v-else-if="eligible.length"><strong>建议{{ mode==='IN'?'入仓':mode==='OUT'?'发料仓':'货位' }}　{{ eligible[0]?.code }}</strong>
            <div>{{ eligible[0]?.reason }} · {{ eligible.length }} 个可选 · {{ rejected.length }} 个排除</div>
          </template>
          <strong v-else>{{ mode==='OUT'?'没有单仓满足整车需求，禁止拼仓':silo?'没有符合条件的筒仓':'没有符合条件的货位' }}</strong>
        </div>
        <template v-if="mode==='MOVE'">
          <table v-if="eligible.length" class="lab-table"><thead><tr><th>货位</th><th>捆数变化</th><th>实重变化（kg）</th></tr></thead>
            <tbody><tr v-for="{p,change} in changes" :key="p.code"><td>{{ p.code }}</td><td>{{ qty(p) }} → {{ qty(p)+change }}</td><td>{{ fmt(known(p)) }} → {{ fmt(known(p)+change*result.kg) }}</td></tr></tbody>
          </table>
          <p v-if="result.cross" class="lab-warn">涉及跨间作业，需另行确认现场转运方案。</p>
        </template>
        <template v-else>
          <h3>逐位校验</h3>
          <input v-model.trim="filter" type="search" aria-label="筛选结果" placeholder="按编号或原因筛选" />
          <table class="lab-table"><thead><tr><th>编号</th><th>结果</th><th>依据</th></tr></thead>
            <tbody><tr v-for="o in options" :key="o.code" :data-option="o.code">
              <td>{{ o.code }}</td><td><span class="lab-pill" :class="o.ok?'green':'gray'">{{ o.ok?'可选':'排除' }}</span></td><td>{{ o.reason }}</td>
            </tr></tbody>
          </table>
          <p v-if="!options.length" class="lab-sub">没有匹配的校验记录</p>
        </template>
      </section>
    </div>
  </el-drawer>
</template>
