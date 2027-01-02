<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, useTemplateRef, watch } from 'vue'
import * as THREE from 'three'
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js'
import { UserFilled } from '@element-plus/icons-vue'
import { sitePlan } from '@/generated/sitePlan'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { TrackPoint } from '@/types/personnel'
import { fenceLabelAnchor, fenceMapLabel } from './fenceMapLabel'
import {
  buildSitePlan3DGroup,
  disposeObject3D,
  METRE_TO_WORLD_Y,
  pctToWorld,
  planToWorld,
  SITE_PALETTES,
} from './map3d/sitePlan3dGeometry'
import type { Map3DTheme } from './map3d/sitePlan3dGeometry'
import {
  buildDynamicEntities3DGroup,
  buildFences3DGroup,
  clampCraneHookWorldY,
  createLightCurtainTexture,
  resolveEquipmentElevationMaps,
  updateTrackCursor3D,
} from './map3d/fence3dBuilder'
import {
  estimateTextWidth,
  layout3DAnnotations,
  shouldShowPersonName,
} from './map3d/labelLayout3d'
import type {
  BusinessLabelInput,
  LeaderLine,
  LeaderTone,
  StaticLabelInput,
} from './map3d/labelLayout3d'

interface Props {
  theme?: Map3DTheme
  people: PersonnelPoint[]
  equipment: EquipmentPoint[]
  collisionPairs: MapCollisionPair[]
  fences: FenceRecord[]
  track: TrackPoint[]
  trackIndex: number
  selectedPersonId?: string | undefined
  selectedEquipmentId?: string | undefined
  selectedFenceId?: string | undefined
  highlightedEquipmentIds?: string[]
  dataAvailable?: boolean
  showLabels?: boolean
  showFences?: boolean
  showPeople?: boolean
  showEquipment?: boolean
  showCollision?: boolean
  showTrack?: boolean
  showOverlay?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  theme: 'light',
  selectedPersonId: '',
  selectedEquipmentId: '',
  selectedFenceId: '',
  highlightedEquipmentIds: () => [],
  dataAvailable: true,
  showLabels: true,
  showFences: true,
  showPeople: true,
  showEquipment: true,
  showCollision: true,
  showTrack: false,
  showOverlay: false,
})

export interface Camera3DTelemetry {
  zoomPct: number
  canZoomIn: boolean
  canZoomOut: boolean
}

const emit = defineEmits<{
  selectPerson: [person: PersonnelPoint]
  selectEquipment: [equipment: EquipmentPoint]
  selectPair: [pair: MapCollisionPair]
  selectFence: [fence: FenceRecord]
  clearSelection: []
  freeViewChange: [active: boolean]
  cameraChange: [telemetry: Camera3DTelemetry]
}>()

defineSlots<{
  overlay?: (props: { popupStyle: { left: string; top: string } }) => unknown
}>()

const rootEl = useTemplateRef<HTMLDivElement>('root')
const canvasEl = useTemplateRef<HTMLCanvasElement>('canvas')

const webglReady = shallowRef(true)
const azimuthDeg = shallowRef(-18)
const lowPitchMode = shallowRef(false)
const freeView = shallowRef(false)
const hoveredPersonId = shallowRef('')
function setHoveredPerson(id: string) {
  hoveredPersonId.value = id
}
function clearHoveredPerson(id: string) {
  if (hoveredPersonId.value === id) hoveredPersonId.value = ''
}
const viewportSize = shallowRef({ width: 960, height: 540 })

interface ProjectedPoint {
  x: number
  y: number
  visible: boolean
}

interface ProjectedSiteLabel extends ProjectedPoint {
  key: string
  text: string
  level: string
}

interface ProjectedFenceLabel extends ProjectedPoint {
  fence: FenceRecord
  selected: boolean
  dynamicActive: boolean
}

interface ProjectedPerson extends ProjectedPoint {
  person: PersonnelPoint
  selected: boolean
  showName: boolean
}

interface ProjectedEquipment extends ProjectedPoint {
  equipment: EquipmentPoint
  selected: boolean
  highlighted: boolean
  heightBadge: string
}

interface ProjectedPair extends ProjectedPoint {
  pair: MapCollisionPair
  label: string
}

const projectedLabels = shallowRef<ProjectedSiteLabel[]>([])
const projectedFences = shallowRef<ProjectedFenceLabel[]>([])
const projectedPeople = shallowRef<ProjectedPerson[]>([])
const projectedEquipment = shallowRef<ProjectedEquipment[]>([])
const projectedPairs = shallowRef<ProjectedPair[]>([])
const projectedLeaders = shallowRef<LeaderLine[]>([])
const popupStyle3d = shallowRef<{ left: string; top: string }>({ left: '16px', top: '16px' })
const popupVisible = shallowRef(false)

// 默认高德 2.5D 黄金斜俯视角：中心落在主作业区（仓库/筒仓/翻箱/门吊），微微偏航同时露出建筑正面与侧面
const DEFAULT_TARGET = new THREE.Vector3(-4.0, 0, -0.2)
const DEFAULT_CAMERA_POS = new THREE.Vector3(-22.5, 38.0, 46.5)
const DEFAULT_CAM_DIST = DEFAULT_CAMERA_POS.distanceTo(DEFAULT_TARGET)
let lastTelemetryKey = ''

// 非响应式 Three.js 实例句柄
let renderer: THREE.WebGLRenderer | null = null
let scene: THREE.Scene | null = null
let camera: THREE.PerspectiveCamera | null = null
let controls: OrbitControls | null = null
let siteGroup: THREE.Group | null = null
let fencesGroup: THREE.Group | null = null
let dynamicGroup: THREE.Group | null = null
let curtainTexture: THREE.Texture | null = null
let hemiLight: THREE.HemisphereLight | null = null
let sunLight: THREE.DirectionalLight | null = null
let rimLight: THREE.DirectionalLight | null = null
let resizeObserver: ResizeObserver | null = null
let rafId = 0
let needsRender = true
let needsProjection = true

// 平滑相机过渡目标与自由视角键盘漫游状态
let animTarget: THREE.Vector3 | null = null
let animPos: THREE.Vector3 | null = null
let pointerDownXY: [number, number] | null = null
const pressedKeys = new Set<string>()
const moveForward = new THREE.Vector3()
const moveRight = new THREE.Vector3()
const moveDelta = new THREE.Vector3()

const raycaster = new THREE.Raycaster()
const ndcPointer = new THREE.Vector2()
const projVec = new THREE.Vector3()

const highlightedSet = computed(() => new Set(props.highlightedEquipmentIds))

function labelElevation(text: string): number {
  if (text.includes('筒仓')) return 24 * METRE_TO_WORLD_Y + 0.65
  if (text.includes('钢筋仓库')) return 12 * METRE_TO_WORLD_Y + 0.55
  if (text.includes('货运综合楼')) return 16 * METRE_TO_WORLD_Y + 0.55
  if (text.includes('单身宿舍')) return 14 * METRE_TO_WORLD_Y + 0.55
  if (text.includes('翻箱卸料室')) return 9 * METRE_TO_WORLD_Y + 0.45
  if (text.includes('机电仓库') || text.includes('钢筋加工区')) return 10 * METRE_TO_WORLD_Y + 0.45
  if (text.includes('变电所') || text.includes('箱变') || text.includes('维修间')) return 7 * METRE_TO_WORLD_Y + 0.4
  return 0.55
}

const staticLabelAnchors = sitePlan.labels.map((label, idx) => {
  const [wx, wz] = planToWorld(label.x, label.y)
  return {
    key: `lbl-${idx}`,
    text: label.text,
    level: label.level,
    pos: new THREE.Vector3(wx, labelElevation(label.text), wz),
  }
})

function projectWorld(x: number, y: number, z: number): ProjectedPoint {
  if (!camera) return { x: -999, y: -999, visible: false }
  projVec.set(x, y, z).project(camera)
  const w = viewportSize.value.width
  const h = viewportSize.value.height
  const sx = (projVec.x * 0.5 + 0.5) * w
  const sy = (-projVec.y * 0.5 + 0.5) * h
  const inFront = projVec.z >= -1 && projVec.z <= 1
  const inBounds = sx >= 4 && sx <= w - 4 && sy >= 4 && sy <= h - 4
  return { x: sx, y: sy, visible: inFront && inBounds }
}

function leaderToneOf(state: string): LeaderTone {
  if (state === 'danger') return 'danger'
  if (state === 'warning' || state === 'uncertain') return 'warning'
  if (state === 'mitigated') return 'info'
  return 'normal'
}

/** 计算 3D 围栏在当前视口内的合理锚点（大跨度动态围栏取多边形质心或最居中的可见边点，杜绝贴边半截字）。 */
function resolveFence3DAnchor(fence: FenceRecord, elev: number, dynamicOrSelected: boolean): ProjectedPoint | null {
  const w = viewportSize.value.width
  const h = viewportSize.value.height
  const cxView = w / 2
  const cyView = h / 2

  if (fence.polygon.length >= 3 && dynamicOrSelected) {
    let sx = 0
    let sy = 0
    for (const pt of fence.polygon) {
      sx += pt.x
      sy += pt.y
    }
    const [cxW, czW] = pctToWorld(sx / fence.polygon.length, sy / fence.polygon.length)
    const centerProj = projectWorld(cxW, elev, czW)
    if (centerProj.visible && centerProj.x >= 28 && centerProj.x <= w - 28 && centerProj.y >= 56 && centerProj.y <= h - 56) {
      return centerProj
    }
    // 质心不在安全区内时，在围栏多边形顶点及边中点里择优取最居中可见点
    let best: ProjectedPoint | null = null
    let bestScore = Infinity
    for (let i = 0; i < fence.polygon.length; i++) {
      const a = fence.polygon[i]!
      const b = fence.polygon[(i + 1) % fence.polygon.length]!
      const samples = [a, { x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 }]
      for (const s of samples) {
        const [wx, wz] = pctToWorld(s.x, s.y)
        const p = projectWorld(wx, elev, wz)
        if (!p.visible || p.x < 28 || p.x > w - 28 || p.y < 56 || p.y > h - 56) continue
        const score = Math.hypot(p.x - cxView, p.y - cyView)
        if (score < bestScore) {
          bestScore = score
          best = p
        }
      }
    }
    if (best) return best
  }

  const anchor = fenceLabelAnchor(fence)
  if (!anchor) return null
  const [wx, wz] = pctToWorld(anchor.x, anchor.y)
  const p = projectWorld(wx, elev, wz)
  return p.visible ? p : null
}

function updateProjections() {
  if (!camera || !controls) return
  camera.updateMatrixWorld()
  const camDist = camera.position.distanceTo(controls.target)

  // 更新指北针偏航角与 3D 视距比例遥测
  const dx = camera.position.x - controls.target.x
  const dz = camera.position.z - controls.target.z
  azimuthDeg.value = Math.round((Math.atan2(dx, dz) * 180) / Math.PI)

  const minD = freeView.value ? 6 : 14
  const maxD = freeView.value ? 170 : 135
  const zoomPct = Math.max(25, Math.min(900, Math.round((DEFAULT_CAM_DIST / Math.max(6, camDist)) * 100)))
  const canZoomIn = camDist > minD + 0.6
  const canZoomOut = camDist < maxD - 0.6
  const telemetryKey = `${zoomPct}:${canZoomIn}:${canZoomOut}`
  if (telemetryKey !== lastTelemetryKey) {
    lastTelemetryKey = telemetryKey
    emit('cameraChange', { zoomPct, canZoomIn, canZoomOut })
  }

  const businessInputs: BusinessLabelInput[] = []
  const staticInputs: StaticLabelInput[] = []

  const peopleDraft = new Map<string, { person: PersonnelPoint; selected: boolean; showName: boolean }>()
  const equipDraft = new Map<string, { equipment: EquipmentPoint; selected: boolean; highlighted: boolean; heightBadge: string }>()
  const pairDraft = new Map<string, { pair: MapCollisionPair; label: string }>()
  const dynamicFenceDraft = new Map<string, { fence: FenceRecord; selected: boolean; dynamicActive: boolean }>()
  const regularFenceDraft = new Map<string, { fence: FenceRecord; x: number; y: number }>()
  const siteLabelDraft = new Map<string, { key: string; text: string; level: string; x: number; y: number }>()

  // 1. 人员悬浮立式头像（远视距仅显头像，告警/选中或拉近镜头后入排姓名牌；鼠标悬停仅以高 z-index 浮层显名，绝不改变占位盒或触发全局重排）
  if (props.showPeople) {
    for (const person of props.people) {
      const [wx, wz] = pctToWorld(person.x, person.y)
      const p = projectWorld(wx, 1.04, wz)
      if (!p.visible) continue
      const selected = person.id === props.selectedPersonId
      const showName = shouldShowPersonName({
        personId: person.id,
        state: person.state,
        selectedPersonId: props.selectedPersonId,
        camDist,
      })
      const id = `person:${person.id}`
      peopleDraft.set(id, { person, selected, showName })
      const nameHalfW = showName ? Math.max(18, Math.ceil(estimateTextWidth(person.name, 11) / 2) + 8) : 16
      businessInputs.push({
        id,
        kind: 'person',
        anchorX: p.x,
        anchorY: p.y,
        halfW: nameHalfW,
        halfH: showName ? 25 : 16,
        boxOffsetY: showName ? 9 : 0,
        priority: selected ? 100 : (person.state === 'danger' ? 92 : person.state === 'warning' ? 88 : 82),
        tone: leaderToneOf(person.state),
        leaderThresholdPx: 14,
      })
    }
  }

  // 2. 设备悬浮立式徽标 + 吊钩高度徽标（按设备角色隔离映射，防多配对/双门机高度串写）
  const { hookHeightMap: hookMap, vehicleHeightMap: vehMap } = resolveEquipmentElevationMaps(
    props.equipment,
    props.collisionPairs,
  )
  if (props.showEquipment) {
    for (const eq of props.equipment) {
      const [wx, wz] = pctToWorld(eq.x, eq.y)
      const elev = eq.type === 'crane'
        ? 15 * METRE_TO_WORLD_Y + 0.72
        : eq.type === 'camera'
          ? 1.78
          : eq.type === 'tipper'
            ? 1.68
            : eq.type === 'device'
              ? 1.38
              : 1.24
      const p = projectWorld(wx, elev, wz)
      if (!p.visible) continue
      const hook = eq.type === 'crane' ? hookMap.get(eq.id) : undefined
      const heightBadge = hook !== undefined ? `钩高 ${hook.toFixed(1)}m` : ''
      const selected = eq.id === props.selectedEquipmentId
      const highlighted = highlightedSet.value.has(eq.id)
      const id = `equip:${eq.id}`
      equipDraft.set(id, { equipment: eq, selected, highlighted, heightBadge })
      const textW = estimateTextWidth(eq.id, 11.5) + (heightBadge ? estimateTextWidth(heightBadge, 11) + 12 : 0)
      const halfW = Math.max(36, Math.ceil(textW / 2) + 16)
      businessInputs.push({
        id,
        kind: 'equip',
        anchorX: p.x,
        anchorY: p.y,
        halfW,
        halfH: 14,
        priority: selected ? 99 : (eq.state === 'danger' ? 90 : eq.state === 'warning' ? 86 : 76),
        tone: leaderToneOf(eq.state),
        leaderThresholdPx: 12,
      })
    }
  }

  // 3. 防碰撞距离胶囊
  if (props.showEquipment && props.showCollision && props.collisionPairs.length) {
    const eqMap = new Map(props.equipment.map(e => [e.id, e]))
    for (const pair of props.collisionPairs) {
      const a = eqMap.get(pair.fromId)
      const b = eqMap.get(pair.toId)
      if (!a || !b) continue
      const [ax, az] = pctToWorld(a.x, a.y)
      const [bx, bz] = pctToWorld(b.x, b.y)
      const ay = a.type === 'crane'
        ? clampCraneHookWorldY(hookMap.get(a.id) ?? pair.hookHeight ?? 8.5)
        : Math.max(0.45, (vehMap.get(a.id) ?? pair.vehicleHeight ?? 3.6) * METRE_TO_WORLD_Y)
      const by = b.type === 'crane'
        ? clampCraneHookWorldY(hookMap.get(b.id) ?? pair.hookHeight ?? 8.5)
        : Math.max(0.45, (vehMap.get(b.id) ?? pair.vehicleHeight ?? 3.6) * METRE_TO_WORLD_Y)
      const p = projectWorld((ax + bx) / 2, Math.max(ay, by) + 1.05, (az + bz) / 2)
      if (!p.visible) continue
      const distText = pair.distance !== undefined ? `${pair.distance.toFixed(1)}m` : pair.risk
      const clearText = pair.verticalClearance !== undefined ? ` · 净空 ${pair.verticalClearance.toFixed(1)}m` : ''
      const label = `${distText}${clearText}`
      const id = `pair:${pair.id}`
      pairDraft.set(id, { pair, label })
      const halfW = Math.max(32, Math.ceil(estimateTextWidth(label, 11.5) / 2) + 15)
      businessInputs.push({
        id,
        kind: 'pair',
        anchorX: p.x,
        anchorY: p.y,
        halfW,
        halfH: 13,
        priority: pair.state === 'danger' ? 89 : pair.state === 'warning' ? 84 : 71,
        tone: leaderToneOf(pair.state),
        leaderThresholdPx: 12,
      })
    }
  }

  // 4. 围栏悬浮标签：动态激活禁区与选中围栏进入高优互斥避让；普通围栏进入静态非重叠检验并防贴边截字
  if (props.showLabels && props.showFences) {
    const sorted = [...props.fences].sort((a, b) => {
      const score = (f: FenceRecord) =>
        (f.id === props.selectedFenceId ? 4 : 0)
        + (f.kind === '设备区域' && f.dynamicActive ? 3 : 0)
        + (f.kind === '危险区域' ? 1 : 0)
      return score(b) - score(a)
    })
    for (const fence of sorted) {
      const selected = fence.id === props.selectedFenceId
      const dynamicActive = fence.kind === '设备区域' && !!fence.dynamicActive
      if (!selected && !dynamicActive && fence.id.startsWith('FENCE-TRACK-') && camDist > 42) continue
      if (!selected && !dynamicActive && camDist > 52) continue
      const elev = dynamicActive || fence.kind === '危险区域' ? 1.85 : 1.25
      const p = resolveFence3DAnchor(fence, elev, selected || dynamicActive)
      if (!p) continue
      const text = dynamicActive ? `${fenceMapLabel(fence)} · 运行中 · 禁入` : fenceMapLabel(fence)
      const halfW = Math.ceil(estimateTextWidth(text, 11) / 2) + 11
      if (selected || dynamicActive) {
        const id = `fence:${fence.id}`
        dynamicFenceDraft.set(id, { fence, selected, dynamicActive })
        businessInputs.push({
          id,
          kind: 'fence',
          anchorX: p.x,
          anchorY: p.y,
          halfW,
          halfH: 12,
          priority: selected ? 96 : 67,
          tone: dynamicActive ? 'danger' : 'info',
          leaderThresholdPx: 14,
        })
      } else {
        const id = `sfence:${fence.id}`
        regularFenceDraft.set(id, { fence, x: p.x, y: p.y })
        staticInputs.push({ id, anchorX: p.x, anchorY: p.y, halfW, halfH: 12 })
      }
    }
  }

  // 5. 站场地名标注（贴边超出安全视口自动隐去，与所有业务标注零重叠）
  if (props.showLabels) {
    for (const item of staticLabelAnchors) {
      if (item.level === 'minor' && camDist > 42) continue
      if (item.level === 'major' && camDist > 92) continue
      const p = projectWorld(item.pos.x, item.pos.y, item.pos.z)
      if (!p.visible) continue
      const fontSize = item.level === 'key' ? 12 : item.level === 'minor' ? 10 : 11
      const halfW = Math.ceil(estimateTextWidth(item.text, fontSize) / 2) + 6
      const id = `site:${item.key}`
      siteLabelDraft.set(id, { key: item.key, text: item.text, level: item.level, x: p.x, y: p.y })
      staticInputs.push({ id, anchorX: p.x, anchorY: p.y, halfW, halfH: 10 })
    }
  }

  // 6. 统一屏幕空间避让与边缘安全夹紧求解
  const layout = layout3DAnnotations(businessInputs, staticInputs, {
    width: viewportSize.value.width,
    height: viewportSize.value.height,
    left: 14,
    right: 14,
    top: 56,
    bottom: 54,
  })

  const nextPeople: ProjectedPerson[] = []
  for (const [id, item] of peopleDraft) {
    const placed = layout.business.get(id)
    if (placed) nextPeople.push({ x: placed.x, y: placed.y, visible: true, ...item })
  }
  projectedPeople.value = nextPeople

  const nextEquip: ProjectedEquipment[] = []
  for (const [id, item] of equipDraft) {
    const placed = layout.business.get(id)
    if (placed) nextEquip.push({ x: placed.x, y: placed.y, visible: true, ...item })
  }
  projectedEquipment.value = nextEquip

  const nextPairs: ProjectedPair[] = []
  for (const [id, item] of pairDraft) {
    const placed = layout.business.get(id)
    if (placed) nextPairs.push({ x: placed.x, y: placed.y, visible: true, ...item })
  }
  projectedPairs.value = nextPairs

  const nextFences: ProjectedFenceLabel[] = []
  for (const [id, item] of dynamicFenceDraft) {
    const placed = layout.business.get(id)
    if (placed) nextFences.push({ x: placed.x, y: placed.y, visible: true, ...item })
  }
  for (const [id, item] of regularFenceDraft) {
    if (layout.visibleStaticIds.has(id)) {
      nextFences.push({ x: item.x, y: item.y, visible: true, fence: item.fence, selected: false, dynamicActive: false })
    }
  }
  projectedFences.value = nextFences

  const nextLabels: ProjectedSiteLabel[] = []
  for (const [id, item] of siteLabelDraft) {
    if (layout.visibleStaticIds.has(id)) {
      nextLabels.push({ ...item, visible: true })
    }
  }
  projectedLabels.value = nextLabels
  projectedLeaders.value = layout.leaders

  // 7. 选中弹窗定位（自动避让画布四边）
  updatePopupPosition()
}

function updatePopupPosition() {
  if (!props.showOverlay) {
    popupVisible.value = false
    return
  }
  if (!props.selectedPersonId && !props.selectedEquipmentId && !props.selectedFenceId) {
    popupVisible.value = false
    return
  }
  const w = viewportSize.value.width
  const h = viewportSize.value.height
  let anchor: ProjectedPoint | undefined
  let reserveW = 276
  let reserveH = 340

  if (props.selectedPersonId) {
    anchor = projectedPeople.value.find(item => item.person.id === props.selectedPersonId)
  } else if (props.selectedEquipmentId) {
    anchor = projectedEquipment.value.find(item => item.equipment.id === props.selectedEquipmentId)
    reserveW = 324
    reserveH = 345
  } else if (props.selectedFenceId) {
    const fence = props.fences.find(f => f.id === props.selectedFenceId)
    if (fence?.polygon.length) {
      anchor = resolveFence3DAnchor(fence, 1.3, true) ?? undefined
    }
  }
  if (!anchor || !anchor.visible) {
    popupVisible.value = false
    return
  }

  popupVisible.value = true
  const useLeft = anchor.x + reserveW + 24 > w
  const rawLeft = useLeft ? anchor.x - reserveW - 18 : anchor.x + 24
  const left = Math.max(12, Math.min(rawLeft, w - reserveW - 12))
  const top = Math.max(54, Math.min(anchor.y - 44, h - reserveH - 12))
  popupStyle3d.value = { left: `${Math.round(left)}px`, top: `${Math.round(top)}px` }
}

function rebuildSiteScene() {
  if (!scene) return
  const palette = SITE_PALETTES[props.theme]
  scene.background = new THREE.Color(palette.background)
  scene.fog = new THREE.Fog(palette.background, palette.fogNear, palette.fogFar)

  if (hemiLight) {
    hemiLight.color.setHex(palette.hemiSky)
    hemiLight.groundColor.setHex(palette.hemiGround)
    hemiLight.intensity = palette.hemiIntensity
  }
  if (sunLight) {
    sunLight.color.setHex(palette.sunColor)
    sunLight.intensity = palette.sunIntensity
  }
  if (rimLight) {
    rimLight.color.setHex(palette.rimColor)
    rimLight.intensity = palette.rimIntensity
  }

  if (siteGroup) {
    scene.remove(siteGroup)
    disposeObject3D(siteGroup)
  }
  siteGroup = buildSitePlan3DGroup(props.theme)
  scene.add(siteGroup)
  needsRender = true
}

function rebuildFencesLayer() {
  if (!scene) return
  if (fencesGroup) {
    scene.remove(fencesGroup)
    disposeObject3D(fencesGroup)
    fencesGroup = null
  }
  if (props.showFences && props.fences.length) {
    fencesGroup = buildFences3DGroup(props.fences, props.selectedFenceId ?? '', props.theme, curtainTexture)
    scene.add(fencesGroup)
  }
  needsRender = true
  needsProjection = true
}

function rebuildDynamicLayer() {
  if (!scene) return
  if (dynamicGroup) {
    scene.remove(dynamicGroup)
    disposeObject3D(dynamicGroup)
    dynamicGroup = null
  }
  dynamicGroup = buildDynamicEntities3DGroup({
    people: props.people,
    showPeople: props.showPeople,
    equipment: props.equipment,
    showEquipment: props.showEquipment,
    collisionPairs: props.collisionPairs,
    showCollision: props.showCollision,
    track: props.track,
    trackIndex: props.trackIndex,
    showTrack: props.showTrack,
    theme: props.theme,
  })
  scene.add(dynamicGroup)
  needsRender = true
  needsProjection = true
}

function animateTo(pos: THREE.Vector3, target: THREE.Vector3) {
  animPos = pos.clone()
  animTarget = target.clone()
  needsRender = true
}

function applyControlMode() {
  if (!controls) return
  if (freeView.value) {
    controls.mouseButtons = {
      LEFT: THREE.MOUSE.ROTATE,
      MIDDLE: THREE.MOUSE.DOLLY,
      RIGHT: THREE.MOUSE.PAN,
    }
    controls.minDistance = 6
    controls.maxDistance = 170
    controls.minPolarAngle = 0.08
    controls.maxPolarAngle = Math.PI / 2 - 0.04
    controls.rotateSpeed = 0.85
    controls.panSpeed = 1.15
  } else {
    controls.mouseButtons = {
      LEFT: THREE.MOUSE.PAN,
      MIDDLE: THREE.MOUSE.DOLLY,
      RIGHT: THREE.MOUSE.ROTATE,
    }
    controls.minDistance = 14
    controls.maxDistance = 135
    controls.minPolarAngle = 0.22
    controls.maxPolarAngle = 1.24
    controls.rotateSpeed = 0.72
    controls.panSpeed = 1.0
  }
}

function toggleFreeView() {
  freeView.value = !freeView.value
  emit('freeViewChange', freeView.value)
  applyControlMode()
  if (!camera || !controls) return
  const offset = camera.position.clone().sub(controls.target)
  const sph = new THREE.Spherical().setFromVector3(offset)
  if (freeView.value) {
    // 切入自由视角时平滑压低到近景环视俯角，带来沉浸立体感
    sph.phi = Math.max(sph.phi, 1.2)
    sph.radius = Math.min(sph.radius, 44)
    lowPitchMode.value = true
  } else {
    // 退出自由视角时回到标准高德俯角区间
    sph.phi = Math.min(sph.phi, 0.94)
    sph.radius = Math.max(sph.radius, 22)
    lowPitchMode.value = false
  }
  offset.setFromSpherical(sph)
  animateTo(controls.target.clone().add(offset), controls.target)
}

function resetView() {
  lowPitchMode.value = false
  animateTo(DEFAULT_CAMERA_POS, DEFAULT_TARGET)
}

function rotateBy(deg: number) {
  if (!camera || !controls) return
  const offset = camera.position.clone().sub(controls.target)
  const rad = (deg * Math.PI) / 180
  offset.applyAxisAngle(new THREE.Vector3(0, 1, 0), rad)
  animateTo(controls.target.clone().add(offset), controls.target)
}

function toggleTilt() {
  if (!camera || !controls) return
  lowPitchMode.value = !lowPitchMode.value
  const offset = camera.position.clone().sub(controls.target)
  const sph = new THREE.Spherical().setFromVector3(offset)
  sph.phi = lowPitchMode.value ? (freeView.value ? 1.36 : 1.18) : 0.88
  offset.setFromSpherical(sph)
  animateTo(controls.target.clone().add(offset), controls.target)
}

function stepZoom(factor: number) {
  if (!camera || !controls) return
  const offset = camera.position.clone().sub(controls.target)
  const scale = factor >= 1 ? 0.78 : 1.28
  const minD = freeView.value ? 6 : 14
  const maxD = freeView.value ? 170 : 135
  const nextLen = Math.max(minD, Math.min(maxD, offset.length() * scale))
  offset.setLength(nextLen)
  animateTo(controls.target.clone().add(offset), controls.target)
}

function focusPoints(points: FencePoint[]) {
  if (!camera || !controls || !points.length) return
  let minX = Infinity, maxX = -Infinity, minZ = Infinity, maxZ = -Infinity
  for (const pt of points) {
    const [wx, wz] = pctToWorld(pt.x, pt.y)
    minX = Math.min(minX, wx)
    maxX = Math.max(maxX, wx)
    minZ = Math.min(minZ, wz)
    maxZ = Math.max(maxZ, wz)
  }
  const cx = (minX + maxX) / 2
  const cz = (minZ + maxZ) / 2
  const span = Math.max(maxX - minX, maxZ - minZ, 8)
  const dist = Math.max(22, Math.min(82, span * 1.95))
  const offset = camera.position.clone().sub(controls.target)
  offset.setLength(dist)
  const target = new THREE.Vector3(cx, 0, cz)
  animateTo(target.clone().add(offset), target)
}

defineExpose({ resetView, stepZoom, focusPoints, rotateBy, toggleTilt, toggleFreeView })

function handleCanvasPointerDown(event: PointerEvent) {
  pointerDownXY = [event.clientX, event.clientY]
  animPos = null
  animTarget = null
}

function resolvePickedEntity(
  hitObject: THREE.Object3D,
  stopAt: THREE.Object3D | null,
): { personId?: string; equipmentId?: string } | null {
  if ((hitObject as THREE.Line).isLine || hitObject.userData?.noPick) return null
  let cur: THREE.Object3D | null = hitObject
  while (cur && cur !== stopAt) {
    if (cur.userData?.noPick) return null
    const personId = cur.userData?.personId as string | undefined
    if (personId) return { personId }
    const equipmentId = cur.userData?.equipmentId as string | undefined
    if (equipmentId) return { equipmentId }
    cur = cur.parent
  }
  return null
}

function handleCanvasPointerUp(event: PointerEvent) {
  if (!pointerDownXY || event.button !== 0 || !camera || !canvasEl.value) {
    pointerDownXY = null
    return
  }
  const moved = Math.hypot(event.clientX - pointerDownXY[0], event.clientY - pointerDownXY[1])
  pointerDownXY = null
  if (moved > 5) return

  const rect = canvasEl.value.getBoundingClientRect()
  if (!rect.width || !rect.height) return
  ndcPointer.x = ((event.clientX - rect.left) / rect.width) * 2 - 1
  ndcPointer.y = -((event.clientY - rect.top) / rect.height) * 2 + 1
  raycaster.setFromCamera(ndcPointer, camera)

  // 1. 优先射线拾取 3D 动态业务实体本体（向上递归匹配 personId / equipmentId）
  if (dynamicGroup && dynamicGroup.children.length > 0) {
    const dynamicHits = raycaster.intersectObjects(dynamicGroup.children, true)
    for (const hit of dynamicHits) {
      const picked = resolvePickedEntity(hit.object, dynamicGroup)
      if (picked?.personId) {
        const person = props.people.find(p => p.id === picked.personId)
        if (person) {
          emit('selectPerson', person)
          return
        }
      }
      if (picked?.equipmentId) {
        const eq = props.equipment.find(e => e.id === picked.equipmentId)
        if (eq) {
          emit('selectEquipment', eq)
          return
        }
      }
    }
  }

  // 2. 未命中业务实体时回退拾取电子围栏
  if (fencesGroup && fencesGroup.children.length > 0) {
    const hits = raycaster.intersectObjects(fencesGroup.children, false)
    for (const hit of hits) {
      const fenceId = hit.object.userData?.fenceId as string | undefined
      if (fenceId) {
        const fence = props.fences.find(f => f.id === fenceId)
        if (fence) {
          emit('selectFence', fence)
          return
        }
      }
    }
  }

  emit('clearSelection')
}

function syncRendererSize() {
  if (!rootEl.value || !renderer || !camera) return
  const w = Math.max(1, rootEl.value.clientWidth)
  const h = Math.max(1, rootEl.value.clientHeight)
  viewportSize.value = { width: w, height: h }
  renderer.setSize(w, h, false)
  camera.aspect = w / h
  camera.updateProjectionMatrix()
  needsRender = true
  needsProjection = true
}

function handleWindowKeyDown(event: KeyboardEvent) {
  if (!freeView.value) return
  const target = event.target as HTMLElement | null
  if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.tagName === 'SELECT' || target.isContentEditable)) {
    return
  }
  const key = event.key.toLowerCase()
  if (['w', 'a', 's', 'd', 'q', 'e', 'arrowup', 'arrowdown', 'arrowleft', 'arrowright'].includes(key)) {
    pressedKeys.add(key)
    animPos = null
    animTarget = null
    if (key.startsWith('arrow')) event.preventDefault()
  }
}

function handleWindowKeyUp(event: KeyboardEvent) {
  pressedKeys.delete(event.key.toLowerCase())
}

function handleWindowBlur() {
  pressedKeys.clear()
}

function tick() {
  rafId = requestAnimationFrame(tick)
  if (!renderer || !scene || !camera || !controls) return

  // 自由视角下 WASD / 方向键沿镜头水平朝向平滑漫游，Q/E 水平旋转
  if (freeView.value && pressedKeys.size > 0) {
    const dist = camera.position.distanceTo(controls.target)
    const speed = Math.max(0.18, Math.min(0.85, dist * 0.014))
    camera.getWorldDirection(moveForward)
    moveForward.y = 0
    if (moveForward.lengthSq() > 0.0001) moveForward.normalize()
    moveRight.set(-moveForward.z, 0, moveForward.x)
    moveDelta.set(0, 0, 0)

    if (pressedKeys.has('w') || pressedKeys.has('arrowup')) moveDelta.addScaledVector(moveForward, speed)
    if (pressedKeys.has('s') || pressedKeys.has('arrowdown')) moveDelta.addScaledVector(moveForward, -speed)
    if (pressedKeys.has('d') || pressedKeys.has('arrowright')) moveDelta.addScaledVector(moveRight, speed)
    if (pressedKeys.has('a') || pressedKeys.has('arrowleft')) moveDelta.addScaledVector(moveRight, -speed)

    if (moveDelta.lengthSq() > 0) {
      camera.position.add(moveDelta)
      controls.target.add(moveDelta)
      needsRender = true
      needsProjection = true
    }
    if (pressedKeys.has('q') || pressedKeys.has('e')) {
      const yawStep = pressedKeys.has('q') ? 0.025 : -0.025
      const offset = camera.position.clone().sub(controls.target)
      offset.applyAxisAngle(new THREE.Vector3(0, 1, 0), yawStep)
      camera.position.copy(controls.target).add(offset)
      needsRender = true
      needsProjection = true
    }
  }

  if (animPos && animTarget) {
    camera.position.lerp(animPos, 0.14)
    controls.target.lerp(animTarget, 0.14)
    if (camera.position.distanceTo(animPos) < 0.08 && controls.target.distanceTo(animTarget) < 0.08) {
      camera.position.copy(animPos)
      controls.target.copy(animTarget)
      animPos = null
      animTarget = null
    }
    needsRender = true
    needsProjection = true
  }

  const changed = controls.update()
  if (changed) {
    needsRender = true
    needsProjection = true
  }

  if (needsRender) {
    renderer.render(scene, camera)
    needsRender = false
    needsProjection = true
  }
  if (needsProjection) {
    updateProjections()
    needsProjection = false
  }
}

function initThree() {
  if (!canvasEl.value || !rootEl.value) return
  try {
    renderer = new THREE.WebGLRenderer({
      canvas: canvasEl.value,
      antialias: true,
      alpha: false,
      powerPreference: 'high-performance',
      preserveDrawingBuffer: true,
    })
  } catch {
    webglReady.value = false
    return
  }

  renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2))
  renderer.shadowMap.enabled = true
  renderer.shadowMap.type = THREE.PCFSoftShadowMap
  renderer.toneMapping = THREE.ACESFilmicToneMapping
  renderer.toneMappingExposure = 1.04

  scene = new THREE.Scene()
  const w = Math.max(1, rootEl.value.clientWidth)
  const h = Math.max(1, rootEl.value.clientHeight)
  viewportSize.value = { width: w, height: h }

  camera = new THREE.PerspectiveCamera(36, w / h, 0.5, 420)
  camera.position.copy(DEFAULT_CAMERA_POS)

  controls = new OrbitControls(camera, canvasEl.value)
  controls.target.copy(DEFAULT_TARGET)
  controls.enableDamping = true
  controls.dampingFactor = 0.08
  controls.screenSpacePanning = false
  applyControlMode()
  controls.addEventListener('change', () => {
    needsRender = true
    needsProjection = true
  })

  // 柔和三点光 + 真实方向光投影
  const palette = SITE_PALETTES[props.theme]
  hemiLight = new THREE.HemisphereLight(palette.hemiSky, palette.hemiGround, palette.hemiIntensity)
  scene.add(hemiLight)

  sunLight = new THREE.DirectionalLight(palette.sunColor, palette.sunIntensity)
  sunLight.position.set(-42, 68, 36)
  sunLight.castShadow = true
  sunLight.shadow.mapSize.set(2048, 2048)
  sunLight.shadow.camera.left = -62
  sunLight.shadow.camera.right = 62
  sunLight.shadow.camera.top = 34
  sunLight.shadow.camera.bottom = -34
  sunLight.shadow.camera.near = 10
  sunLight.shadow.camera.far = 180
  sunLight.shadow.bias = -0.00045
  sunLight.shadow.radius = 2.4
  scene.add(sunLight)

  rimLight = new THREE.DirectionalLight(palette.rimColor, palette.rimIntensity)
  rimLight.position.set(48, 32, -36)
  scene.add(rimLight)

  curtainTexture = createLightCurtainTexture()
  rebuildSiteScene()
  rebuildFencesLayer()
  rebuildDynamicLayer()
  syncRendererSize()

  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => syncRendererSize())
    resizeObserver.observe(rootEl.value)
  }

  rafId = requestAnimationFrame(tick)
}

onMounted(() => {
  initThree()
  window.addEventListener('keydown', handleWindowKeyDown)
  window.addEventListener('keyup', handleWindowKeyUp)
  window.addEventListener('blur', handleWindowBlur)
})

onUnmounted(() => {
  window.removeEventListener('keydown', handleWindowKeyDown)
  window.removeEventListener('keyup', handleWindowKeyUp)
  window.removeEventListener('blur', handleWindowBlur)
  pressedKeys.clear()
  cancelAnimationFrame(rafId)
  resizeObserver?.disconnect()
  resizeObserver = null
  controls?.dispose()
  controls = null
  if (scene) {
    if (siteGroup) disposeObject3D(siteGroup)
    if (fencesGroup) disposeObject3D(fencesGroup)
    if (dynamicGroup) disposeObject3D(dynamicGroup)
  }
  curtainTexture?.dispose()
  curtainTexture = null
  sunLight?.shadow?.map?.dispose()
  sunLight?.dispose()
  sunLight = null
  hemiLight?.dispose()
  hemiLight = null
  rimLight?.dispose()
  rimLight = null
  renderer?.dispose()
  renderer = null
  scene = null
  camera = null
})

watch(() => props.theme, () => {
  rebuildSiteScene()
  rebuildFencesLayer()
  rebuildDynamicLayer()
})

watch(
  [() => props.fences, () => props.selectedFenceId, () => props.showFences],
  () => rebuildFencesLayer(),
  { deep: true },
)

watch(
  [
    () => props.people,
    () => props.showPeople,
    () => props.equipment,
    () => props.showEquipment,
    () => props.collisionPairs,
    () => props.showCollision,
    () => props.track,
    () => props.showTrack,
  ],
  () => rebuildDynamicLayer(),
  { deep: true },
)

watch(
  () => props.trackIndex,
  (nextIndex) => {
    if (updateTrackCursor3D(dynamicGroup, props.track, nextIndex, props.showTrack)) {
      needsRender = true
    }
  },
)

watch(
  [
    () => props.showLabels,
    () => props.selectedPersonId,
    () => props.selectedEquipmentId,
    () => props.selectedFenceId,
    () => props.highlightedEquipmentIds,
    () => props.showOverlay,
  ],
  () => { needsProjection = true },
)
</script>

<template>
  <div ref="root" class="map3d-layer" :data-theme="theme" @contextmenu.prevent>
    <canvas
      ref="canvas"
      class="map3d-canvas"
      @pointerdown="handleCanvasPointerDown"
      @pointerup="handleCanvasPointerUp"
    />

    <div v-if="!webglReady" class="map3d-fallback">
      当前环境不支持 WebGL 硬件渲染，请切换回 2D 平面视图。
    </div>

    <!-- 悬浮立式标签、人员、设备、碰撞距离胶囊与详情弹窗（正对镜头不压扁；禁止浏览器/插件翻译工程单位与编号） -->
    <div v-else class="map3d-overlay notranslate" translate="no">
      <svg
        v-if="projectedLeaders.length"
        class="map3d-leaders"
        :viewBox="`0 0 ${viewportSize.width} ${viewportSize.height}`"
        aria-hidden="true"
      >
        <g v-for="line in projectedLeaders" :key="line.id" class="map3d-leader" :data-tone="line.tone">
          <line :x1="line.x1" :y1="line.y1" :x2="line.x2" :y2="line.y2" />
          <circle :cx="line.x1" :cy="line.y1" r="2.6" />
        </g>
      </svg>

      <span
        v-for="item in projectedLabels"
        :key="item.key"
        class="map3d-site-label notranslate"
        :class="`map3d-site-label--${item.level}`"
        translate="no"
        :style="{ left: `${item.x}px`, top: `${item.y}px` }"
      >{{ item.text }}</span>

      <span
        v-for="item in projectedFences"
        :key="`fl-${item.fence.id}`"
        class="map3d-fence-label notranslate"
        :class="{ 'is-selected': item.selected, 'is-dynamic-active': item.dynamicActive }"
        translate="no"
        :style="{ left: `${item.x}px`, top: `${item.y}px` }"
      >{{ fenceMapLabel(item.fence) }}<small v-if="item.dynamicActive"> · 运行中 · 禁入</small></span>

      <button
        v-for="item in projectedPairs"
        :key="`pair-${item.pair.id}`"
        type="button"
        class="collision-distance-pill map3d-pair-pill notranslate"
        translate="no"
        :data-state="item.pair.state"
        :style="{ left: `${item.x}px`, top: `${item.y}px` }"
        @click.stop="emit('selectPair', item.pair)"
      >
        <i></i>
        <span translate="no">{{ item.label }}</span>
      </button>

      <button
        v-for="item in projectedPeople"
        :key="`p-${item.person.id}`"
        type="button"
        class="personnel-marker map3d-person-pin notranslate"
        :class="{
          'is-selected': item.selected,
          'is-hovered': hoveredPersonId === item.person.id,
          'has-name': item.showName || hoveredPersonId === item.person.id,
        }"
        translate="no"
        :data-state="item.person.state"
        :data-low-battery="item.person.battery < 20"
        :style="{ left: `${item.x}px`, top: `${item.y}px` }"
        :aria-label="`${item.person.name}，${item.person.risk}`"
        @mouseenter="setHoveredPerson(item.person.id)"
        @mouseleave="clearHoveredPerson(item.person.id)"
        @focus="setHoveredPerson(item.person.id)"
        @blur="clearHoveredPerson(item.person.id)"
        @click.stop="emit('selectPerson', item.person)"
      >
        <span class="personnel-marker__core"><el-icon><UserFilled /></el-icon></span>
        <i></i>
        <em
          v-if="item.showName || hoveredPersonId === item.person.id"
          class="map3d-pin-name notranslate"
          :class="{ 'is-hover-overlay': !item.showName && hoveredPersonId === item.person.id }"
          translate="no"
        >{{ item.person.name }}</em>
      </button>

      <button
        v-for="item in projectedEquipment"
        :key="`eq-${item.equipment.id}`"
        type="button"
        class="map3d-equip-pin notranslate"
        :class="{ 'is-selected': item.selected, 'is-highlighted': item.highlighted }"
        translate="no"
        :data-state="item.equipment.state"
        :data-type="item.equipment.type"
        :style="{ left: `${item.x}px`, top: `${item.y}px` }"
        :aria-label="item.equipment.name"
        @click.stop="emit('selectEquipment', item.equipment)"
      >
        <span class="map3d-equip-pin__badge notranslate" translate="no">
          <i></i>
          <b>{{ item.equipment.id }}</b>
          <small v-if="item.heightBadge">{{ item.heightBadge }}</small>
        </span>
      </button>

      <slot v-if="showOverlay && popupVisible" name="overlay" :popup-style="popupStyle3d" />
    </div>

    <!-- 高德风格指北针与 3D 视角快捷控制 -->
    <div v-if="webglReady" class="map3d-hud" @pointerdown.stop @click.stop>
      <button
        type="button"
        class="map3d-compass"
        title="点击复位 2.5D 标准北向视角"
        aria-label="复位 2.5D 视角"
        @click="resetView"
      >
        <svg viewBox="0 0 36 36" class="map3d-compass__dial" :style="{ transform: `rotate(${-azimuthDeg}deg)` }">
          <circle cx="18" cy="18" r="16" class="map3d-compass__ring" />
          <polygon points="18,6 22,18 18,16 14,18" class="map3d-compass__north" />
          <polygon points="18,30 14,18 18,20 22,18" class="map3d-compass__south" />
          <circle cx="18" cy="18" r="2" class="map3d-compass__dot" />
        </svg>
      </button>
      <div class="map3d-orbit-bar" role="group" aria-label="2.5D 视角调整">
        <button
          type="button"
          :class="{ 'is-active': freeView }"
          :aria-pressed="freeView"
          title="自由视角：左键 360° 环绕/俯仰，右键平移，支持 WASD 漫游"
          @click="toggleFreeView"
        >自由视角</button>
        <button type="button" title="向左旋转视角" @click="rotateBy(-28)">⟲</button>
        <button type="button" title="向右旋转视角" @click="rotateBy(28)">⟳</button>
        <button type="button" :class="{ 'is-active': lowPitchMode }" title="切换低仰角立体视角" @click="toggleTilt">
          {{ lowPitchMode ? '标准' : '仰角' }}
        </button>
      </div>
    </div>
  </div>
</template>
