<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { type Board, type Place, total, qty, known, unknown, frozen, storage, usable, tone, fmt, bulk, names, loadPercent } from './board'
import SteelRail from './SteelRail.vue'
import SteelPile from './SteelPile.vue'
import SpanLayoutEditor from './SpanLayoutEditor.vue'
import {arrange,flows} from './spanLayout'
import SteelStack from './SteelStack.vue'
import { locationMatchTokens } from '@/utils/dtsDeepLink'
const props=defineProps<{board:Board;health?:Record<string,string>|undefined;editable?:boolean;initialSpan?:string;initialQuery?:string}>()
const emit=defineEmits<{show:[p:Place,keyword:string];refresh:[]}>()
const selected=ref(''), product=ref(''), spec=ref(''), search=ref(props.initialQuery??'')
const locations=computed(()=>props.board.places.filter(p=>!bulk(p)))
const slots=computed(()=>locations.value.filter(storage))
const types=computed(()=>props.board.goods.filter(g=>!['ASH','CEM'].includes(g.code)&&(!product.value||g.name===product.value)))
const filtering=computed(()=>!!(product.value||spec.value||search.value))
function reset(){product.value='';spec.value='';search.value=''}
const hit=computed(()=>new Set(slots.value.filter(p=>{
  const query=search.value.toLowerCase()
  const codeMatch=p.code.toLowerCase().includes(query)
  if(codeMatch && !product.value && !spec.value)return true
  return p.lots.some(l=>
    (!product.value||l.name===product.value)&&(!spec.value||spec.value===l.code)&&
    (codeMatch||l.batch.toLowerCase().includes(query)||l.labels.some(b=>b.label.toLowerCase().includes(query)))
  )
}).map(p=>p.code)))

// 按给大连大.dwg 的 13 处引线从图面左侧读到右侧，15/16 是设备表项。
// 本机示意对应 SP-01…13，不给共享仓或真实资产写入吊具关系。
const cadTypes=[15,15,16,15,15,16,15,15,16,15,15,15,16]
const materials=['螺纹钢','盘条'] as const
const spans=computed(()=>{
  const codes=[...new Set(locations.value.map(p=>p.area))].sort((a,b)=>a.localeCompare(b,'zh-CN',{numeric:true}))
  const cadDemo=!props.board.liveMode && codes.length===cadTypes.length &&
    codes.every((code,i)=>code==='SP-'+String(i+1).padStart(2,'0'))
  return codes.map((code,index)=>{
    const all=locations.value.filter(p=>p.area===code)
    const list=all.filter(storage).sort((a,b)=>a.pos-b.pos)
    const isolated=all.some(p=>p.isolated)
    const check=total(list,unknown),held=total(list,frozen)
    const limit=list.every(p=>p.limitKg>0)?total(list,p=>p.limitKg):0
    const weight=total(list,known)
    const blocked=!!props.health?.[code]||isolated||list.some(p=>p.locked||!p.enabled)
    const warning=props.health?.[code]?'设备受限':isolated?'整跨隔离':list.some(p=>p.locked)?'有锁定':list.some(p=>!p.enabled)?'有停用':
      check?check+' 待核':held?'有冻结':!limit?'限重待定':list.some(p=>known(p)>=p.limitKg)?'有满载':'正常'
    const counts=materials.map(name=>total(list,p=>total(p.lots,l=>
      l.name===name?l.available+l.frozen+l.allocated:0)))
    const type=cadDemo?cadTypes[index]:undefined
    return {
      code, label:code.match(/\d+$/)?.[0]??code,all,list,other:all.filter(p=>!storage(p)),counts,
      crane:all.find(p=>p.crane)?.crane, type, equipment:type===16?'C 型 32 t':type===15?'磁吸 20 t':'桥吊',
      weight,limit,percent:loadPercent(weight,limit,check),check,qty:total(list,qty),frozen:held,
      free:props.health?.[code]?0:list.filter(usable).length, warning,color:blocked?'red':warning==='正常'?'green':'amber'
    }
  })
})
const maxima=computed(()=>materials.map((_,i)=>Math.max(0,...spans.value.map(s=>s.counts[i]!))))
const matched=computed(()=>spans.value.filter(s=>s.list.some(p=>hit.value.has(p.code))))
const current=computed(()=>spans.value.find(s=>s.code===selected.value))
const editing=ref(false)
watch([selected,()=>props.board.revision,()=>props.board.preview],()=>{editing.value=false})
const layout=computed(()=>props.board.layouts?.[selected.value])
const columns=computed(()=>Math.max(1,Math.min(current.value?.list.length??0,layout.value?.columns??5)))
const displaySlots=computed(()=>arrange(current.value?.list??[],columns.value,layout.value?.flow??'ROW'))
function saved(){editing.value=false;emit('refresh')}
const nav=ref<HTMLElement>()
const overview=ref<HTMLElement>()
async function openSpan(code:string){
  selected.value=code
  await nextTick()
  nav.value?.querySelector<HTMLButtonElement>('.chosen')?.focus({preventScroll:true})
}
async function back(){
  const last=selected.value
  selected.value=''
  await nextTick()
  const prev=Array.from(overview.value?.querySelectorAll<HTMLButtonElement>('[data-span]')??[])
    .find(el=>el.dataset.span===last)
  prev?.focus({preventScroll:true})
  prev?.scrollIntoView?.({inline:'nearest',block:'nearest'})
}
// 深链定位优先匹配完整货位号。刷新台账不覆盖用户手动选择的跨。
watch(()=>props.initialQuery,q=>{ search.value=q?.trim()??'' },{immediate:true})
watch(()=>props.initialSpan,raw=>{
  const tokens=locationMatchTokens(raw??'')
  const target=spans.value.find(s=>s.all.some(p=>tokens.includes(p.code.toUpperCase()))) ??
    spans.value.find(s=>tokens.includes(s.code.toUpperCase()))
  if(target) selected.value=target.code
},{immediate:true})
watch([search,product,spec],()=>{
  if(!filtering.value)return
  const matches=matched.value
  if(matches.length===1)selected.value=matches[0]!.code
  else if(!matches.some(s=>s.code===selected.value))selected.value=''
})
const summary=computed<[string,string|number,string,string][]>(()=>[
  ['钢材跨 / 桥吊',spans.value.length+' / '+new Set(spans.value.map(s=>s.crane)).size,'','blue'],
  ['可用存放位',slots.value.filter(p=>usable(p)&&!props.health?.[p.area]).length,'/ '+slots.value.length,'green'],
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
  <section class="lab-surface steel-board" v-if="spans.length">
    <div class="lab-tools">
      <div v-if="current" class="lab-line">
        <button class="lab-link" @click="back">← 返回全库总览</button>
        <h2>跨内货位</h2>
      </div>
      <h2 v-else>钢筋仓库 · 全库总览</h2>
      <div class="lab-line">
        <select v-model="product" aria-label="品种" @change="spec=''"><option value="">全部品种</option><option>螺纹钢</option><option>盘条</option></select>
        <select v-model="spec" aria-label="规格"><option value="">全部规格</option><option v-for="t in types" :key="t.code" :value="t.code">{{ t.spec }}</option></select>
        <input type="search" aria-label="搜索标签" v-model.trim="search" placeholder="批次、标签或货位号" />
        <button class="lab-link" @click="reset">重置</button>
      </div>
    </div>
    <div v-if="filtering" class="lab-hint" role="status">{{ hit.size?'匹配到 '+matched.length+' 跨、'+hit.size+' 个货位，蓝框标出匹配位置。':'未找到匹配货位，请检查筛选条件。' }} 汇总数保留整跨数据。</div>
    <template v-if="!current">
      <div class="yard-key lab-between">
        <div class="slot-legend">
          <span class="blue"><i class="lab-dot"/>螺纹钢</span>
          <span class="purple"><i class="lab-dot"/>盘条</span>
          <span>堆放图按同品种捆数对比</span>
        </div>
        <span>点击任一跨查看货位</span>
      </div>
      <div class="yard-plan" ref="overview">
          <div class="yard-bays">
            <button v-for="s in spans" :key="s.code" class="span-row yard-bay" :data-span="s.code"
              :class="[s.color,{match:filtering&&matched.includes(s)}]"
              :title="[s.code,s.crane,s.warning,'已知 '+fmt(s.weight)+' kg','可用 '+s.free+'/'+s.list.length+' 位','冻结 '+s.frozen+' 捆','待核 '+s.check+' 捆'].join(' · ')"
              @click="openSpan(s.code)">
              <span class="bay-heading"><b>{{ s.label }} 跨</b><span class="lab-pill">{{ s.warning }}</span></span>
              <span class="bridge-type" :class="{hook:s.type===16}">
                <svg viewBox="0 0 78 30" aria-hidden="true">
                  <path d="M4 2V18M74 2V18" stroke="#728398" stroke-width="4"/>
                  <rect x="4" y="5" width="70" height="8" rx="1" fill="currentColor" opacity=".15"/>
                  <path d="M4 5H74V13H4ZM5 13L12 5 19 13 26 5 33 13 40 5 47 13 54 5 61 13 68 5 74 13" stroke="currentColor" stroke-width="1.5" fill="none"/>
                  <path d="M32 4H46V15H32Z" fill="currentColor"/>
                  <path d="M39 14V20" stroke="currentColor" stroke-width="2"/>
                  <path v-if="s.type===16" d="M44 19H35V27H44" stroke="currentColor" fill="none" stroke-width="3"/>
                  <path v-else-if="s.type===15" d="M34 19H44L49 25H29Z" fill="currentColor"/>
                  <circle v-else cx="39" cy="23" r="3" stroke="currentColor" fill="none" stroke-width="2"/>
                </svg>
                {{ s.equipment }}
              </span>
              <span v-for="(name,i) in materials" :key="name" class="bay-material" :class="i?'purple':'blue'">
                <SteelPile :coil="i===1" :value="s.counts[i]!" :limit="maxima[i]!" :amount="s.counts[i]!"
                  :description="name+' '+s.counts[i]+' 捆'"/>
                <span>{{ name }} {{ s.counts[i] }}</span>
              </span>
              <span class="bay-total"><span><strong>{{ s.qty }}</strong> 捆</span><span>占用 {{ s.percent }}</span></span>
              <span v-if="health" class="asset-state" :class="{restricted:health[s.code]}">{{ health[s.code]||'桥吊正常' }}</span>
              <span class="bay-free">可用货位 <b>{{ s.free }} / {{ s.list.length }}</b></span>
            </button>
          </div>
          <template v-if="spans[0]?.type">
            <div class="rail-caption">铁路装卸侧　·　门吊与库内桥吊交接</div>
            <SteelRail/>
          </template>
      </div>
      <div class="yard-foot lab-between" v-if="spans[0]?.type">
        <span>磁吸桥吊 9 台　·　C 型吊具桥吊 4 台　·　40 t 门吊 3 台</span>
        <span>按跨号排列，货位数量和吊具配置为模拟示例。</span>
      </div>
      <p v-if="spans.some(s=>s.check)" class="yard-note">≥ 表示有钢捆待核重，占用率仅计入已知实重。</p>
    </template>
    <section v-else class="span-map">
      <nav class="bay-nav" ref="nav" aria-label="切换作业跨">
        <button v-for="s in spans" :key="s.code" class="span-row" :data-span="s.code" :aria-pressed="current===s"
          :title="s.crane+' · '+s.warning" :class="[s.color,{chosen:current===s,match:filtering&&matched.includes(s)}]"
          @click="openSpan(s.code)"><i class="lab-dot"/>{{ s.label }} 跨</button>
      </nav>
      <div class="bay-info lab-between">
        <div>
          <div class="lab-line">
            <h2>{{ current.label }} 跨</h2>
            <span class="lab-pill" :class="current.color">{{ current.warning }}</span>
            <span v-if="health" class="asset-state" :class="{restricted:health[current.code]}">{{ health[current.code]||'桥吊正常' }}</span>
            <span>桥吊 {{ current.crane||'待配置' }}<template v-if="current.type"> · {{ current.equipment }}（图示）</template></span>
          </div>
          <div class="lab-hint">共 {{ current.qty }} 捆 · 可用 {{ current.free }}/{{ current.list.length }} 位 · {{ current.check }} 捆待核 · 冻结 {{ current.frozen }} 捆</div>
        </div>
        <div>
          <div class="span-capacity">整跨占用 <strong>{{ current.percent }}</strong></div>
          <div class="lab-hint">已知实重 {{ fmt(current.weight) }} kg · 总限重 {{ current.limit?fmt(current.limit)+' kg':'待定' }}</div>
        </div>
      </div>
      <div v-if="layout" class="layout-bar lab-between">
        <div class="lab-line">
          <strong>货位布局</strong>
          <span>{{ Math.ceil(current.list.length/columns) }} 排 × {{ columns }} 列 · {{ flows[layout.flow] }}</span>
        </div>
        <button v-if="editable && !editing" type="button" class="layout-action" @click="editing=true">配置货位与布局</button>
      </div>
      <SpanLayoutEditor v-if="editing && editable && layout" :area="current.code" :slots="current.list" :layout="layout"
        :sandbox="!!board.preview" :revision="board.revision" @cancel="editing=false" @saved="saved"/>
      <div class="slot-legend" aria-label="货位图例">
        <span class="blue"><i class="lab-dot"/>螺纹钢</span><span class="purple"><i class="lab-dot"/>盘条</span>
        <span class="gray"><i class="lab-dot"/>空位</span><span class="amber"><i class="lab-dot"/>冻结 / 待核重 / 满载</span>
        <span class="red"><i class="lab-dot"/>隔离 / 锁定 / 停用</span>
      </div>
      <div class="floor slot-grid" v-if="current.list.length" :style="{'--cols':columns}">
        <button v-for="p in displaySlots" :key="p.code" :data-code="p.code" class="slot"
          :class="[tone(p),{match:filtering&&hit.has(p.code),vacant:!qty(p)}]" @click="$emit('show',p,search)">
          <SteelStack :place="p"/>
        </button>
      </div>
      <p v-else class="lab-hint">本跨未配置存放位。</p>
      <div class="lab-hint">分层堆放按已知实重占限重的比例示意，图中层数不代表现场堆高。窄屏自动换行。<template v-if="current.check">≥ 表示仍有重量待核。</template>点击货位查看单捆标签。</div>
      <details v-if="current.other.length" class="bay-rules">
        <summary>非存储位置与规则（{{ current.other.length }}）</summary>
        <p>以下位置不参与入库选位和容量统计，现场边界待确认。</p>
        <div class="lab-line">
          <button v-for="p in current.other" :key="p.code" class="lab-link" :data-zone="p.code" @click="$emit('show',p,'')">
            {{ p.code }} · {{ names[p.kind]||p.kind }}
          </button>
        </div>
      </details>
    </section>
  </section>
  <el-empty v-else description="当前仓库未配置钢材跨位"/>
</template>
