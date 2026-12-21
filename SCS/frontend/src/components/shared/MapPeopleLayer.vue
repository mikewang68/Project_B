<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, shallowRef, useTemplateRef } from 'vue'
import PersonnelMarker from '@/components/overview/PersonnelMarker.vue'
import { positionLabel } from '@/adapters/positionSummary'
import type { PersonnelPoint } from '@/types/overview'
import {
  clusterPersonnel,
  DEFAULT_PEOPLE_CLUSTER_DISTANCE,
  highestPersonnelRiskState,
  personnelPixelDistance,
  personnelRiskState,
  type PersonnelCluster,
} from './mapPeopleCluster'

interface Props {
  people: PersonnelPoint[]
  selectedId?: string | undefined
  dataAvailable?: boolean
  playback?: boolean
  width: number
  height: number
}

interface PersonItem {
  kind: 'person'
  key: string
  person: PersonnelPoint
}

interface ClusterItem extends PersonnelCluster {
  kind: 'cluster'
}

type RenderItem = PersonItem | ClusterItem

const props = withDefaults(defineProps<Props>(), { dataAvailable: true })
function sourceLabel(person: PersonnelPoint) {
  return props.playback && person.id === props.selectedId ? '历史回放' : positionLabel(person, props.dataAvailable)
}
const emit = defineEmits<{
  select: [person: PersonnelPoint]
  focus: [points: PersonnelPoint[]]
}>()

const root = useTemplateRef<HTMLElement>('root')
const list = useTemplateRef<HTMLDivElement>('list')
const active = shallowRef<{ key: string; ids: string[] }>()
const usePopover = shallowRef(typeof HTMLElement !== 'undefined' && 'showPopover' in HTMLElement.prototype)

const selectedPerson = computed(() => props.people.find(person => person.id === props.selectedId))
const items = computed<RenderItem[]>(() => {
  const selected = selectedPerson.value
  const remaining = selected
    ? props.people.filter(person => person.id !== selected.id)
    : props.people
  const clusters = clusterPersonnel(remaining, props.width, props.height)
  const rendered: RenderItem[] = selected
    ? [{ kind: 'person', key: selected.id, person: selected }]
    : []
  let selectedOverlapIndex = -1
  if (selected) {
    let closestDistance = Number.POSITIVE_INFINITY
    clusters.forEach((cluster, clusterIndex) => {
      const distance = Math.min(...cluster.people.map(person =>
        personnelPixelDistance(selected, person, props.width, props.height)))
      if (distance <= DEFAULT_PEOPLE_CLUSTER_DISTANCE && distance < closestDistance) {
        closestDistance = distance
        selectedOverlapIndex = clusterIndex
      }
    })
  }

  clusters.forEach((cluster, clusterIndex) => {
    const selectedOverlaps = selected !== undefined && clusterIndex === selectedOverlapIndex
    if (selectedOverlaps) {
      const direction = selected.x > 75 ? -1 : 1
      const offset = props.width ? (26 / props.width) * 100 * direction : 0
      const shiftedX = Math.max(2, Math.min(98, selected.x + offset))
      // 选中人员已单独绘制，聚合点仅统计其余重叠人员，避免 1 + 2 看起来像 3 人。
      if (cluster.people.length === 1) {
        const other = cluster.people[0]
        if (other) {
          rendered.push({ kind: 'person', key: other.id, person: { ...other, x: shiftedX, y: selected.y } })
        }
        return
      }
      rendered.push({
        kind: 'cluster',
        ...cluster,
        x: shiftedX,
        y: selected.y,
        state: highestPersonnelRiskState(cluster.people),
      })
      return
    }
    if (cluster.people.length === 1) {
      const person = cluster.people[0]
      if (person) rendered.push({ kind: 'person', key: person.id, person })
      return
    }
    rendered.push({ kind: 'cluster', ...cluster })
  })
  return rendered
})

// 放大后原聚合按钮可能消失。保留点击时的成员编号，名单内容取最新上报。
const activeMembers = computed(() => {
  if (!active.value) return []
  const byId = new Map(props.people.map(person => [person.id, person]))
  return active.value.ids.map(id => byId.get(id)).filter((p): p is PersonnelPoint => !!p)
})

function closeCluster() {
  active.value = undefined
}

function positionList(panel: HTMLDivElement, anchor: DOMRect) {
  // 不支持顶层弹出时，名单在放大的底图中定位，仍需限制在可见画布内。
  const canvas = root.value?.closest<HTMLElement>('.shared-map-canvas')
  const bounds = !usePopover.value && canvas ? canvas.getBoundingClientRect() : null
  const origin = !usePopover.value ? root.value?.getBoundingClientRect() : null
  const scale = bounds && canvas?.clientWidth ? bounds.width / canvas.clientWidth || 1 : 1
  const width = bounds ? bounds.width / scale : usePopover.value ? window.innerWidth : props.width
  const height = bounds ? bounds.height / scale : usePopover.value ? window.innerHeight : props.height
  const x = bounds?.left ?? 0, y = bounds?.top ?? 0
  const panelWidth = Math.min(240, Math.max(1, width - 16))
  panel.style.width = `${panelWidth}px`
  panel.style.maxHeight = `${Math.max(1, height - 16)}px`
  const panelHeight = panel.offsetHeight || Math.min(height - 16, activeMembers.value.length * 42 + 58)
  let left = (anchor.right - x) / scale + 8
  if (left + panelWidth > width - 8) left = (anchor.left - x) / scale - panelWidth - 8
  const top = Math.max(8, Math.min((anchor.top - y) / scale, height - panelHeight - 8))
  panel.style.left = `${Math.max(8, left) + (x - (origin?.left ?? 0)) / scale}px`
  panel.style.top = `${top + (y - (origin?.top ?? 0)) / scale}px`
}

async function selectCluster(event: MouseEvent, cluster: ClusterItem) {
  const anchor = (event.currentTarget as HTMLElement).getBoundingClientRect()
  if (active.value?.key === cluster.key && (!usePopover.value || list.value?.matches(':popover-open'))) {
    closeCluster()
    return
  }
  active.value = { key: cluster.key, ids: cluster.people.map(person => person.id) }
  emit('focus', cluster.people)
  await nextTick()
  const panel = list.value
  if (!panel || active.value?.key !== cluster.key) return
  if (usePopover.value) {
    try {
      panel.showPopover()
    } catch {
      usePopover.value = false
      await nextTick()
    }
  }
  positionList(panel, anchor)
}

function syncPopover() {
  if (usePopover.value && list.value && !list.value.matches(':popover-open')) closeCluster()
}

function selectPerson(person: PersonnelPoint): void {
  emit('select', person)
  closeCluster()
}

function onDocumentClick(event: PointerEvent): void {
  if (!active.value) return
  const target = event.target
  if (target instanceof Node && (root.value?.contains(target) || list.value?.contains(target))) return
  closeCluster()
}

function onDocumentKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape' && active.value) closeCluster()
}

onMounted(() => {
  document.addEventListener('pointerdown', onDocumentClick, true)
  document.addEventListener('keydown', onDocumentKeydown)
})

onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', onDocumentClick, true)
  document.removeEventListener('keydown', onDocumentKeydown)
})
</script>

<template>
  <div ref="root" class="map-people-layer" aria-label="地图人员">
    <template v-for="item in items" :key="item.key">
      <PersonnelMarker
        v-if="item.kind === 'person'"
        :person="item.person"
        :source="sourceLabel(item.person)"
        :selected="item.person.id === selectedId"
        @select="selectPerson"
      />
      <button
        v-else
        class="map-people__cluster"
        :class="`is-${item.state}`"
        :style="{ left: `${item.x}%`, top: `${item.y}%` }"
        :data-cluster-key="item.key"
        :data-count="item.people.length"
        :aria-expanded="active?.key === item.key"
        :aria-label="`附近有${item.people.length}名人员，打开名单`"
        aria-haspopup="listbox"
        type="button"
        @click.stop="selectCluster($event, item)"
      >
        <span class="map-people__cluster-count">{{ item.people.length }}</span>
      </button>
    </template>

    <div
      v-if="activeMembers.length"
      ref="list"
      class="map-people__list"
      :class="{ 'is-fallback': !usePopover }"
      :popover="usePopover ? 'auto' : undefined"
      @toggle="syncPopover"
      @wheel.stop
      role="listbox"
      aria-label="聚合人员名单"
      @pointerdown.stop
      @click.stop
    >
      <div class="map-people__list-heading">
        <b>{{ activeMembers.length }} 名人员</b>
        <span>选择人员查看详情</span>
      </div>
      <button
        v-for="person in activeMembers"
        :key="person.id"
        class="map-people__person-option"
        :data-person-id="person.id"
        role="option"
        type="button"
        @click="selectPerson(person)"
      >
        <i :class="`is-${personnelRiskState(person)}`"></i>
        <span><b>{{ person.name }} · {{ sourceLabel(person) }}</b><small>{{ person.area }} · {{ person.zoneStatusLabel || person.risk }}</small></span>
      </button>
    </div>
  </div>
</template>

<style scoped>
.map-people-layer { position: absolute; inset: 0; z-index: 14; pointer-events: none; }
.map-people-layer :deep(.personnel-marker) { pointer-events: auto; }
.map-people__cluster {
  width: 34px; height: 34px; display: grid; place-items: center; position: absolute; z-index: 12;
  padding: 0; border: 3px solid #fff; border-radius: 50%; color: #fff; background: var(--color-success);
  box-shadow: 0 5px 13px rgb(31 45 61 / 24%); cursor: pointer; pointer-events: auto;
  transform: translate(-50%, -50%); transition: left .25s ease, top .25s ease, transform .18s ease;
}
.map-people__cluster:hover, .map-people__cluster:focus-visible { transform: translate(-50%, -50%) scale(1.1); outline: none; }
.map-people__cluster.is-warning { background: var(--color-warning); }
.map-people__cluster.is-danger { background: var(--color-danger); }
.map-people__cluster.is-offline { background: var(--color-info); }
.map-people__cluster-count { font-size: 13px; font-weight: 800; line-height: 1; }
.map-people__list {
  position: fixed; inset: auto; z-index: 100; width: min(240px, calc(100vw - 16px)); max-height: calc(100vh - 16px);
  box-sizing: border-box; margin: 0; padding: 7px; overflow: auto; border: 1px solid var(--color-border);
  border-radius: 11px; color: var(--color-text); background: rgb(255 255 255 / 98%);
  box-shadow: 0 12px 30px rgb(31 45 61 / 24%); pointer-events: auto;
}
.map-people__list.is-fallback { position: absolute; }
.map-people__list-heading { display: flex; flex-direction: column; gap: 2px; padding: 5px 8px 7px; border-bottom: 1px solid var(--color-border-light); }
.map-people__list-heading b { font-size: 12px; }
.map-people__list-heading span { color: var(--color-text-tertiary); font-size: 13px; }
.map-people__person-option {
  width: 100%; display: flex; align-items: center; gap: 8px; padding: 8px; border: 0; border-radius: 7px;
  color: var(--color-text); background: transparent; text-align: left; cursor: pointer; font: inherit;
}
.map-people__person-option:hover, .map-people__person-option:focus-visible { background: var(--color-primary-faint); outline: none; }
.map-people__person-option > i { width: 8px; height: 8px; flex: 0 0 auto; border-radius: 50%; background: var(--color-success); }
.map-people__person-option > i.is-warning { background: var(--color-warning); }
.map-people__person-option > i.is-danger { background: var(--color-danger); }
.map-people__person-option > i.is-offline { background: var(--color-info); }
.map-people__person-option span { min-width: 0; }
.map-people__person-option b, .map-people__person-option small { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.map-people__person-option b { font-size: 13px; }
.map-people__person-option small { margin-top: 2px; color: var(--color-text-tertiary); font-size: 12px; }

@supports not selector(:popover-open) {
  .map-people__list[popover] { display: block; }
}
</style>
