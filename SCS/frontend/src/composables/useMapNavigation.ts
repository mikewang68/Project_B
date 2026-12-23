import { computed, nextTick, shallowRef, watch, type Ref } from 'vue'
import { mapAreas, type MapTarget } from '@/adapters/mapSearch'
import { isMapPoint } from '@/adapters/overview'
import type { EquipmentPoint, PersonnelPoint } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'
import type { useMapTools } from './useMapTools'
import type { useMapViewport } from './useMapViewport'
import { useMapMemory } from './useMapMemory'

interface MapData {
  people: PersonnelPoint[]
  equipment: EquipmentPoint[]
  fences: FenceRecord[]
  showEquipment: boolean
  selectedPersonId: string
  selectedFenceId: string
}

export function useMapNavigation(
  data: MapData,
  viewport: ReturnType<typeof useMapViewport>,
  tools: ReturnType<typeof useMapTools>,
  onPerson: (person: PersonnelPoint) => void,
  onScopeChange: () => void,
  view25d?: Ref<boolean>,
) {
  const { layers, highlight, following, measuring, toggleFollow, dismissLocation, focusGroup } = tools
  const areaCode = shallowRef('')
  const picked = shallowRef<MapTarget>()
  const pendingFollow = shallowRef(false)
  useMapMemory(viewport, layers, areaCode,
    () => !!highlight.value || following.value || measuring.value || pendingFollow.value || picked.value?.kind === 'person',
    () => {
      clearDestination()
      following.value = false
      if (measuring.value) tools.toggleMeasure()
      dismissLocation()
      onScopeChange()
    },
    view25d)

  // 搜索只在用户点击时聚焦。之后按 ID 读取坐标，避免上次搜索结果停在旧位置。
  const destination = computed<MapTarget | undefined>(() => {
    if (highlight.value || following.value) return undefined
    const item = picked.value
    if (!item) return mapAreas.find(area => area.id === areaCode.value)
    if (item.kind === 'building') return item
    if (item.kind === 'risk') return layers.risks ? item : undefined
    if (item.kind === 'fence') {
      const fence = data.fences.find(f => f.id === item.id)
      if (!layers.fences || !fence || fence.polygon.length < 3 || !fence.polygon.every(isMapPoint)) return undefined
      return { ...item, name: fence.name, points: fence.polygon }
    }
    const point = item.kind === 'person'
      ? layers.people && data.people.find(p => p.id === item.id)
      : layers.equipment && data.showEquipment && data.equipment.find(e => e.id === item.id)
    if (!point || !isMapPoint(point)) return undefined
    return { ...item, name: point.name, points: [point] }
  })
  function clearDestination() {
    areaCode.value = ''
    picked.value = undefined
    pendingFollow.value = false
  }
  function clearPicked() {
    picked.value = undefined
    pendingFollow.value = false
  }
  function selectArea(code: string) {
    if (!code) {
      resetMap()
      return
    }
    const target = mapAreas.find(area => area.id === code)
    if (target) void navigate(target)
  }
  function beginPan() {
    following.value = false
    if (picked.value?.kind === 'person') clearDestination()
  }
  watch(viewport.dragging, active => { if (active) beginPan() }, { flush: 'sync' })
  function resetMap() {
    clearDestination()
    following.value = false
    viewport.reset()
  }
  async function navigate(item: MapTarget, follow = false) {
    if (!item.points.length || !item.points.every(isMapPoint)) return
    if (measuring.value) tools.toggleMeasure()
    dismissLocation()
    following.value = false
    pendingFollow.value = follow
    picked.value = item.kind === 'area' ? undefined : item
    areaCode.value = item.kind === 'area' ? item.id : ''
    if (item.kind === 'risk') layers.risks = true
    if (item.kind === 'equipment') layers.equipment = true
    if (item.kind === 'fence') layers.fences = true
    if (item.kind === 'person') {
      const person = data.people.find(p => p.id === item.id)
      if (!person || !isMapPoint(person)) return clearDestination()
      layers.people = true
      onPerson(person)
      // 父页面在切换人员时先退出旧轨迹回放，然后才能跟随新人员。
      await nextTick()
      if (picked.value !== item) return
      if (follow && !highlight.value && destination.value) toggleFollow()
    }
    pendingFollow.value = false
    if (destination.value) focusGroup(destination.value.points)
  }
  watch([highlight, following], ([alert, tracking]) => {
    if (alert || tracking) clearDestination()
  })
  watch(() => data.selectedPersonId, id => {
    if (id && !(picked.value?.kind === 'person' && picked.value.id === id)) clearDestination()
  })
  watch(() => data.selectedFenceId, (id, previous) => {
    if (previous && id !== previous) clearDestination()
  })
  watch(destination, target => {
    if (!target && picked.value && !pendingFollow.value) picked.value = undefined
  })
  return { areaCode, destination, clearDestination, clearPicked, beginPan, resetMap, navigate, selectArea }
}
