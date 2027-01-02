<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef } from 'vue'
import { useRoute } from 'vue-router'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'
import { fenceMetrics, offsetVertex, type SnapMode } from '@/components/fence/fenceGeometry'
import { sitePlan } from '@/generated/sitePlan'
import { ElMessage, ElMessageBox } from 'element-plus/es'
import { Delete, RefreshRight } from '@element-plus/icons-vue'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import FenceList, { type FenceFilterKey } from '@/components/fence/FenceList.vue'
import FenceDetailPanel from '@/components/fence/FenceDetailPanel.vue'
import FenceEditStepper from '@/components/fence/FenceEditStepper.vue'
import FencePublishDialog from '@/components/fence/FencePublishDialog.vue'
import type { FenceDraft, FencePoint, FenceRecord } from '@/types/fence'
import type { CadRisk, PlanPoint } from '@/types/sitePlan'
import { draftToPayload, fenceApi } from '@/api/fences'
import { collisionApi } from '@/api/collision'
import { isDomainLiveEvent, sharedLiveSocket } from '@/api/live'

const route = useRoute()
let pendingFenceId = typeof route?.query?.fence === 'string' ? route.query.fence.trim() : ''
const fences = ref<FenceRecord[]>([])
const fencesLoaded = ref(false)
const deviceOptions = ref<Array<{ id: string; name: string; type?: string; status?: string }>>([])
/** 已停用围栏默认不进入列表和地图；保留开关用于审计查看。 */
const showDisabled = ref(false)
const activeFilter = ref<FenceFilterKey>('all')
const selectedId = ref(pendingFenceId || 'FENCE-REBAR-HANDOVER')
const editing = ref(false)
const editingId = ref<string | null>(null)
const cadRiskSelected = ref(false)
const editPoints = shallowRef<FencePoint[]>([])
const pointHistory = shallowRef<{ points: FencePoint[]; selected: number | null }[]>([])
const selectedVertex = shallowRef<number | null>(null)
const snapMode = shallowRef<SnapMode>('auto')
const preview = shallowRef<FencePoint[] | null>(null)
let pendingLiveRefresh = false
const publishOpen = ref(false)
const mapCanvas = ref<{ locate?: () => void } | null>(null)
const draft = reactive<FenceDraft>({
  name: '',
  kind: '临时围栏',
  riskLevel: '一般',
  teams: '装卸一班',
  startsAt: '2026-09-03 08:00',
  endsAt: '2026-09-03 18:00',
  bufferDistance: 5.0,
  linkedDeviceIds: [],
})
let disposeLive: (() => void) | undefined
const visibleFences = computed(() => showDisabled.value
  ? fences.value
  : fences.value.filter((fence) => fence.status !== '已停用'))
const filteredFences = computed(() => {
  const list = visibleFences.value
  switch (activeFilter.value) {
    case 'tracks':
      return list.filter((f) => f.id.startsWith('FENCE-TRACK-'))
    case 'danger':
      return list.filter((f) => f.kind === '危险区域' && !f.id.startsWith('FENCE-TRACK-'))
    case 'equipment':
      return list.filter((f) => f.kind === '设备区域')
    case 'warning':
      return list.filter((f) => f.kind === '预警区域' || f.kind === '临时围栏' || f.kind === '授权区域')
    default:
      return list
  }
})
const disabledCount = computed(() => fences.value.filter((fence) => fence.status === '已停用').length)
const selectedFence = computed(() => visibleFences.value.find((fence) => fence.id === selectedId.value))
const isEditingExisting = computed(() => Boolean(editingId.value))
const canUndo = computed(() => pointHistory.value.length > 0 || editPoints.value.length > 0)

function toFencePoints(points: PlanPoint[]): FencePoint[] {
  const result = points.map(([x, y]) => ({ x, y }))
  const first = result[0]
  const last = result.at(-1)
  if (first && last && first.x === last.x && first.y === last.y) result.pop()
  return result
}

const cadRiskReferences = computed<CadRisk[]>(() => {
  if (!fencesLoaded.value || !editing.value || editingId.value) return []
  return sitePlan.risks.flatMap((risk) => {
    if (!risk.name.trim() || risk.partsPct.length !== 1 || risk.holesPct.length !== 0) return []
    const points = toFencePoints(risk.partsPct[0] ?? [])
    if (!validFenceBoundary(points)) return []
    if (risk.fenceId && fences.value.some(fence => fence.id === risk.fenceId)) return []
    return [risk]
  })
})

const metrics = computed(() => fenceMetrics(editing.value
  ? preview.value ?? editPoints.value
  : selectedFence.value?.polygon ?? []))
const editAreaText = computed(() => {
  const area = metrics.value?.area
  if (area == null) return '待闭合'
  return area >= 10000 ? `${(area / 10000).toFixed(2)} 万㎡` : `${area.toFixed(1)} ㎡`
})

function resetPoints(points: FencePoint[] = []): void {
  selectedVertex.value = null
  snapMode.value = 'auto'
  preview.value = null
  editPoints.value = points.map(point => ({ ...point }))
  pointHistory.value = []
}

// 草稿始终整组替换，拖动预览由地图独立维护，松手才产生一次历史。
function recordPointChange(next: FencePoint[]): void {
  const current = editPoints.value
  if (!editing.value || (current.length === next.length && current.every((point, i) =>
    point.x === next[i]?.x && point.y === next[i]?.y))) return
  pointHistory.value = [...pointHistory.value, { points: current, selected: selectedVertex.value }]
  if (next.length !== current.length) selectedVertex.value = next.length ? next.length - 1 : null
  editPoints.value = next.map(point => ({ ...point }))
}

function undoPoint(): void {
  if (!editing.value || !canUndo.value) return
  const last = pointHistory.value.at(-1)
  editPoints.value = last?.points ?? editPoints.value.slice(0, -1)
  selectedVertex.value = last ? last.selected : null
  pointHistory.value = pointHistory.value.slice(0, -1)
}

function addPoint(point: FencePoint): void {
  if (editPoints.value.some(p => Math.hypot(p.x - point.x, p.y - point.y) < 1e-9)) {
    ElMessage.warning('顶点已存在，围栏会自动闭合。如需在附近加点，请放大地图或选择自由模式')
    return
  }
  recordPointChange([...editPoints.value, point])
}

function nudge(east: number, north: number): void {
  if (selectedVertex.value == null) return
  const next = offsetVertex(editPoints.value, selectedVertex.value, east, north)
  if (next) recordPointChange(next)
  else ElMessage.warning('未移动顶点，请检查是否越界、重合或造成边界自交')
}

function selectFirstVisible(): void {
  if (!visibleFences.value.some((fence) => fence.id === selectedId.value)) {
    selectedId.value = visibleFences.value[0]?.id ?? ''
  }
}

async function loadFences(): Promise<void> {
  if (editing.value) {
    pendingLiveRefresh = true
    return
  }
  try {
    const records = await fenceApi.list()
    if (editing.value) {
      pendingLiveRefresh = true
      return
    }
    fences.value = records
    fencesLoaded.value = true
    if (pendingFenceId) {
      const requested = fences.value.find(fence => fence.id === pendingFenceId)
      pendingFenceId = ''
      if (requested) {
        if (requested.status === '已停用') showDisabled.value = true
        selectedId.value = requested.id
        return
      }
    }
    selectFirstVisible()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '围栏数据加载失败')
  }
}

function flushPendingLiveRefresh(): void {
  if (!pendingLiveRefresh || editing.value) return
  pendingLiveRefresh = false
  void loadFences()
}

function toggleDisabled(): void {
  showDisabled.value = !showDisabled.value
  selectFirstVisible()
}

function upsert(record: FenceRecord): void {
  const idx = fences.value.findIndex((f) => f.id === record.id)
  if (idx >= 0) fences.value.splice(idx, 1, record)
  else fences.value.unshift(record)
  selectedId.value = record.id
}

function changeFilter(key: FenceFilterKey): void {
  activeFilter.value = key
  if (filteredFences.value.length && !filteredFences.value.some((f) => f.id === selectedId.value)) {
    selectedId.value = filteredFences.value[0]!.id
  }
}

function selectFence(fence: FenceRecord): void {
  selectedId.value = fence.id
  cancelEdit()
}

function createFence(): void {
  editing.value = true
  editingId.value = null
  cadRiskSelected.value = false
  selectedId.value = ''
  resetPoints()
  Object.assign(draft, {
    name: '',
    kind: '临时围栏',
    riskLevel: '一般',
    teams: '装卸一班',
    startsAt: '2026-09-03 08:00',
    endsAt: '2026-09-03 18:00',
    bufferDistance: 5.0,
    linkedDeviceIds: [],
  })
}

function editFence(fence: FenceRecord): void {
  editing.value = true
  editingId.value = fence.id
  cadRiskSelected.value = false
  selectedId.value = fence.id
  resetPoints(fence.polygon)
  Object.assign(draft, {
    name: fence.name,
    kind: fence.kind,
    riskLevel: fence.riskLevel ?? '一般',
    teams: fence.teams,
    startsAt: fence.effectiveAt,
    endsAt: fence.expiresAt,
    bufferDistance: fence.bufferDistance ?? 5.0,
    linkedDeviceIds: [...(fence.linkedDeviceIds ?? [])],
  })
}

async function useCadRisk(riskId: string): Promise<void> {
  if (!editing.value || editingId.value) return
  const risk = cadRiskReferences.value.find(item => item.id === riskId)
  if (!risk) return
  cadRiskSelected.value = true
  resetPoints(toFencePoints(risk.partsPct[0] ?? []))
  Object.assign(draft, {
    name: risk.name,
    teams: '',
    startsAt: '',
    endsAt: '',
    bufferDistance: undefined,
  })
  await nextTick()
  mapCanvas.value?.locate?.()
  ElMessage.info('已载入 CAD 风险参考轮廓。缓冲距离、生效时间、失效时间和适用班组须人工核定')
}

function cancelEdit(): void {
  editing.value = false
  cadRiskSelected.value = false
  editingId.value = null
  resetPoints()
  flushPendingLiveRefresh()
}

async function ensureDraft(status: '草稿' | '待评审'): Promise<void> {
  if (editPoints.value.length < 3 || !draft.name.trim()) {
    ElMessage.warning('请填写围栏名称，并在地图上添加至少 3 个边界点')
    return
  }
  if (cadRiskSelected.value && (!draft.teams.trim() || !draft.startsAt.trim() || !draft.endsAt.trim() || draft.bufferDistance == null || !Number.isFinite(draft.bufferDistance) || draft.bufferDistance < 1 || draft.bufferDistance > 30)) {
    ElMessage.warning('请人工核定适用班组、生效时间、失效时间和缓冲距离')
    return
  }
  if (!validFenceBoundary(editPoints.value)) {
    ElMessage.warning('围栏边界无效，请检查顶点是否重合、共线或边界自交')
    return
  }
  try {
    const payload = {
      ...draftToPayload({ ...draft, polygon: [...editPoints.value] }),
      submitReview: status === '待评审',
    }
    let record: FenceRecord
    if (editingId.value) {
      record = await fenceApi.update(editingId.value, payload)
      ElMessage.success('围栏修改已保存')
    } else {
      record = await fenceApi.create(payload)
      ElMessage.success(status === '草稿' ? '围栏草稿已保存' : '围栏已提交评审')
    }
    upsert(record)
    cancelEdit()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '保存失败')
  }
}

function updateDraft(value: FenceDraft): void { Object.assign(draft, value) }

async function submitSelectedReview(): Promise<void> {
  const fence = selectedFence.value
  if (!fence) return
  if (!validFenceBoundary(fence.polygon)) {
    ElMessage.warning('围栏边界无效，请先编辑并修正顶点')
    return
  }
  try {
    upsert(await fenceApi.submitReview(fence.id))
    ElMessage.success(`${fence.id} 已提交评审`)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '提交评审失败')
  }
}
async function simulateFail(): Promise<void> {
  const fence = selectedFence.value; if (!fence) return
  try {
    upsert(await fenceApi.simulateMismatch(fence.id))
    ElMessage.warning('EDGE-03 当前规则版本与平台不一致，请重新下发')
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '模拟版本异常失败')
  }
}
async function retry(): Promise<void> {
  const fence = selectedFence.value; if (!fence) return
  try {
    upsert(await fenceApi.redeliver(fence.id, 'EDGE-03'))
    ElMessage.success('EDGE-03 重新下发成功，4 / 4 节点已同步')
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '重新下发失败')
  }
}
async function disableFence(): Promise<void> {
  const fence = selectedFence.value
  if (!fence) return
  try {
    await ElMessageBox.confirm(
      `停用后围栏「${fence.name}」将从边缘节点撤下，并停止参与人员闯入告警；历史版本保留。`,
      '停用围栏',
      { type: 'warning', confirmButtonText: '确认停用', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    upsert(await fenceApi.disable(fence.id))
    selectFirstVisible()
    ElMessage.success(`围栏 ${fence.id} 已停用，已从围栏列表隐藏`)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '停用失败')
  }
}

async function enableFence(): Promise<void> {
  const fence = selectedFence.value
  if (!fence) return
  try {
    await ElMessageBox.confirm(
      `重新启用后围栏「${fence.name}」将回到「待发布」，需重新发布到边缘节点后才会参与告警。`,
      '重新启用围栏',
      { type: 'info', confirmButtonText: '确认启用', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    const record = await fenceApi.enable(fence.id)
    showDisabled.value = false
    upsert(record)
    ElMessage.success(`围栏 ${fence.id} 已重新启用，请发布到边缘节点`)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '启用失败')
  }
}

async function published(): Promise<void> {
  const fence = selectedFence.value; if (!fence) return
  try {
    upsert(await fenceApi.publish(fence.id))
    ElMessage.success('围栏已发布，4 / 4 边缘节点下发成功')
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '发布失败')
  }
}

function loadDevices(): void {
  void collisionApi.devices()
    .then((list) => {
      deviceOptions.value = list.map((d) => ({ id: d.id, name: d.name, type: d.type, status: d.status }))
    })
    .catch(() => {})
}

onMounted(() => {
  void loadFences()
  loadDevices()
  sharedLiveSocket.connect()
  disposeLive = sharedLiveSocket.onMessage((raw) => {
    if (!isDomainLiveEvent(raw)) return
    const type = String(raw.type)
    if (type === 'fence.changed') void loadFences()
    if (type === 'collision.changed') {
      loadDevices()
    }
  })
})
onBeforeUnmount(() => disposeLive?.())
</script>

<template>
  <section class="page-content fence-page">
    <header class="module-intro header-actions-only"><div class="fence-summary"><span><i></i><b>4 / 4</b>边缘节点在线</span><span>规则版本已受控</span></div></header>
    <FenceEditStepper
      v-if="editing"
      :is-editing-existing="isEditingExisting"
      :cad-risk-selected="cadRiskSelected"
      :point-count="(preview ?? editPoints).length"
      :boundary-valid="Boolean(metrics)"
      :area-text="editAreaText"
      :draft="draft"
    />
    <div class="fence-workspace" :class="{ 'is-editing': editing }">
      <FenceList
        :fences="filteredFences"
        :selected-id="selectedId"
        :disabled-count="disabledCount"
        :show-disabled="showDisabled"
        :active-filter="activeFilter"
        @select="selectFence"
        @create="createFence"
        @toggle-disabled="toggleDisabled"
        @change-filter="changeFilter"
      />
      <article class="dashboard-card fence-map-card">
        <header class="workspace-card-header">
          <div>
            <span>FENCE PREVIEW</span>
            <h2>{{ editing ? (isEditingExisting ? '编辑围栏与隔离带' : '绘制围栏边界') : '围栏空间分布' }}</h2>
            <p>{{ editing ? '点击加点，拖动顶点或用方向键微调，按 Esc 取消拖动' : '选择左侧围栏查看对应范围、隔离带与规则状态' }}</p>
          </div>
          <button v-if="editing && editPoints.length" type="button" class="clear-point-button" @click="recordPointChange([])">
            <el-icon><Delete /></el-icon>清空点位
          </button>
        </header>
        <div class="fence-map-stage">
          <SafetyMapCanvas
            ref="mapCanvas"
            :fences="visibleFences"
            :selected-fence-id="selectedId"
            :edit-points="editPoints"
            :edit-buffer-distance="draft.bufferDistance"
            :editing="editing"
            :can-undo="canUndo"
            :show-equipment="false"
            @select-fence="selectFence"
            :snap-mode="snapMode"
            :selected-vertex-index="selectedVertex"
            @select-vertex="selectedVertex = $event"
            @preview-points="preview = $event"
            @invalid-vertex-move="ElMessage.warning($event)"
            @map-point="addPoint"
            @move-point="recordPointChange"
            @undo-point="undoPoint"
          />
        </div>
      </article>
      <FenceDetailPanel
        :fence="selectedFence"
        :editing="editing"
        :is-editing-existing="isEditingExisting"
        :draft="draft"
        :point-count="editPoints.length"
        :selected-vertex-index="selectedVertex"
        :selected-point="selectedVertex == null ? undefined : editPoints[selectedVertex]"
        :geometry-metrics="metrics"
        :cad-risks="cadRiskReferences"
        :device-options="deviceOptions"
        v-model:snap-mode="snapMode"
        @nudge="nudge"
        @use-cad-risk="useCadRisk"
        @update:draft="updateDraft"
        @edit="selectedFence && editFence(selectedFence)"
        @cancel="cancelEdit"
        @save="ensureDraft('草稿')"
        @review="editing ? ensureDraft('待评审') : submitSelectedReview()"
        @publish="publishOpen = true"
        @disable="disableFence"
        @enable="enableFence"
        @fail="simulateFail"
        @retry="retry"
      />
    </div>
    <div class="fence-page-note"><el-icon><RefreshRight /></el-icon><span><b>演示环境</b>围栏生命周期由 SCS 后端统一管理，支持隔离带预警与边缘节点下发。</span></div>
    <FencePublishDialog v-model="publishOpen" :fence="selectedFence" @completed="published" />
  </section>
</template>
