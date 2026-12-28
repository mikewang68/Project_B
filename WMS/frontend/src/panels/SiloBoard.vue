<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { type Board, type Place, total, qty, openSilo, alarm, siloStatus, tone, fmt, pct, num, bulk } from './board'
import { locationMatchTokens } from '@/utils/dtsDeepLink'
const props=defineProps<{board:Board;health?:Record<string,string>|undefined;initialQuery?:string}>()
defineEmits<{show:[p:Place]}>()
const phase=ref(1), filter=ref('全部状态'), query=ref(props.initialQuery??''), material=ref('')
watch(()=>props.initialQuery,value=>{
  const next=(value??'').trim()
  if(next){ phase.value=1; filter.value='全部状态'; material.value=''; query.value=next }
  else if(value===''){ query.value='' }
})
const all=computed(()=>props.board.places.filter(bulk))
const active=computed(()=>all.value.filter(openSilo))
const first=computed(()=>all.value.filter(p=>p.phase===1))
const capacity=computed(()=>total(active.value,p=>p.limitKg)/1000)
const count=computed(()=>total(active.value,qty))
const warning=(p:Place)=>alarm(p)||!!props.health?.[p.code]
const summary=computed<[string,string|number,string,string][]>(()=>[
  ['在用筒仓',active.value.length,'座','green'],['空仓',active.value.filter(p=>!qty(p)).length,'座','gray'],
  ['正在进料',active.value.filter(p=>p.scenario==='IN').length,'座','blue'],
  ['正在发料',active.value.filter(p=>p.scenario==='OUT').length,'座','purple'],
  ['预警与异常',active.value.filter(warning).length,'座','amber']
])
const shown=computed(()=>all.value.filter(p=>{
  if(p.phase!==phase.value)return false
  const q=query.value.trim()
  if(q){
    const hay=[p.code,p.material||'',...p.lots.map(l=>`${l.name} ${l.batch}`)].join(' ').toUpperCase()
    const tokens=locationMatchTokens(q)
    if(!tokens.some(t=>hay.includes(t)))return false
  }
  if(phase.value===2)return true
  if(material.value && p.material!==material.value && !p.lots.some(l=>l.name.includes(material.value)))return false
  return filter.value==='全部状态'||(filter.value==='预警与异常'?warning(p):siloStatus(p)===filter.value)
}))
function reset(){ filter.value='全部状态'; query.value=''; material.value='' }
function switchPhase(i:number){phase.value=i; reset()}
const height=(p:Place)=>p.limitKg?Math.min(58,Math.round(58*qty(p)*1000/p.limitKg)):0
</script>
<template>
  <section class="lab-kpis">
    <div v-for="m in summary" :key="m[0]" :class="m[3]"><span><i class="lab-dot"/>{{ m[0] }}</span><strong>{{ m[1] }}</strong> {{ m[2] }}</div>
    <div class="lab-util"><span>在用仓账面库存 / 额定容量 <b>{{ pct(count,capacity) }}</b></span>
      <strong>{{ fmt(count) }}</strong> / {{ fmt(capacity) }} t
      <div class="lab-track"><i :style="{width:pct(count,capacity)}"/></div>
    </div>
  </section>
  <section class="lab-surface">
    <div class="lab-tools">
      <div class="lab-switch">
        <button v-for="i in [1,2]" :key="i" :class="{on:i===phase}" @click="switchPhase(i)">{{ i===1?'一期筒仓':'二期预留' }} <b>{{ i===1?first.length:all.length-first.length }}</b></button>
      </div>
      <div class="lab-line">
        <template v-if="phase===1">
          <select v-model="material" aria-label="料种"><option value="">全部料种</option><option>粉煤灰</option><option>水泥</option></select>
          <select v-model="filter" aria-label="状态"><option v-for="s in ['全部状态','预警与异常','空仓','正常','进料中','发料中','高料位','满仓','任务占用','设备故障','进出冲突','缺测','已过期','停用']" :key="s">{{ s }}</option></select>
        </template>
        <input v-model.trim="query" type="search" aria-label="搜索筒仓" placeholder="搜索仓号或料种" />
        <button class="lab-link" @click="reset">重置</button>
      </div>
    </div>
    <div class="lab-between lab-hint"><span>{{ phase===1?(board.liveMode?'图形表示账面库存占比，点击仓卡查看明细与容量（未接物理雷达料位时留空）。':'图形表示账面库存占比，点击仓卡查看模拟料位与仓重。'):'未启用，不接入测点，不计入容量及选仓。' }}</span><span>共 {{ shown.length }} 座</span></div>
    <div class="silo-grid">
      <button v-for="p in shown" :key="p.code" :data-code="p.code" class="silo-card" :class="tone(p)" @click="$emit('show',p)">
        <div class="lab-between"><strong :title="p.code">{{ num(p.pos) }}<small> 号仓<template v-if="!health"> · {{ p.code }}</template></small></strong><span class="lab-pill">{{ siloStatus(p) }}</span></div>
        <small v-if="alarm(p)&&['IN','OUT','OCCUPIED'].includes(p.scenario||'')" class="lab-warn">料位或测点异常</small>
        <div v-if="phase===1" class="silo-content">
          <svg viewBox="0 0 48 92" aria-hidden="true">
            <defs>
              <clipPath :id="'body'+p.id"><path d="M5 17Q24 11 43 17V66L29 80H19L5 66Z"/></clipPath>
              <linearGradient :id="'light'+p.id"><stop stop-color="#103c63" stop-opacity=".11"/><stop offset=".3" stop-color="white" stop-opacity=".35"/><stop offset=".8" stop-color="white" stop-opacity="0"/><stop offset="1" stop-color="#103c63" stop-opacity=".13"/></linearGradient>
            </defs>
            <g stroke="currentColor" stroke-width="1.5" fill="none" stroke-linejoin="round">
              <path d="M9 68V87H4M39 68V87H44M19 79V85H29V79M20 7V3H28V7M4 16L20 7H28L44 16" />
              <path d="M5 17Q24 11 43 17V66L29 80H19L5 66Z" fill="currentColor" fill-opacity=".09"/>
            </g>
            <g :clip-path="'url(#body'+p.id+')'">
              <g v-if="qty(p)" fill="currentColor">
                <rect x="5" :y="74-height(p)" width="38" height="80" opacity=".74"/>
                <ellipse cx="24" :cy="74-height(p)" rx="19" ry="3"/>
              </g>
              <rect width="48" height="82" :fill="'url(#light'+p.id+')'"/>
              <path d="M5 65Q24 70 43 65M5 32Q24 37 43 32M5 49Q24 54 43 49" stroke="currentColor" stroke-opacity=".42" fill="none"/>
              <path d="M36 21h6m-4 6h4m-6 6h6m-4 6h4m-6 6h6m-4 6h4m-6 6h6" stroke="currentColor" stroke-width="1.4" />
            </g>
          </svg>
          <div><span>{{ p.lots[0]?.name || p.material || '未存料' }}</span><b>{{ fmt(qty(p)) }} <small>t</small></b><small>余 {{ fmt(Math.max(0,p.limitKg/1000-qty(p))) }} t</small></div>
        </div>
        <small v-else>未绑定测点</small>
        <span v-if="phase===1 && health" class="asset-state" :class="{restricted:health[p.code]||p.scenario==='FAULT'}">{{ health[p.code]||(p.scenario==='FAULT'?'现场故障未解除':'仓阀正常') }}</span>
      </button>
    </div>
    <el-empty v-if="!shown.length" description="没有符合条件的筒仓"><el-button @click="reset">清除筛选</el-button></el-empty>
  </section>
</template>
