<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { type Board, type Place, total, qty, known, unknown, frozen, storage, usable, slotStatus, tone, fmt, bulk, names } from './board'
import { locationMatchTokens } from '@/utils/dtsDeepLink'
const props=defineProps<{board:Board;initialSpan?:string;initialQuery?:string}>()
defineEmits<{show:[p:Place,keyword:string]}>()
const selected=ref(''), product=ref(''), spec=ref(''), search=ref(props.initialQuery??'')
const locations=computed(()=>props.board.places.filter(p=>!bulk(p)))
const slots=computed(()=>locations.value.filter(storage))
const types=computed(()=>props.board.goods.filter(g=>!['ASH','CEM'].includes(g.code)&&(!product.value||g.name===product.value)))
const filtering=computed(()=>!!(product.value||spec.value||search.value))
function reset(){product.value='';spec.value='';search.value=''}
const hit=computed(()=>new Set(slots.value.filter(p=>p.lots.some(l=>
  (!product.value||l.name===product.value)&&(!spec.value||spec.value===l.code)&&
  [p.code,l.batch,...l.labels.map(b=>b.label)].some(s=>s.toLowerCase().includes(search.value.toLowerCase()))
)).map(p=>p.code)))
const spans=computed(()=>[...new Set(locations.value.map(p=>p.area))].map(code=>{
  const all=locations.value.filter(p=>p.area===code), list=all.filter(storage)
  const head=all[0]!
  const check=total(list,unknown)
  return {code,all,list,crane:head.crane,isolated:head.isolated,weight:total(list,known),check,
    free:list.filter(usable).length,qty:total(list,qty),frozen:total(list,frozen),
    hits:list.filter(p=>hit.value.has(p.code)).length,
    warning:head.isolated?'隔离':check?check+' 待核':list.some(p=>p.locked)?'有锁定':list.some(p=>!p.enabled)?'有停用':list.some(p=>frozen(p))?'有冻结':'正常'}
}))
const current=computed(()=>spans.value.find(x=>x.code===selected.value)??spans.value[0])
watch([()=>props.initialSpan,()=>props.initialQuery,spans],([spanCode,q])=>{
  if(q!==undefined) search.value=q.trim()
  const target=(spanCode??'').trim()
  if(target){
    const tokens=locationMatchTokens(target)
    const hitSpan=spans.value.find(s=>{
      const up=s.code.toUpperCase()
      return tokens.some(t=>up===t||up.includes(t))
        || s.all.some(p=>tokens.some(t=>p.code.toUpperCase()===t))
    })
    if(hitSpan) selected.value=hitSpan.code
  }
},{immediate:true})
watch([search,product,spec],()=>{
  const match=spans.value.find(x=>x.hits)
  if(filtering.value && match) selected.value=match.code
})
const summary=computed<[string,string|number,string,string][]>(()=>[
  ['钢材跨 / 桥吊',spans.value.length+' / '+new Set(spans.value.map(s=>s.crane)).size,'','blue'],
  ['可用存放位',slots.value.filter(usable).length,'/ '+slots.value.length,'green'],
  ['在库总量',fmt(total(slots.value,qty)),'捆','blue'],
  ['已知实重',fmt(total(slots.value,known)),'kg','purple'],
  ['冻结库存',fmt(total(slots.value,frozen)),'捆','amber'],
  ['实重待核',total(slots.value,unknown),'捆','red']
])
</script>
<template>
  <section class="lab-kpis steel-kpis">
    <div v-for="m in summary" :key="m[0]" :class="m[3]"><span><i class="lab-dot"/>{{ m[0] }}</span><strong>{{ m[1] }}</strong> {{ m[2] }}</div>
  </section>
  <section class="lab-surface" v-if="current">
    <div class="lab-tools">
      <h2>跨位总览</h2>
      <div class="lab-line">
        <select v-model="product" aria-label="品种" @change="spec=''"><option value="">全部品种</option><option>螺纹钢</option><option>盘条</option></select>
        <select v-model="spec" aria-label="规格"><option value="">全部规格</option><option v-for="t in types" :key="t.code" :value="t.code">{{ t.spec }}</option></select>
        <input type="search" aria-label="搜索标签" v-model.trim="search" placeholder="批次、标签或货位号" />
        <button class="lab-link" @click="reset">重置</button>
      </div>
    </div>
    <div v-if="filtering" class="lab-hint" role="status">{{ hit.size?'匹配到 '+spans.filter(x=>x.hits).length+' 跨、'+hit.size+' 个货位，蓝框标出匹配位置。':'未找到匹配货位，请检查筛选条件。' }} 汇总数保留整跨数据。</div>
    <div class="span-layout">
      <div class="span-list">
        <div class="span-row span-head"><span>跨 / 桥吊</span><span>可用</span><span>捆数</span><span>已知 kg</span><span>冻结</span><span>状态</span></div>
        <button v-for="s in spans" :key="s.code" :data-span="s.code" class="span-row" :class="{chosen:s.code===current.code,match:filtering&&s.hits}" @click="selected=s.code">
          <strong>{{ s.code.slice(-2) }} <small>{{ s.crane }}</small></strong>
          <span>{{ s.free }}/{{ s.list.length }}</span><b>{{ s.qty }}</b><span>{{ fmt(s.weight) }}</span><span :class="{'lab-warn':s.frozen}">{{ s.frozen }}</span>
          <span :class="['lab-pill',s.isolated?'red':s.warning==='正常'?'green':'amber']">{{ s.warning }}</span>
        </button>
      </div>
      <section class="span-map">
        <div class="lab-between">
          <h2>{{ current.code.slice(-2) }} 跨 <small>平面示意</small></h2>
          <span class="lab-pill" :class="current.isolated?'red':'blue'">{{ current.isolated?'整跨隔离':'桥吊 '+current.crane }}</span>
        </div>
        <div class="lab-hint">共 {{ current.qty }} 捆 · 已知 {{ fmt(current.weight) }} kg · {{ current.check }} 捆待核 · 冻结 {{ current.frozen }} 捆</div>
        <div class="floor">
          <svg viewBox="0 0 620 42" class="crane" aria-label="桥吊示意图">
            <defs><pattern id="beam" width="30" height="14" patternUnits="userSpaceOnUse"><path d="M0 14 15 2 30 14" stroke="#c28725" stroke-width="2" fill="none"/></pattern></defs>
            <path d="M6 36V5H614V36M0 36H17M603 36H620" fill="none" stroke="#687d95" stroke-width="4"/>
            <rect x="3" y="2" width="614" height="13" fill="#fff1c9"/><rect x="3" y="2" width="614" height="13" fill="url(#beam)" stroke="#c28725" stroke-width="2"/>
            <path d="M296 8h28v12h-28z" fill="#38577a"/><path d="M306 20V26L310 29 314 26V20M310 29V32A4 4 0 1 1 306 36" fill="none" stroke-width="2.6" stroke="#38577a"/>
          </svg>
          <template v-for="row in [0,1]" :key="row">
            <div class="slot-grid">
              <button v-for="p in current.list.slice(row*5,row*5+5)" :key="p.code" :data-code="p.code" class="slot"
                :class="[tone(p),{match:filtering&&hit.has(p.code),vacant:!qty(p)}]" @click="$emit('show',p,search)">
                <b>{{ p.code }}</b>
                <svg v-if="qty(p)" viewBox="0 0 56 24" aria-hidden="true">
                  <g v-if="p.lots[0]?.name==='盘条'" stroke="currentColor" stroke-width="2" fill="none">
                    <ellipse v-for="i in 7" :key="i" :cx="i*4+10" cy="12" rx="9" ry="10"/>
                  </g>
                  <g v-else stroke="currentColor" fill="currentColor" stroke-width="2.6" stroke-linecap="round">
                    <path v-for="i in 4" :key="i" :d="'M4 '+(i*4+4)+'l46 -5'"/><path d="M14 5l2 16M37 2l2 16" stroke="white"/>
                  </g>
                </svg>
                <span v-else class="plus">＋</span>
                <span>{{ p.lots[0]?.name || p.material || '可存放' }} {{ p.lots[0]?.spec.split(' ').at(-1) }}</span>
                <strong>{{ qty(p) }} 捆</strong>
                <small>{{ slotStatus(p) }}</small>
              </button>
            </div>
            <button v-if="row===0 && current.all.some(p=>p.kind==='TRAFFIC')" class="road" @click="$emit('show',current.all.find(p=>p.kind==='TRAFFIC')!,'')">←　汽车通道　→</button>
          </template>
          <div v-if="current.all.some(p=>['TRANSFER','NO_STORAGE'].includes(p.kind))" class="zones"><button v-for="p in current.all.filter(p=>['TRANSFER','NO_STORAGE'].includes(p.kind))" :key="p.code" :class="p.kind" @click="$emit('show',p,'')">{{ p.code }}　{{ p.kind==='TRANSFER'?'门吊 / 桥吊转接区':names[p.kind] }}</button></div>
        </div>
        <div class="lab-hint">点击货位查看单捆标签。可用位已排除隔离、锁定、冻结、待核重及满载位置。</div>
      </section>
    </div>
  </section>
</template>
