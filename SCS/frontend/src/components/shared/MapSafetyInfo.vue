<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, useTemplateRef, watch } from 'vue'
import { ArrowDown } from '@element-plus/icons-vue'
import type { PositionSummary } from '@/adapters/positionSummary'
import type { MapLocation } from '@/types/mapLocation'
import type { FencePoint } from '@/types/fence'

const props = defineProps<{
  position?: PositionSummary | undefined
  alert: MapLocation | null
  following: boolean
  playback: boolean
}>()
const emit = defineEmits<{ focus: [points: FencePoint[]] }>()
const details = useTemplateRef<HTMLDetailsElement>('details')
const context = computed(() => props.alert?.context)
const nearbySnapshots = computed(() => context.value?.nearby.filter(p => p.positionSource === 'snapshot').length ?? 0)
const objects = computed(() => {
  const link = context.value
  if (!link) return []
  return [
    ...link.people.map(point => ({ point, kind: '关联人员' })),
    ...link.equipment.map(point => ({ point, kind: '关联设备' })),
    ...link.nearby.map(point => ({ point, kind: '范围内其他人员' })),
  ]
})
const range = computed(() => [
  ...props.alert?.points ?? [], ...context.value?.fence?.polygon ?? [], ...objects.value.map(item => item.point),
])
function close(restore = false) {
  if (!details.value?.open) return
  details.value.open = false
  if (restore) details.value.querySelector('summary')?.focus({ preventScroll: true })
}
function focus(points: FencePoint[]) {
  close(true)
  emit('focus', points)
}
function outside(event: Event) {
  if (details.value && !event.composedPath().includes(details.value)) close()
}
watch([() => props.position?.person.id, () => props.alert?.key], () => close())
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
  <details ref="details" class="map-safety" :class="{ 'is-alert': context, 'is-caution': position?.caution }"
    :data-relation="position?.distance?.relation" @click.stop @keydown.esc.stop.prevent="close(true)">
    <summary>
      <template v-if="context">
        <strong>告警关联<small v-if="context.nearby.length"> · 另 {{ context.nearby.length }} 人</small></strong><span>{{ context.fence ? '围栏 1 · ' : '' }}人员 {{ context.people.length }} · 设备 {{ context.equipment.length }}</span>
      </template>
      <template v-else-if="position">
        <strong>{{ following ? '正在跟随 ' : '' }}{{ position.person.name }}</strong>
        <span>{{ playback ? '历史回放' : position.source }}<template v-if="!playback"> · {{ position.quality }}</template></span>
        <b v-if="!playback">{{ position.reading }}</b>
      </template>
      <ArrowDown aria-hidden="true" />
    </summary>
    <section v-if="context" class="map-safety-panel" aria-label="告警影响范围与关联对象" @wheel.stop>
      <p>红色为告警定位，关联对象取本次地图数据。当前范围不能还原事发时在场人员。</p>
      <button type="button" @click="focus(range)">查看全部关联范围</button>
      <button v-if="context.fence" type="button" @click="focus(context.fence.polygon)">
        <span>关联围栏</span><b>{{ context.fence.name || context.fence.id }}</b>
      </button>
      <p v-if="context.fence">{{ context.fence.bufferDistance != null ? `隔离带 ${context.fence.bufferDistance} 米` : '未提供隔离带宽度' }} · 另匹配 {{ context.nearby.length }} 人<template v-if="nearbySnapshots">（含台账 {{ nearbySnapshots }} 人）</template></p>
      <p v-else>无可核实的关联围栏，仅展示匹配对象。</p>
      <button v-for="{ point, kind } in objects" :key="`${kind}:${point.id}`" type="button" @click="focus([point])">
        <span>{{ kind }}</span><b>{{ point.name || point.id }} <small>{{ point.id }}{{ 'positionSource' in point && point.positionSource === 'snapshot' ? ' · 台账' : '' }}</small></b>
      </button>
    </section>
    <section v-else-if="position" class="map-safety-panel" aria-label="人员定位与危险围栏距离" @wheel.stop>
      <p v-if="playback">正在回放历史轨迹，暂停显示当前人员与围栏的距离。分区统计仍取最新人员数据。</p>
      <template v-else>
        <dl>
          <dt>位置来源</dt><dd>{{ position.source }}</dd>
          <dt>定位质量</dt><dd>{{ position.quality }}</dd>
          <dt>接收时间（北京）</dt><dd>{{ position.received || '未提供' }}</dd>
          <dt>手环状态</dt><dd>{{ position.person.braceletStatus || '未提供' }}</dd>
          <template v-if="position.distance">
            <dt>危险围栏</dt><dd>{{ position.distance.fence.name }}</dd>
            <dt>隔离带</dt><dd>{{ position.distance.fence.bufferDistance != null ? `${position.distance.fence.bufferDistance} 米` : '未提供' }}</dd>
          </template>
        </dl>
        <p>{{ position.reading }}</p>
        <button v-if="position.distance" type="button" @click="focus([position.person, ...position.distance.fence.polygon])">查看人员与围栏</button>
        <p v-if="position.distance">按 CAD 计算到边界的直线距离，待现场标定。{{ position.caution ? '请核实实际位置。' : '' }}</p>
      </template>
    </section>
  </details>
</template>

<style scoped>
.map-safety {
  position: absolute; z-index: 24; right: 10px; top: 58px; max-width: calc(100% - 20px);
  font-size: 12px; color: #294963; --accent: #00626b;
}
.map-safety.is-caution, .map-safety[data-relation='buffer'] { --accent: #905200; }
.map-safety.is-alert, .map-safety[data-relation='inside'], .map-safety[data-relation='boundary'] { --accent: #aa301f; }
.map-safety.is-alert { top: 101px; }
.map-safety[open] { z-index: 35; }
summary, .map-safety-panel {
  box-sizing: border-box; border: 1px solid #cfdae5; border-radius: 8px; background: #fff; box-shadow: 0 2px 8px #263c5514;
}
summary { display: flex; gap: 9px; align-items: center; cursor: pointer; padding: 7px 10px; line-height: 18px; }
summary::-webkit-details-marker { display: none; }
summary strong, summary b { color: var(--accent); }
summary strong { max-width: 12em; }
summary > :not(svg) { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
summary svg { width: 13px; height: 13px; flex: none; }
details[open] summary svg { transform: rotate(180deg); }
.map-safety-panel {
  position: absolute; top: calc(100% + 5px); right: 0; padding: 10px 12px; width: min(308px, 100cqw - 20px);
  max-height: calc(100cqh - 114px); overflow: auto; overscroll-behavior: contain; line-height: 1.55;
}
.is-alert .map-safety-panel { max-height: calc(100cqh - 155px); }
p { margin: 4px 0; color: #52677a; }
dl { display: grid; grid-template-columns: auto 1fr; gap: 5px 14px; margin: 0 0 8px; }
dd { margin: 0; text-align: right; font-weight: 600; overflow-wrap: anywhere; }
button {
  display: flex; align-items: center; justify-content: space-between; gap: 5px; min-height: 34px; padding: 5px 8px;
  margin: 4px 0; background: #eef5fa; border: 0; color: #065a82; font: inherit; width: 100%; border-radius: 5px; cursor: pointer;
}
button span { flex: none; }
button b { text-align: right; overflow-wrap: anywhere; }
button:hover { background: #d9edf9; }
summary:focus-visible, button:focus-visible { outline: 2px solid #07739c; outline-offset: -2px; }
@container site-map (max-width: 740px) {
  .map-safety { top: 53px; right: 6px; max-width: calc(100% - 12px); }
  .map-safety.is-alert { top: 94px; }
  summary { font-size: 11px; padding: 5px 6px; gap: 5px; }
  summary strong { max-width: 8em; }
}
@container site-map (max-width: 530px) {
  .map-safety:not(.is-alert) summary span { max-width: 9em; }
  .map-safety:not(.is-alert) { top: auto; bottom: 57px; }
  .map-safety.is-alert { top: 52px; left: 6px; right: auto; }
  .map-safety.is-alert:not([open]) summary span, .map-safety.is-alert:not([open]) summary small { display: none; }
  .map-safety.is-alert:not([open]) summary strong { max-width: 7em; }
}
@container site-map (max-height: 300px) or (max-width: 530px) {
  .map-safety[open], .map-safety.is-alert[open] { inset: 5px; display: block; }
  .map-safety[open] summary { max-width: 100%; }
  .map-safety[open] .map-safety-panel { min-height: 0; position: static; width: 100%; max-height: calc(100cqh - 53px); margin-top: 4px; }
}
</style>
