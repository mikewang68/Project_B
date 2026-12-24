<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { type Place,type Board, names, states, qty, total, available, known, unknown, frozen, fmt, time, num, postPanel, siloStatus, slotStatus, tone, bulk, storage, readable, high } from './board'
const props=defineProps<{p:Place;board:Board;keyword:string;liveMode?:boolean}>()
const emit=defineEmits<{close:[];refresh:[];move:[label:string]}>()
const auth=useAuthStore(), p0=props.p
const live=computed(()=>!!props.liveMode || !!props.board.liveMode || !!props.board.preview)
const silo=bulk(p0), waiting=ref(false), error=ref('')
const input=reactive({scenario:p0.scenario||'NORMAL',threshold:String(p0.threshold??27),material:p0.material||'',
  locked:p0.locked, isolated:p0.isolated,limitKg:String(p0.limitKg)})
const events=computed(()=>props.board.events.filter(x=>x.location===props.p.code))
const invalid=computed(()=>props.p.scenario==='UNBOUND'?'未接入物理测点':props.p.scenario==='STALE'?'过期':'缺测')
const valve=(mode:string)=>!readable(props.p)||['FAULT','STOP'].includes(props.p.scenario||'')?'未知':
  [mode,'CONFLICT'].includes(props.p.scenario||'')?'开启':'关闭'
const highlight=(s:string)=>!!props.keyword&&s.toLowerCase().includes(props.keyword.toLowerCase())
async function save(){
  if(waiting.value)return
  const {scenario,threshold,locked,isolated,limitKg,material}=input
  const data=silo?{scenario,threshold}:{locked,isolated,limitKg,material}
  waiting.value=true; error.value=''
  try{
    await postPanel('setting',{...data,code:p0.code,revision:props.board.revision})
    ElMessage.success('已保存模拟参数')
    emit('refresh');emit('close')
  } catch(e){error.value=(e as Error).message} finally{ waiting.value=false }
}
</script>
<template>
  <el-drawer :model-value="true" size="min(535px,100%)" append-to-body @close="emit('close')" :title="silo?num(p.pos)+' 号筒仓':p.code+' · '+names[p.kind]">
    <div class="lab lab-drawer">
      <div class="lab-between"><span class="lab-demo">{{ live&&!board.preview?'实时台账':'模拟演示' }}</span><span class="lab-pill" :class="tone(p)">{{ silo?siloStatus(p):slotStatus(p) }}</span></div>
      <p v-if="p.phase===2">二期预留仓，未绑定在线测点，不参与选仓和容量统计。</p>
      <p v-else-if="!silo&&!storage(p)">{{ p.area }} 跨 · {{ p.crane }} 桥吊 · {{ p.kind==='TRANSFER'?'仅用于门吊和桥吊交接':'禁止存放钢材' }}。此区域不能选为目标货位。</p>
      <template v-else>
        <section v-if="silo">
          <h3>库存账面 <small>{{ p.code }}</small></h3>
          <div class="lab-data">
            <div>库存量<b>{{ fmt(qty(p)) }} t</b></div><div>可发量<b>{{ fmt(available(p)) }} t</b></div>
            <div>额定容量<b>{{ fmt(p.limitKg/1000) }} t</b></div><div>账面余量<b>{{ fmt(p.limitKg/1000-qty(p)) }} t</b></div>
          </div>
          <h3>{{ live?'现场物理测点':'模拟测点' }} <small>{{ time(p.updated) }}</small></h3>
          <div class="lab-data">
            <div>仓重<b>{{ readable(p)?fmt(p.measured!/1000)+' t':invalid }}</b></div>
            <div>料位<b :class="{'lab-warn':high(p)}">{{ readable(p)?fmt(p.level!)+' m':invalid }}</b></div>
            <div>顶部进料阀<b>{{ valve('IN') }}</b></div><div>底部发料阀<b>{{ valve('OUT') }}</b></div>
            <div>高料位预警线<b>{{ p.threshold!=null?p.threshold+' m':'—' }}</b></div><div>设备状态<b>{{ states[p.scenario||'MISSING'] }}</b></div>
          </div>
          <p class="lab-hint">{{ live?'未接入物理雷达测点时保持留空，绝不以账面吨数换算料位。库存以台账为准。':'仓重与料位来自模拟测点，仅用于演示。库存以台账为准。' }}</p>
        </section>
        <section v-else>
          <h3>{{ p.area }} 跨 <small>桥吊 {{ p.crane }} · {{ p.material?'仅限'+p.material:'不限品种' }} · {{ board.preview?'模拟样例':time(p.updated) }}</small></h3>
          <div class="lab-data">
            <div>在库 / 可用<b>{{ qty(p) }} / {{ available(p) }} 捆</b></div>
            <div>冻结 / 已分配<b>{{ frozen(p) }} / {{ total(p.lots,l=>l.allocated) }} 捆</b></div>
            <div>已知实重<b>{{ fmt(known(p)) }} kg</b></div><div>待核实重<b>{{ unknown(p) }} 捆</b></div>
            <div>额定承载<b>{{ fmt(p.limitKg) }} kg</b></div><div>承载余量<b>{{ unknown(p)?'待核重':fmt(p.limitKg-known(p))+' kg' }}</b></div>
          </div>
        </section>
        <section v-if="!live && auth.canWrite('master:write')" class="lab-config">
          <h3>模拟参数</h3>
          <div class="lab-form">
            <template v-if="silo">
              <label>设备场景<select v-model="input.scenario"><option v-for="(text,k) in states" :key="k" :value="k">{{ text }}</option></select></label>
              <label>高料位预警线（m）<input v-model.trim="input.threshold" inputmode="decimal" /></label>
            </template>
            <template v-else>
              <label>适用品种<select v-model="input.material"><option value="">不限品种</option><option>螺纹钢</option><option>盘条</option></select></label>
              <label>额定承载（kg）<input v-model.trim="input.limitKg" inputmode="decimal" /></label>
              <label class="lab-check"><input type="checkbox" v-model="input.locked">锁定本位</label>
              <label class="lab-check"><input type="checkbox" v-model="input.isolated">模拟整跨隔离</label>
            </template>
          </div>
          <p v-if="!silo" class="lab-hint">隔离影响本跨所有货位，仅模拟仓储规则，不触发现场清场。</p>
          <p v-if="error" class="lab-error" role="alert">{{ error }}</p>
          <el-button type="primary" :loading="waiting" @click="save">保存模拟参数</el-button>
        </section>
        <section>
          <h3>{{ silo?'在仓物料':'在库明细与标签' }}</h3>
          <p v-if="!p.lots.length" class="lab-sub">当前无库存</p>
          <div v-for="l in p.lots" :key="l.code+l.batch">
            <div class="lab-between"><b>{{ l.name }} · {{ l.spec }}</b><span>{{ l.batch }}</span></div>
            <table v-if="!silo" class="lab-table">
              <thead><tr><th>单捆标签</th><th>实重（kg）</th><th v-if="!live && auth.canWrite('inventory:write')">操作</th></tr></thead>
              <tbody><tr v-for="b in l.labels" :key="b.label" :class="{found:highlight(b.label)}">
                <td>{{ b.label }}</td><td>{{ b.kg>0?fmt(b.kg):'待核重' }}</td>
                <td v-if="!live && auth.canWrite('inventory:write')"><button class="lab-link" @click="emit('move',b.label)">移库预检</button></td>
              </tr></tbody>
            </table>
          </div>
        </section>
        <section>
          <h3>近期库存流水</h3>
          <p v-if="!events.length" class="lab-sub">暂无库存流水</p>
          <div class="lab-log" v-for="e in events" :key="e.doc+e.time">
            <div class="lab-between"><b>{{ e.doc }}</b><span>{{ e.delta>0?'+':'' }}{{ fmt(e.delta) }} {{ e.unit }}</span></div>
            <small>{{ time(e.time) }} · {{ e.note || e.kind }}</small>
          </div>
          <RouterLink class="lab-link" to="/inventory">进入库存中心 →</RouterLink>
        </section>
      </template>
    </div>
  </el-drawer>
</template>
