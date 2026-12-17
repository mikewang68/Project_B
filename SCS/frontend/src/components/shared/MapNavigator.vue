<script setup lang="ts">
import { computed, getCurrentInstance, nextTick, onBeforeUnmount, onMounted, shallowRef, useId, useTemplateRef, watch } from 'vue'
import { Aim, ArrowDown, Close, Location, Warning, Search as SearchIcon } from '@element-plus/icons-vue'
import { mapAreas, searchMap, searchRisks, type MapTarget } from '@/adapters/mapSearch'
import { reportWindowSeconds } from '@/composables/useMapPositions'
import type { AreaTotals } from '@/adapters/areaTotals'
import { personnelApi } from '@/api/personnel'
import { useAuthStore } from '@/stores/auth'
import type { PersonnelPoint, EquipmentPoint } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'

const props = withDefaults(defineProps<{
  people: PersonnelPoint[]
  equipment: EquipmentPoint[]
  fences: FenceRecord[]
  areaCode: string
  risksVisible?: boolean
  totals?: AreaTotals | undefined
  dataAvailable?: boolean | undefined
}>(), { dataAvailable: true })
const emit = defineEmits<{ choose: [target: MapTarget, follow: boolean]; reset: [] }>()
const panelId = useId()
const root = useTemplateRef<HTMLElement>('root')
const field = useTemplateRef<HTMLInputElement>('field')
const results = useTemplateRef<HTMLUListElement>('results')
const expanded = shallowRef(false)
const query = shallowRef('')
const risksOnly = shallowRef(false)
const pageSize = 30
const limit = shallowRef(pageSize)
const types = { risk: '风险参考', area: '分区', building: '设施', person: '人员', equipment: '设备', fence: '围栏' }
let opener: HTMLElement | null = null

// 总览接口没有工号、手环字段。仅在有人员页权限且开始检索时补全本图已有编号。
const pinia = getCurrentInstance()?.appContext.config.globalProperties.$pinia
const auth = pinia ? useAuthStore(pinia) : null
const canLookup = computed(() => !!auth?.canPage('/people') && props.people.some(p => !p.jobNo || (!p.bracelet && !p.braceletId)))
type Identifiers = Pick<PersonnelPoint, 'jobNo' | 'bracelet' | 'braceletId'>
const identifiers = shallowRef<Map<string, Identifiers>>()
const lookup = shallowRef<'idle' | 'loading' | 'ready' | 'failed'>('idle')
watch(() => expanded.value && !risksOnly.value && !!query.value.trim() && canLookup.value, async (needed, _, onCleanup) => {
  if (!needed) {
    identifiers.value = undefined
    lookup.value = 'idle'
    return
  }
  let stale = false
  onCleanup(() => { stale = true })
  lookup.value = 'loading'
  try {
    const { list } = await personnelApi.list()
    if (stale) return
    const ids = new Set(props.people.map(p => p.id))
    identifiers.value = new Map(list.filter(p => ids.has(p.id)).map(({ id, jobNo, bracelet, braceletId }) => [id, { jobNo, bracelet, braceletId }]))
    lookup.value = 'ready'
  } catch {
    if (!stale) lookup.value = 'failed'
  }
}, { flush: 'sync' })
const matches = computed(() => {
  const text = query.value.trim()
  if (risksOnly.value) return searchRisks(text)
  if (!text) return mapAreas
  const extra = identifiers.value
  const people = extra && canLookup.value ? props.people.map(p => {
    const fields = extra.get(p.id)
    if (!fields) return p
    return { ...p, jobNo: p.jobNo || fields.jobNo, bracelet: p.bracelet || fields.bracelet,
      braceletId: p.braceletId || fields.braceletId }
  }) : props.people
  return searchMap(text, people, props.equipment, props.fences)
})
const status = computed(() => {
  if (risksOnly.value) return `CAD 风险参考 · ${matches.value.length} 项 · 不参与报警`
  if (!query.value.trim()) return '站场分区'
  if (lookup.value === 'loading') return '正在核对工号和手环…'
  const count = matches.value.length
  const message = count ? `找到 ${count} 项` : '当前地图没有匹配项'
  return lookup.value === 'failed' ? `${message} · 工号和手环暂不可查` : message
})
watch([query, risksOnly], () => {
  limit.value = pageSize
  if (results.value) results.value.scrollTop = 0
})
function close(restoreFocus = true) {
  expanded.value = false
  query.value = ''
  if (restoreFocus) opener?.focus({ preventScroll: true })
}
watch([() => auth?.user?.id, () => auth?.user?.authorizationVersion], () => close(false), { flush: 'sync' })
function open(event: MouseEvent, search: boolean, risks = false) {
  if (expanded.value && opener === event.currentTarget) return close()
  opener = event.currentTarget as HTMLElement
  if (!search || risksOnly.value !== risks) query.value = ''
  risksOnly.value = risks
  expanded.value = true
  void nextTick(() => {
    if (search) field.value?.focus({ preventScroll: true })
    else results.value?.querySelector('button')?.focus({ preventScroll: true })
  })
}
function choose(target: MapTarget, follow = false) {
  close()
  emit('choose', target, follow)
}
function keydown(event: KeyboardEvent) {
  if (!expanded.value || event.isComposing) return
  if (event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    close()
    return
  }
  if (event.key === 'Enter' && event.target === field.value) {
    event.preventDefault()
    const first = matches.value[0]
    if (query.value.trim() && first) choose(first)
    return
  }
  if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
  const rows = Array.from(results.value?.querySelectorAll<HTMLButtonElement>('.map-result') ?? [])
  const index = rows.findIndex(el => el === event.target)
  if (index < 0 && event.target !== field.value) return
  event.preventDefault()
  const next = index + (event.key === 'ArrowDown' ? 1 : -1)
  if (next < 0) field.value?.focus()
  else rows[next]?.focus()
}
function outside(event: Event) {
  if (expanded.value && root.value && !event.composedPath().includes(root.value)) close(false)
}
onMounted(() => {
  document.addEventListener('pointerdown', outside, true)
  document.addEventListener('focusin', outside, true)
})
onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', outside, true)
  document.removeEventListener('focusin', outside, true)
})
</script>

<template>
  <div ref="root" class="map-navigator" @click.stop @keydown="keydown">
    <button type="button" class="area-switch" aria-label="区域快速导航" title="区域快速导航"
      :aria-controls="expanded ? panelId : undefined" :aria-expanded="expanded && !risksOnly" @click="open($event, false)">
      <Location aria-hidden="true" /><span>区域导航<template v-if="totals"> · 实时 {{ totals.live }}</template></span><ArrowDown aria-hidden="true" />
    </button>
    <button type="button" class="risk-switch" :class="{ 'is-visible': risksVisible }" aria-label="CAD 风险参考清单"
      :title="risksVisible ? '点线为 CAD 风险参考，不参与报警' : '查看 CAD 风险参考，定位时显示图层'"
      :aria-controls="expanded && risksOnly ? panelId : undefined" :aria-expanded="expanded && risksOnly" @click="open($event, true, true)">
      <Warning aria-hidden="true" /><span>风险参考</span>
    </button>
    <button type="button" class="search-switch" aria-label="地图搜索" title="地图搜索" :aria-controls="expanded ? panelId : undefined" :aria-expanded="expanded && !risksOnly" @click="open($event, true)">
      <SearchIcon aria-hidden="true" />
    </button>
    <component :is="'search'" v-if="expanded" :id="panelId" class="map-find" aria-label="站场内搜索" @wheel.stop>
      <div class="map-query">
        <label :for="`${panelId}-field`">搜索</label>
        <input :id="`${panelId}-field`" ref="field" v-model="query" aria-label="搜索当前地图" name="map-search" type="search" autocomplete="off"
          maxlength="100" :placeholder="risksOnly ? '风险名称、类别或 CAD 编号' : '名称、工号、手环或编号'" />
        <button type="button" aria-label="关闭地图搜索" @click="close()"><Close aria-hidden="true" /></button>
      </div>
      <div class="map-find-status" role="status">{{ status }}</div>
      <div v-if="!risksOnly && !query.trim() && totals" class="area-summary">
        <span>近 {{ reportWindowSeconds }} 秒 {{ totals.live }} 人 · 台账 {{ totals.snapshot }} 人</span>
        <span>区外 {{ totals.outside }} · 未计入 {{ totals.excluded }}</span>
      </div>
      <p v-else-if="!risksOnly && !query.trim() && dataAvailable === false" class="area-summary">数据暂不可用，人数暂停统计</p>
      <ul ref="results">
        <li v-if="!risksOnly && !query.trim()">
          <button type="button" class="map-result" @click="close(); emit('reset')"><Aim aria-hidden="true" />全部站场</button>
        </li>
        <li v-for="item in matches.slice(0, limit)" :key="item.key" :class="{ active: item.kind === 'area' && areaCode === item.id }">
          <button type="button" class="map-result" :aria-describedby="totals && item.kind === 'area' ? `${panelId}-${item.id}` : undefined"
            :aria-label="`定位${types[item.kind]} ${item.name} ${item.id}`" @click="choose(item)">
            <small v-if="!risksOnly && query.trim()">{{ types[item.kind] }}</small>
            <span>{{ item.name }}<em v-if="(risksOnly || query.trim()) && item.detail">{{ item.detail }}</em></span>
            <b v-if="totals && item.kind === 'area'" :id="`${panelId}-${item.id}`" class="area-count">{{ totals.counts.get(item.id)?.label }}</b>
          </button>
          <button v-if="item.kind === 'person'" type="button" class="direct-follow" :aria-label="`直接跟随${item.name}`" @click="choose(item, true)">跟随</button>
        </li>
        <li v-if="matches.length > limit"><button class="map-result" type="button" @click="limit += pageSize">显示更多</button></li>
      </ul>
      <small v-if="!risksOnly && !query.trim() && totals" class="count-note">仅统计本图有效位置，离线、无信号和过期点不计入。</small>
    </component>
  </div>
</template>

<style scoped>
.map-navigator, .map-find {
  position: absolute; z-index: 34; color: #294963; background: white; border: 1px solid #cfdae5;
  border-radius: 9px; padding: 3px; box-shadow: 0 2px 8px #263c5514; line-height: 1.4;
}
.map-navigator { top: 10px; left: 10px; display: flex; align-items: center; font-size: 12px; font-weight: 600; }
@media (pointer: fine) {
  .map-find:has(.area-summary) .map-result { min-height: 31px; }
}
button, .map-query { display: flex; align-items: center; gap: 6px; padding: 0 8px; min-height: 32px; }
button { border: none; border-radius: 6px; background: transparent; cursor: pointer; color: inherit; font: inherit; }
button:hover, button:focus-visible, .active { color: #065a82; background: #eaf5fc; }
button:focus-visible, input:focus-visible { outline: 2px solid #07739c; outline-offset: -2px; }
svg { flex: none; width: 16px; height: 16px; }
.area-switch span { white-space: nowrap; max-width: 9em; overflow: hidden; text-overflow: ellipsis; }
.area-switch svg:last-child { width: 12px; }
.risk-switch.is-visible { color: var(--risk-ink); }
.risk-switch.is-visible span { border-bottom: 2px dotted currentColor; }
@container site-map (max-width: 970px) { .risk-switch span { display: none; } }
@container site-map (max-width: 710px) { .area-switch span, .area-switch svg:last-child { display: none; } }
@container site-map (max-width: 365px) { .map-navigator button { padding: 0 4px; min-width: 24px; } }
.search-switch { margin-left: 2px; box-shadow: -1px 0 #dfe7ee; }
.map-find { box-sizing: border-box; top: calc(100% + 6px); left: -1px; display: flex; flex-direction: column;
  width: min(350px, 100cqw - 22px); max-height: min(450px, 100cqh - 68px); padding: 6px; box-shadow: 0 6px 20px #18385124; }
.map-query { flex: none; border-radius: 6px; padding: 1px 3px 1px 8px; background: #f2f6f9; }
.area-summary { font-size: 11px; margin: 0; padding: 3px 8px 6px; color: #35526e; display: flex; justify-content: space-between; gap: 6px; flex-wrap: wrap; }
.area-count { margin-left: auto; font-size: 11px; font-weight: 600; flex: none; color: #00626b; font-variant-numeric: tabular-nums; }
.count-note { margin: 4px 8px; }
input { min-width: 0; flex: 1; height: 32px; font: inherit; font-weight: 400; font-size: 14px; color: #193851; border: 0; background: transparent; }
.map-find-status { font-size: 11px; font-weight: 500; color: #4d657b; padding: 6px 8px 4px; }
ul { list-style: none; margin: 0; padding: 0; overflow: auto; overscroll-behavior: contain; }
li { display: flex; align-items: center; border-radius: 6px; }
.map-result { flex: 1; text-align: left; min-width: 0; min-height: 35px; padding: 5px 8px; gap: 10px; }
.map-result span { overflow-wrap: anywhere; }
small, em { font-size: 11px; font-style: normal; font-weight: 400; color: #52677a; }
small { flex: none; }
em { display: block; margin-top: 1px; }
.direct-follow { color: #00628c; flex: none; }
@container site-map (max-width: 620px) {
  .map-navigator { top: 6px; left: 6px; }
  .area-switch span { max-width: 9em; }
}
@container site-map (max-width: 540px) {
  .area-switch span, .area-switch svg:last-child { display: none; }
}
@container site-map (max-height: 260px) {
  .map-find-status:has(+ .area-summary), .count-note { display: none; }
  .map-find { top: 0; max-height: calc(100cqh - 16px); width: min(340px, 100cqw - 16px); }
}
@media (pointer: coarse) {
  button, .map-result { min-height: 40px; min-width: 38px; }
  input { font-size: 16px; }
}
</style>
