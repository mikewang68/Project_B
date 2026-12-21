<script setup lang="ts">
import { computed, shallowRef } from 'vue'
import { areaAnchorPoint, resolveAreaCodes } from '@/adapters/siteAreaMatch'
import SiteZoneMiniMap, {
  type MiniMapMarker,
  type MiniMapZoneOverlay,
} from '@/components/shared/SiteZoneMiniMap.vue'
import type { DeviceCategory, DeviceKind, OpsDevice } from '@/types/operations'

const props = defineProps<{ categories: DeviceCategory[] }>()
const emit = defineEmits<{ diagnose: [device: OpsDevice] }>()

const kindFilter = shallowRef<'全部' | DeviceKind>('全部')
const abnormalOnly = shallowRef(false)

const allDevices = computed(() => props.categories.flatMap((c) => c.devices))
const deviceById = computed(() => new Map(allDevices.value.map((d) => [d.id, d])))

const visibleDevices = computed(() =>
  allDevices.value.filter((d) => {
    if (kindFilter.value !== '全部' && d.kind !== kindFilter.value) return false
    if (abnormalOnly.value && d.state === 'normal') return false
    return true
  }),
)

function markerKind(kind: DeviceKind): MiniMapMarker['kind'] {
  if (kind === '摄像头') return 'camera'
  if (kind === '定位基站') return 'station'
  if (kind === '雷达') return 'radar'
  return 'pin'
}

function markerTone(state: OpsDevice['state']): MiniMapMarker['tone'] {
  if (state === 'fault') return 'danger'
  if (state === 'degraded') return 'warning'
  if (state === 'offline') return 'offline'
  return 'normal'
}

const groupedByZone = computed(() => {
  const groups = new Map<string, OpsDevice[]>()
  for (const device of visibleDevices.value) {
    const code = resolveAreaCodes(device.area)[0] ?? 'UNMAPPED'
    const list = groups.get(code)
    if (list) list.push(device)
    else groups.set(code, [device])
  }
  return groups
})

const markers = computed<MiniMapMarker[]>(() => {
  const list: MiniMapMarker[] = []
  for (const [code, devices] of groupedByZone.value.entries()) {
    devices.forEach((device, idx) => {
      const pos = areaAnchorPoint(code, idx, devices.length)
      const isAbnormal = device.state !== 'normal'
      list.push({
        id: device.id,
        x: pos.x,
        y: pos.y,
        label: isAbnormal || (kindFilter.value !== '全部' && devices.length <= 4) ? device.id : undefined,
        tone: markerTone(device.state),
        kind: markerKind(device.kind),
        pulse: isAbnormal,
        interactive: true,
        title: `${device.id} ${device.name}（${device.kind} · ${device.area || '未分区'} · ${device.state === 'normal' ? '正常' : device.issue || '异常'}）`,
      })
    })
  }
  return list
})

const zones = computed<MiniMapZoneOverlay[]>(() => {
  const overlays: MiniMapZoneOverlay[] = []
  for (const [code, devices] of groupedByZone.value.entries()) {
    if (code === 'UNMAPPED') continue
    const abnormal = devices.filter((d) => d.state !== 'normal')
    const hasFault = abnormal.some((d) => d.state === 'fault' || d.state === 'offline')
    overlays.push({
      code,
      tone: hasFault ? 'high' : abnormal.length ? 'mid' : 'low',
      tooltip: `${devices.length} 台设备（异常 ${abnormal.length} 台）`,
    })
  }
  return overlays
})

const abnormalCount = computed(() => visibleDevices.value.filter((d) => d.state !== 'normal').length)

function handleSelectMarker(id: string): void {
  const found = deviceById.value.get(id)
  if (found) emit('diagnose', found)
}
</script>

<template>
  <div class="ops-site-map">
    <div class="ops-site-map__toolbar">
      <div class="ops-site-map__kinds">
        <button
          type="button"
          :class="{ active: kindFilter === '全部' }"
          @click="kindFilter = '全部'"
        >全部 ({{ allDevices.length }})</button>
        <button
          v-for="cat in categories"
          :key="cat.kind"
          type="button"
          :class="{ active: kindFilter === cat.kind }"
          @click="kindFilter = cat.kind"
        >{{ cat.kind }} ({{ cat.total }})</button>
      </div>
      <label class="ops-site-map__only">
        <input v-model="abnormalOnly" type="checkbox" />
        <span>仅看异常 ({{ abnormalCount }})</span>
      </label>
    </div>

    <SiteZoneMiniMap
      :zones="zones"
      :markers="markers"
      :show-zone-labels="false"
      @select-marker="handleSelectMarker"
    />

    <div class="ops-site-map__legend">
      <span><i data-tone="normal"></i>正常</span>
      <span><i data-tone="warning"></i>降级</span>
      <span><i data-tone="danger"></i>故障</span>
      <span><i data-tone="offline"></i>离线</span>
      <em>点位按设备所属区域示意 · 点击任意设备图标打开诊断</em>
    </div>
  </div>
</template>

<style scoped>
.ops-site-map {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ops-site-map__toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.ops-site-map__kinds {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.ops-site-map__kinds button {
  height: 25px;
  padding: 0 9px;
  border: 1px solid var(--color-border);
  border-radius: 999px;
  background: #fafbfc;
  color: var(--color-text-secondary);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}

.ops-site-map__kinds button.active {
  border-color: var(--color-primary);
  background: var(--color-primary-soft);
  color: var(--color-primary);
  font-weight: 700;
}

.ops-site-map__only {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--color-text-secondary);
  font-size: 13px;
  font-weight: 650;
  cursor: pointer;
  white-space: nowrap;
}

.ops-site-map__legend {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  color: var(--color-text-tertiary);
  font-size: 12px;
}

.ops-site-map__legend span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.ops-site-map__legend i {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  display: inline-block;
}

.ops-site-map__legend i[data-tone="normal"] { background: #67c23a; }
.ops-site-map__legend i[data-tone="warning"] { background: #e6a23c; }
.ops-site-map__legend i[data-tone="danger"] { background: #f56c6c; }
.ops-site-map__legend i[data-tone="offline"] { background: #909399; }

.ops-site-map__legend em {
  margin-left: auto;
  font-style: normal;
}
</style>
