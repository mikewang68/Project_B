<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { resolveAlertLocation } from '@/adapters/alertLocation'
import { mapFences } from '@/adapters/overview'
import { resolveAreaCodes } from '@/adapters/siteAreaMatch'
import { overviewApi } from '@/api/overview'
import SiteZoneMiniMap, {
  type MiniMapMarker,
  type MiniMapPolygon,
  type MiniMapZoneOverlay,
} from '@/components/shared/SiteZoneMiniMap.vue'
import { useAuthStore } from '@/stores/auth'
import type { AlertEvent } from '@/types/alert'
import type { OverviewMapDto } from '@/types/overview'

const props = defineProps<{ alert: AlertEvent }>()
const emit = defineEmits<{ locate: [] }>()

const auth = useAuthStore()
const canOverview = computed(() => auth.canPage('/overview'))
const mapSnapshot = shallowRef<OverviewMapDto | null>(null)
let reqSeq = 0

watch(
  [() => props.alert.id, canOverview],
  ([, allowed]) => {
    const token = ++reqSeq
    if (!allowed) {
      mapSnapshot.value = null
      return
    }
    void overviewApi.getMap()
      .then((data) => {
        if (token === reqSeq) mapSnapshot.value = data
      })
      .catch(() => {
        if (token === reqSeq) mapSnapshot.value = null
      })
  },
  { immediate: true },
)

const resolved = computed(() => {
  const snap = mapSnapshot.value
  if (!snap) return null
  return resolveAlertLocation(props.alert, {
    people: snap.people,
    equipment: snap.equipment,
    fences: mapFences(snap),
  }, 1)
})

const areaCodes = computed(() => resolveAreaCodes(props.alert.area))
const riskTone = computed<'danger' | 'warning'>(() =>
  props.alert.risk === '紧急' || props.alert.risk === '严重' ? 'danger' : 'warning',
)

const zones = computed<MiniMapZoneOverlay[]>(() => {
  if (resolved.value?.context?.fence || resolved.value?.points?.length) {
    return areaCodes.value.map((code) => ({ code, tone: 'low' }))
  }
  return areaCodes.value.map((code) => ({
    code,
    tone: riskTone.value === 'danger' ? 'high' : 'mid',
    tooltip: `告警所属区域 · ${props.alert.area}`,
  }))
})

const polygons = computed<MiniMapPolygon[]>(() => {
  const fence = resolved.value?.context?.fence
  if (!fence?.polygon?.length) return []
  return [{
    id: fence.id,
    points: fence.polygon,
    tone: riskTone.value,
  }]
})

const markers = computed<MiniMapMarker[]>(() => {
  const loc = resolved.value
  if (!loc) return []
  const list: MiniMapMarker[] = []
  const people = loc.context?.people ?? []
  const equipment = loc.context?.equipment ?? []
  for (const p of people) {
    list.push({
      id: `p-${p.id}`,
      x: p.x,
      y: p.y,
      label: p.name || p.id,
      tone: riskTone.value,
      pulse: true,
    })
  }
  for (const e of equipment) {
    list.push({
      id: `e-${e.id}`,
      x: e.x,
      y: e.y,
      label: e.name || e.id,
      tone: riskTone.value,
      pulse: true,
    })
  }
  if (!list.length && loc.points.length) {
    const anchor = loc.points[0]!
    list.push({
      id: `pt-${props.alert.id}`,
      x: anchor.x,
      y: anchor.y,
      label: props.alert.target || '事发位置',
      tone: riskTone.value,
      pulse: true,
    })
  }
  return list
})

const cropPoints = computed(() => {
  const loc = resolved.value
  if (loc?.points?.length) return loc.points
  const fence = loc?.context?.fence
  if (fence?.polygon?.length) return fence.polygon
  return []
})

const caption = computed(() => {
  if (resolved.value?.label) return resolved.value.label
  if (areaCodes.value.length) return `按告警所属区域示意 · ${props.alert.area}`
  return `告警区域：${props.alert.area || '未标注'}`
})
</script>

<template>
  <section class="alert-mini-location" aria-label="事发位置预览">
    <header class="alert-mini-location__head">
      <div>
        <h4>事发位置预览</h4>
        <small>{{ caption }}</small>
      </div>
      <button v-if="canOverview" type="button" class="alert-mini-location__btn" @click="emit('locate')">
        态势大图定位 ↗
      </button>
    </header>
    <SiteZoneMiniMap
      :zones="zones"
      :polygons="polygons"
      :markers="markers"
      :crop-points="cropPoints"
      :show-zone-labels="!markers.length"
      compact
    />
  </section>
</template>

<style scoped>
.alert-mini-location {
  margin: 12px 0;
  padding: 11px 12px;
  border: 1px solid #e4ecf4;
  border-radius: 13px;
  background: #f9fbfd;
}

.alert-mini-location__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
}

.alert-mini-location__head h4 {
  margin: 0;
  font-size: 13px;
  font-weight: 700;
  color: var(--color-text);
}

.alert-mini-location__head small {
  display: block;
  margin-top: 2px;
  color: var(--color-text-tertiary);
  font-size: 12px;
}

.alert-mini-location__btn {
  flex: none;
  height: 26px;
  padding: 0 10px;
  border: 1px solid #cfe2f5;
  border-radius: 8px;
  background: #f2f8ff;
  color: var(--color-primary);
  font-size: 13px;
  font-weight: 650;
  cursor: pointer;
  white-space: nowrap;
}

.alert-mini-location__btn:hover {
  background: #e3f1ff;
}
</style>
