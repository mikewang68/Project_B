<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref} from 'vue'
import {apiFetch} from '@/api/http'
import {bulk,storage,type Board} from './board'
import {steelDemo} from './steelDemo'

type Params={spanCount:number;slotsPerSpan:number;alertExpireDays:number;source:'SYS'|'CACHE'|'DEFAULT'|'LOCAL';lastSuccess:string|null}
const props=defineProps<{board:Board;active:boolean}>()
const emit=defineEmits<{inspect:[data:Board|undefined]}>()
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
      <p>仅预览，不增删库位或调整库存。超期起算规则待确认。{{p.lastSuccess?'最近取参 '+new Date(p.lastSuccess).toLocaleString():''}}</p>
    </details>
    <button type="button" @click="emit('inspect',active?undefined:steelDemo(p))">{{active?'返回原看板':'预览目标布局'}}</button>
  </section>
  <small v-else-if="failed">参数暂不可用，保留原看板</small>
</template>
<style scoped>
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
