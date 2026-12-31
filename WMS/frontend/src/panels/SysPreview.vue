<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref} from 'vue'
import {apiFetch} from '@/api/http'
import {ElMessage} from 'element-plus'
import {useAuthStore} from '@/stores/auth'
import {bulk,storage,postPanel,type Board} from './board'
import {steelDemo} from './steelDemo'

type Params={layoutAdmin?:boolean;spanCount:number;slotsPerSpan:number;alertExpireDays:number;source:'SYS'|'CACHE'|'DEFAULT'|'LOCAL';lastSuccess:string|null}
const props=defineProps<{board:Board;active:boolean}>()
const emit=defineEmits<{inspect:[data:Board|undefined];applied:[]}>()
const p=ref<Params>(),failed=ref(false)
const sources={SYS:'SYS 在线',LOCAL:'本机模拟 SYS',CACHE:'SYS 不可达或参数无效 · 沿用缓存',DEFAULT:'默认配置 · 未取得 SYS 参数'}
const counts=computed(()=>{
  const map=new Map<string,number>()
  for(const x of props.board.places)if(!bulk(x))map.set(x.area,(map.get(x.area)??0)+Number(storage(x)))
  return [...map]
})
const current=computed(()=>counts.value.reduce((a,[,n])=>a+n,0))
const target=computed(()=>p.value?p.value.spanCount*p.value.slotsPerSpan:0)
const signed=(n:number)=>n>0?'+'+n:String(n)
type Plan={
 spanCount:number;slotsPerSpan:number;boardRevision:string;canApply:boolean;eventId?:string
 createdAreas:string[];createdLocations:string[];reactivatedAreas:string[];reactivatedLocations:string[]
 disabledAreas:string[];disabledLocations:string[];heldLocations:string[]
 blockedLocations:{area:string;location:string;quantity:number;reasons:string[]}[]
}
const auth=useAuthStore(),plan=ref<Plan>(),pending=ref(false),dialog=ref(false),reason=ref('')
const admin=computed(()=>p.value?.layoutAdmin&&auth.canWrite('master:write')&&props.board.liveMode)
const unavailable=computed(()=>{
 if(failed.value||p.value?.source!=='SYS')return '需要在线 SYS 参数'
 if(counts.value.length===p.value.spanCount&&counts.value.every(([,n])=>n===p.value?.slotsPerSpan))return '当前布局与目标一致'
 return ''
})
const stale=computed(()=>!admin.value||!!unavailable.value||plan.value?.spanCount!==p.value?.spanCount||plan.value?.slotsPerSpan!==p.value?.slotsPerSpan)
async function review(){
 if(pending.value||!admin.value||unavailable.value)return
 pending.value=true
 try{
  plan.value=await apiFetch<Plan>('/api/v1/panels/sys-params/apply-plan')
  reason.value='';dialog.value=true
 }catch(e){ElMessage.error((e as Error).message)}
 finally{pending.value=false}
}
async function commit(){
 const q=plan.value
 if(!q?.canApply||pending.value||!reason.value.trim()||stale.value)return
 pending.value=true
 try{
  await postPanel<Plan>('sys-params/apply',{expectedRevision:q.boardRevision,expectedSpanCount:q.spanCount,
    expectedSlotsPerSpan:q.slotsPerSpan,reason:reason.value.trim()})
  dialog.value=false;emit('inspect',undefined);emit('applied')
  ElMessage.success('布局已更新，审计事件已进入发送队列')
 }catch(e){dialog.value=false;ElMessage.error((e as Error).message+'，请重新预检');emit('applied')}
 finally{pending.value=false}
}
let timer:number|undefined,loading=false,disposed=false
async function poll(){
  if(loading)return
  loading=true
  try{
    const next=await apiFetch<Params>('/api/v1/panels/sys-params')
    if(disposed)return
    if(props.active&&(next.spanCount!==p.value?.spanCount||next.slotsPerSpan!==p.value?.slotsPerSpan))
      emit('inspect',steelDemo(next))
    p.value=next
    failed.value=false
  }catch{failed.value=true}finally{loading=false}
}
onMounted(()=>{void poll();timer=window.setInterval(poll,8000)})
onUnmounted(()=>{disposed=true;window.clearInterval(timer)})
</script>
<template>
  <section v-if="p" class="sys-preview">
    <details>
      <summary>配置差异 <strong>{{p.spanCount}} 跨 × {{p.slotsPerSpan}} 位</strong>
        <span>超期阈值 {{p.alertExpireDays}} 天 · {{failed?'刷新失败，保留上次结果':sources[p.source]}}</span>
      </summary>
      <table>
        <thead><tr><th>配置项</th><th>当前台账</th><th>SYS 目标</th><th>变化</th></tr></thead>
        <tbody>
          <tr><td>钢材跨数</td><td>{{counts.length}}</td><td>{{p.spanCount}}</td><td>{{signed(p.spanCount-counts.length)}}</td></tr>
          <tr><td>存储货位合计</td><td>{{current}}</td><td>{{target}}</td><td>{{signed(target-current)}}</td></tr>
        </tbody>
      </table>
      <div class="counts"><span v-for="[area,n] in counts" :key="area" :class="{diff:n!==p.slotsPerSpan}">{{area}} · {{n}} 位</span></div>
      <p>预览不会修改库位或库存。超期起算规则待确认。{{p.lastSuccess?'最近取参 '+new Date(p.lastSuccess).toLocaleString():''}}</p>
    </details>
    <button type="button" @click="emit('inspect',active?undefined:steelDemo(p))">{{active?'返回原看板':'预览目标布局'}}</button>
    <button v-if="admin" class="apply" type="button" :disabled="!!unavailable||pending" :title="unavailable" @click="review">应用目标配置</button>
    <el-dialog v-model="dialog" title="确认钢材跨位调整" width="min(680px,94vw)" append-to-body :close-on-click-modal="false">
      <div v-if="plan" class="review">
        <strong>目标 {{plan.spanCount}} 跨 × {{plan.slotsPerSpan}} 位</strong>
        <p>新增 {{plan.createdAreas.length}} 跨、{{plan.createdLocations.length}} 位 · 恢复布局 {{plan.reactivatedAreas.length}} 跨、{{plan.reactivatedLocations.length}} 位 · 拟停用 {{plan.disabledAreas.length}} 跨、{{plan.disabledLocations.length}} 位</p>
        <p>新存储位限重 40,000 kg，跳过 11–13 号特殊位置。整跨停用包含附属位，保留历史记录。</p>
        <template v-for="group in [{name:'新增',items:[...plan.createdAreas,...plan.createdLocations]},{name:'恢复布局',items:[...plan.reactivatedAreas,...plan.reactivatedLocations]},{name:'拟停用',items:[...plan.disabledAreas,...plan.disabledLocations]},{name:'保留人工停用',items:plan.heldLocations}]" :key="group.name">
          <details v-if="group.items.length"><summary>{{group.name}} · {{group.items.length}} 项</summary><div class="codes">{{group.items.join('、')}}</div></details>
        </template>
        <div v-if="plan.blockedLocations.length" class="blocked"><b>存在库存或未结作业，整单禁止应用。请先移库或结清作业。</b>
          <p v-for="b in plan.blockedLocations" :key="b.location">{{b.area}} · {{b.location}} · {{b.quantity}} 捆 · {{b.reasons.join('、')}}</p>
        </div>
        <p v-else-if="stale||!plan.canApply">目标已变化或无可应用差异，请刷新后重新核对。</p>
        <el-input v-else v-model="reason" type="textarea" maxlength="200" show-word-limit placeholder="填写变更原因（必填）" />
      </div>
      <template #footer><el-button :disabled="pending" @click="dialog=false">取消</el-button>
        <el-button type="primary" :loading="pending" :disabled="stale||!plan?.canApply||!reason.trim()" @click="commit">确认落库</el-button>
      </template>
    </el-dialog>
  </section>
  <small v-else-if="failed">参数暂不可用，保留原看板</small>
</template>
<style scoped>
button.apply{background:#1762ac;color:white}
button.apply:disabled{background:#e6edf5;color:#62768d;cursor:not-allowed}
.review{line-height:1.65}.review strong{margin:0;font-size:18px}
.codes,.blocked{max-height:180px;overflow:auto;overflow-wrap:anywhere;padding:10px}
.blocked,.blocked p{color:#a72328;background:#fff2f1}
.review :deep(.el-textarea){margin-top:14px}

.sys-preview{display:flex;align-items:flex-start;gap:12px;flex-wrap:wrap;border:1px solid #cddfec;background:#f6faff;padding:12px 16px;border-radius:10px;color:#27476b;font-size:14px}
details{flex:1;min-width:min(100%,260px)}
summary{cursor:pointer;line-height:32px;font-weight:600}
strong{color:#2066b2;margin:0 14px}
summary span,p{color:#586e85;font-weight:400;font-size:13px}
button{background:#fff;border:1px solid #9ebfe4;border-radius:6px;color:#195dac;padding:7px 14px;cursor:pointer}
table{width:100%;text-align:left;border-collapse:collapse}
td,th{padding:8px;border-bottom:1px solid #dbe6f2}
.counts{display:flex;flex-wrap:wrap;gap:8px;margin-top:12px;font-size:12px}
.diff{color:#a45600;font-weight:600}
</style>
