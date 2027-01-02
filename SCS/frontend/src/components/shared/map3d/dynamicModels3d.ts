import * as THREE from 'three'
import { sitePlan } from '@/generated/sitePlan'
import type { EquipmentPoint, PersonnelPoint } from '@/types/overview'
import { METRE_TO_WORLD_Y, planToWorld } from './sitePlan3dGeometry'
import type { Map3DTheme } from './sitePlan3dGeometry'
import {
  disposeSharedDynamicTextures,
  getSharedCabinetLouverTexture,
  getSharedContactShadowTexture,
  getSharedContainerCorrugatedTexture,
  getSharedSpreaderStripeTexture,
} from './textures3d'

export type VehicleSubtype = 'box' | 'flatbed' | 'tanker'

export interface ResolvedVehicleDimensions {
  subtype: VehicleSubtype
  length: number
  width: number
  height: number
}

export const CRANE_TROLLEY_TOP_Y = 15 * METRE_TO_WORLD_Y
export const MAX_CRANE_HOOK_WORLD_Y = CRANE_TROLLEY_TOP_Y - 0.32

export function clampCraneHookWorldY(hookM: number): number {
  const safeM = Number.isFinite(hookM) ? hookM : 8.5
  return Math.min(Math.max(0.55, safeM * METRE_TO_WORLD_Y), MAX_CRANE_HOOK_WORLD_Y)
}

export function stateColorHex(state: string): number {
  if (state === 'danger') return 0xef4444
  if (state === 'warning' || state === 'uncertain') return 0xf59e0b
  if (state === 'offline') return 0x94a3b8
  if (state === 'mitigated') return 0x60a5fa
  return 0x22c55e
}

function clamp(v: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, v))
}

/** 按设备名称与编号自动区分工业重卡子车型：钢筋平板半挂 / 粉煤灰水泥罐车 / 厢式集装箱货车。 */
export function classifyVehicleSubtype(eq: Pick<EquipmentPoint, 'id' | 'name'>): VehicleSubtype {
  const text = `${eq.name ?? ''} ${eq.id ?? ''}`.toLowerCase()
  if (/平板|钢筋|钢材|半挂|型钢|卷钢|flatbed|rebar|steel/.test(text)) return 'flatbed'
  if (/罐车|粉煤灰|水泥|散装|槽罐|油罐|tanker|cement|ash|bulk/.test(text)) return 'tanker'
  return 'box'
}

/** 结合子车型与可选 lengthM/widthM 计算安全上下界约束后的 3D 车体尺寸（避免撑破道路或过小失真）。 */
export function resolveVehicleDimensions(
  eq: Pick<EquipmentPoint, 'id' | 'name' | 'lengthM' | 'widthM'>,
  vehH: number,
): ResolvedVehicleDimensions {
  const subtype = classifyVehicleSubtype(eq)
  const defaultLenM = subtype === 'flatbed' ? 13.0 : subtype === 'tanker' ? 11.2 : 9.6
  const defaultWidM = subtype === 'box' ? 2.5 : 2.55
  const rawLenM = eq.lengthM && Number.isFinite(eq.lengthM) && eq.lengthM > 0 ? eq.lengthM : defaultLenM
  const rawWidM = eq.widthM && Number.isFinite(eq.widthM) && eq.widthM > 0 ? eq.widthM : defaultWidM
  const safeH = Number.isFinite(vehH) && vehH > 0 ? vehH : 3.6
  return {
    subtype,
    length: clamp(rawLenM * 0.162, 1.38, 2.12),
    width: clamp(rawWidM * 0.224, 0.50, 0.62),
    height: clamp(safeH * METRE_TO_WORLD_Y, 0.68, 0.94),
  }
}

interface WorldSegment {
  x1: number
  z1: number
  x2: number
  z2: number
  dx: number
  dz: number
  lenSq: number
}

function buildWorldSegments(polylines: Array<Array<[number, number]>>): WorldSegment[] {
  const segs: WorldSegment[] = []
  for (const pts of polylines) {
    for (let i = 0; i < pts.length - 1; i++) {
      const [x1, z1] = planToWorld(pts[i]![0], pts[i]![1])
      const [x2, z2] = planToWorld(pts[i + 1]![0], pts[i + 1]![1])
      const dx = x2 - x1
      const dz = z2 - z1
      const lenSq = dx * dx + dz * dz
      if (lenSq > 0.04) {
        segs.push({ x1, z1, x2, z2, dx, dz, lenSq })
      }
    }
  }
  return segs
}

const ROAD_WORLD_SEGMENTS: WorldSegment[] = buildWorldSegments(sitePlan.roads.map(r => r.points))
const RAIL_WORLD_SEGMENTS: WorldSegment[] = buildWorldSegments(sitePlan.rails.map(r => r.points))

function findNearestSegmentAngle(
  wx: number,
  wz: number,
  segments: readonly WorldSegment[],
  maxDist: number,
): number | null {
  let bestDistSq = maxDist * maxDist
  let bestSeg: WorldSegment | null = null
  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i]!
    const t = clamp(((wx - seg.x1) * seg.dx + (wz - seg.z1) * seg.dz) / seg.lenSq, 0, 1)
    const px = seg.x1 + seg.dx * t
    const pz = seg.z1 + seg.dz * t
    const dSq = (wx - px) * (wx - px) + (wz - pz) * (wz - pz)
    if (dSq < bestDistSq) {
      bestDistSq = dSq
      bestSeg = seg
    }
  }
  if (!bestSeg) return null
  let dx = bestSeg.dx
  let dz = bestSeg.dz
  // 规范朝向：南北向道路统一朝南（+Z，便于 2.5D 俯视观察驾驶室正面）；其余道路统一偏东（+X）
  if (Math.abs(dx) < Math.abs(dz) * 0.24) {
    if (dz < 0) {
      dx = -dx
      dz = -dz
    }
  } else if (dx < 0) {
    dx = -dx
    dz = -dz
  }
  return -Math.atan2(dz, dx)
}

/** 根据站场 CAD 道路/轨道走向自动计算车辆 3D 车身偏航角（rotation.y 弧度）。 */
export function resolveVehicleHeadingRad(wx: number, wz: number): number {
  const roadAngle = findNearestSegmentAngle(wx, wz, ROAD_WORLD_SEGMENTS, 2.2)
  if (roadAngle !== null) return roadAngle
  const railAngle = findNearestSegmentAngle(wx, wz, RAIL_WORLD_SEGMENTS, 1.5)
  if (railAngle !== null) return railAngle
  return 0
}

// =========================================================================
// 共享动态层几何体与材质缓存（全部标记 userData.shared = true，防止 rebuild 误释放）
// =========================================================================

const sharedGeometries = new Map<string, THREE.BufferGeometry>()
const sharedMaterials = new Map<string, THREE.Material>()

function getSharedGeometry<T extends THREE.BufferGeometry>(key: string, factory: () => T): T {
  const cached = sharedGeometries.get(key)
  if (cached) return cached as T
  const geom = factory()
  geom.userData = { ...geom.userData, shared: true }
  sharedGeometries.set(key, geom)
  return geom
}

function getSharedMaterial<T extends THREE.Material>(key: string, factory: () => T): T {
  const cached = sharedMaterials.get(key)
  if (cached) return cached as T
  const mat = factory()
  mat.userData = { ...mat.userData, shared: true }
  sharedMaterials.set(key, mat)
  return mat
}

/** 释放所有动态实体层共享缓存的 Geometry / Material / Texture（用于单测隔离或全局销毁）。 */
export function disposeSharedDynamicResources(): void {
  sharedMaterials.forEach((m) => m.dispose())
  sharedMaterials.clear()
  sharedGeometries.forEach((g) => g.dispose())
  sharedGeometries.clear()
  disposeSharedDynamicTextures()
}

const NOOP_RAYCAST = () => {}

function markNoPick<T extends THREE.Object3D>(obj: T): T {
  obj.userData = { ...obj.userData, noPick: true }
  obj.raycast = NOOP_RAYCAST
  return obj
}

function addSharedUnitMesh(
  parent: THREE.Object3D,
  geom: THREE.BufferGeometry,
  mat: THREE.Material,
  pos: [number, number, number],
  options?: {
    scale?: [number, number, number]
    rot?: [number, number, number]
    castShadow?: boolean
    receiveShadow?: boolean
    renderOrder?: number
    noPick?: boolean
    userData?: Record<string, unknown>
  },
): THREE.Mesh {
  const mesh = new THREE.Mesh(geom, mat)
  mesh.position.set(pos[0], pos[1], pos[2])
  if (options?.scale) mesh.scale.set(options.scale[0], options.scale[1], options.scale[2])
  if (options?.rot) mesh.rotation.set(options.rot[0], options.rot[1], options.rot[2])
  if (options?.castShadow) mesh.castShadow = true
  if (options?.receiveShadow) mesh.receiveShadow = true
  if (options?.renderOrder !== undefined) mesh.renderOrder = options.renderOrder
  if (options?.userData) mesh.userData = { ...mesh.userData, ...options.userData }
  if (options?.noPick) markNoPick(mesh)
  parent.add(mesh)
  return mesh
}

function unitBoxGeom(): THREE.BoxGeometry {
  return getSharedGeometry('unit-box', () => new THREE.BoxGeometry(1, 1, 1))
}

function unitCylGeom(seg = 12): THREE.CylinderGeometry {
  return getSharedGeometry(`unit-cyl-${seg}`, () => new THREE.CylinderGeometry(0.5, 0.5, 1, seg))
}

function unitPlaneXZGeom(): THREE.PlaneGeometry {
  return getSharedGeometry('unit-plane-xz', () => {
    const g = new THREE.PlaneGeometry(1, 1)
    g.rotateX(-Math.PI / 2)
    return g
  })
}

function sharedStdMat(
  key: string,
  params: THREE.MeshStandardMaterialParameters,
): THREE.MeshStandardMaterial {
  return getSharedMaterial(key, () => new THREE.MeshStandardMaterial(params))
}

function sharedBasicMat(
  key: string,
  params: THREE.MeshBasicMaterialParameters,
): THREE.MeshBasicMaterial {
  return getSharedMaterial(key, () => new THREE.MeshBasicMaterial(params))
}

function getContactShadowMaterial(
  shape: 'rect' | 'circle',
  theme: Map3DTheme,
  opacity: number,
): THREE.MeshBasicMaterial | null {
  const tex = getSharedContactShadowTexture(shape, theme)
  if (!tex) return null
  const key = `shadow-mat:${shape}:${theme}:${opacity.toFixed(2)}`
  return sharedBasicMat(key, {
    map: tex,
    transparent: true,
    opacity,
    depthWrite: false,
  })
}

function addCrispBoxEdges(
  parent: THREE.Object3D,
  w: number,
  h: number,
  d: number,
  pos: [number, number, number],
  color: number,
  opacity: number,
  rot?: [number, number, number],
) {
  const unitEdges = getSharedGeometry('unit-box-edges', () => {
    const tmp = new THREE.BoxGeometry(1, 1, 1)
    const edges = new THREE.EdgesGeometry(tmp, 24)
    tmp.dispose()
    return edges
  })
  const lineMat = getSharedMaterial(`edge-line:${color}:${opacity.toFixed(2)}`, () =>
    new THREE.LineBasicMaterial({ color, transparent: opacity < 1, opacity }),
  )
  const segs = markNoPick(new THREE.LineSegments(unitEdges, lineMat))
  segs.position.set(pos[0], pos[1], pos[2])
  segs.scale.set(w, h, d)
  if (rot) segs.rotation.set(rot[0], rot[1], rot[2])
  parent.add(segs)
}

function createSlopedCabGeometry(): THREE.ExtrudeGeometry {
  return getSharedGeometry('truck-sloped-cab', () => {
    // 单位化侧面轮廓（X: -0.5..+0.5 车长方向，Y: 0..1 车高方向，Z: -0.5..+0.5 车宽方向）
    // 车头前挡风玻璃自高度 0.48 起向后斜切，呈现真实重卡空气动力学驾驶室轮廓
    const shape = new THREE.Shape()
    shape.moveTo(-0.5, 0)
    shape.lineTo(0.5, 0)
    shape.lineTo(0.5, 0.44)
    shape.lineTo(0.32, 0.94)
    shape.lineTo(0.24, 1.0)
    shape.lineTo(-0.46, 1.0)
    shape.lineTo(-0.5, 0.94)
    shape.closePath()
    const geom = new THREE.ExtrudeGeometry(shape, {
      depth: 1,
      bevelEnabled: false,
      curveSegments: 2,
    })
    geom.translate(0, 0, -0.5)
    geom.computeVertexNormals()
    return geom
  })
}

// =========================================================================
// 1. 3D 工业安全员小人（Contact AO + 状态双环 + 工装裤 + 反光背心/反光条 + 安全帽）
// =========================================================================

function personVestHex(state: string, dark: boolean): { vest: number; helmet: number; ring: number; emissive: number } {
  if (state === 'danger') {
    return { vest: 0xef4444, helmet: 0xdc2626, ring: 0xef4444, emissive: 0.34 }
  }
  if (state === 'warning') {
    return { vest: 0xf59e0b, helmet: 0xf97316, ring: 0xf59e0b, emissive: dark ? 0.22 : 0.1 }
  }
  if (state === 'offline') {
    return { vest: dark ? 0x64748b : 0x94a3b8, helmet: dark ? 0x475569 : 0x94a3b8, ring: 0x94a3b8, emissive: 0 }
  }
  // 正常态采用高可见度工业荧光安全绿背心 + 安全黄安全帽，兼具真实感与辨识度
  return {
    vest: dark ? 0x84cc16 : 0x65a30d,
    helmet: 0xfacc15,
    ring: 0x22c55e,
    emissive: dark ? 0.16 : 0.04,
  }
}

export function buildPerson3D(
  person: PersonnelPoint,
  wx: number,
  wz: number,
  theme: Map3DTheme,
): THREE.Group {
  const group = new THREE.Group()
  group.name = `person-3d-${person.id}`
  group.position.set(wx, 0, wz)
  group.userData = { personId: person.id, modelKind: 'person' }

  const dark = theme === 'dark'
  const palette = personVestHex(person.state, dark)
  const isDanger = person.state === 'danger'
  const box = unitBoxGeom()
  const cyl = unitCylGeom(10)

  // 1. Contact AO 柔和底影
  const shadowMat = getContactShadowMaterial('circle', theme, dark ? 0.72 : 0.52)
  if (shadowMat) {
    addSharedUnitMesh(group, unitPlaneXZGeom(), shadowMat, [0, 0.052, 0], { scale: [0.56, 1, 0.56], noPick: true })
  }

  // 2. 状态双定位光环（内环 + 外环，危险态红色高亮）
  const innerRingGeom = getSharedGeometry('person-ring-inner', () => {
    const g = new THREE.RingGeometry(0.15, 0.21, 24)
    g.rotateX(-Math.PI / 2)
    return g
  })
  const outerRingGeom = getSharedGeometry('person-ring-outer', () => {
    const g = new THREE.RingGeometry(0.27, 0.34, 28)
    g.rotateX(-Math.PI / 2)
    return g
  })
  const innerRingMat = sharedBasicMat(`person-ring-in:${person.state}:${theme}`, {
    color: palette.ring,
    transparent: true,
    opacity: isDanger ? 0.94 : person.state === 'offline' ? 0.5 : 0.78,
    side: THREE.DoubleSide,
    depthWrite: false,
  })
  const outerRingMat = sharedBasicMat(`person-ring-out:${person.state}:${theme}`, {
    color: palette.ring,
    transparent: true,
    opacity: isDanger ? 0.74 : person.state === 'warning' ? 0.55 : person.state === 'offline' ? 0.28 : 0.38,
    side: THREE.DoubleSide,
    depthWrite: false,
  })
  addSharedUnitMesh(group, innerRingGeom, innerRingMat, [0, 0.064, 0], { noPick: true })
  addSharedUnitMesh(group, outerRingGeom, outerRingMat, [0, 0.062, 0], { noPick: true })

  // 共享人体工业材质
  const bootMat = sharedStdMat('person-boot', { color: 0x1e293b, roughness: 0.85, metalness: 0.1 })
  const pantsMat = sharedStdMat(`person-pants:${theme}`, {
    color: dark ? 0x1e3a5f : 0x293b52,
    roughness: 0.82,
    metalness: 0.08,
  })
  const sleeveMat = sharedStdMat(`person-sleeve:${theme}`, {
    color: dark ? 0x28476e : 0x334e6f,
    roughness: 0.78,
    metalness: 0.08,
  })
  const vestMat = sharedStdMat(`person-vest:${person.state}:${theme}`, {
    color: palette.vest,
    emissive: palette.emissive > 0 ? palette.vest : 0x000000,
    emissiveIntensity: palette.emissive,
    roughness: 0.48,
    metalness: 0.08,
  })
  const stripeMat = sharedStdMat(`person-reflect-stripe:${theme}`, {
    color: 0xf8fafc,
    emissive: 0xe2e8f0,
    emissiveIntensity: dark ? 0.38 : 0.16,
    roughness: 0.22,
    metalness: 0.6,
  })
  const skinMat = sharedStdMat(`person-skin:${theme}`, {
    color: dark ? 0xe0b592 : 0xf0c7a4,
    roughness: 0.7,
    metalness: 0.02,
  })
  const helmetMat = sharedStdMat(`person-helmet:${person.state}:${theme}`, {
    color: palette.helmet,
    emissive: isDanger ? 0xef4444 : 0x000000,
    emissiveIntensity: isDanger ? 0.24 : 0,
    roughness: 0.32,
    metalness: 0.14,
  })

  // 3. 工装劳保鞋 + 双腿工装裤
  for (const xSide of [-0.048, 0.048]) {
    addSharedUnitMesh(group, box, bootMat, [xSide, 0.082, 0.014], {
      scale: [0.068, 0.044, 0.105],
      castShadow: true,
    })
    addSharedUnitMesh(group, cyl, pantsMat, [xSide, 0.19, 0], {
      scale: [0.068, 0.185, 0.072],
      castShadow: true,
    })
  }

  // 4. 躯干 + 高可见度荧光反光背心 + 双横向反光条 + 竖向肩带反光条
  addSharedUnitMesh(group, box, vestMat, [0, 0.365, 0], {
    scale: [0.205, 0.185, 0.122],
    castShadow: true,
  })
  // 双道横向反光条
  for (const yStripe of [0.315, 0.385]) {
    addSharedUnitMesh(group, box, stripeMat, [0, yStripe, 0], {
      scale: [0.214, 0.022, 0.132],
    })
  }
  // 左右竖向反光肩带
  for (const xStrap of [-0.056, 0.056]) {
    addSharedUnitMesh(group, box, stripeMat, [xStrap, 0.415, 0], {
      scale: [0.022, 0.095, 0.13],
    })
  }

  // 5. 微展双臂 + 双手
  for (const dir of [-1, 1]) {
    addSharedUnitMesh(group, cyl, sleeveMat, [dir * 0.132, 0.355, 0], {
      scale: [0.052, 0.175, 0.054],
      rot: [0, 0, dir * 0.18],
      castShadow: true,
    })
    const handGeom = getSharedGeometry('person-hand', () => new THREE.SphereGeometry(0.028, 8, 8))
    addSharedUnitMesh(group, handGeom, skinMat, [dir * 0.15, 0.262, 0.01])
  }

  // 6. 头部 + 带帽檐工业安全帽（帽壳 + 顶筋 + 前帽檐）
  const headGeom = getSharedGeometry('person-head', () => new THREE.SphereGeometry(0.068, 12, 10))
  addSharedUnitMesh(group, headGeom, skinMat, [0, 0.505, 0], { castShadow: true })

  const domeGeom = getSharedGeometry('person-helmet-dome', () =>
    new THREE.SphereGeometry(0.084, 14, 10, 0, Math.PI * 2, 0, Math.PI * 0.58),
  )
  addSharedUnitMesh(group, domeGeom, helmetMat, [0, 0.515, 0], { castShadow: true })
  // 安全帽顶部加强筋与前帽檐
  addSharedUnitMesh(group, box, helmetMat, [0, 0.592, 0], { scale: [0.028, 0.022, 0.13] })
  addSharedUnitMesh(group, box, helmetMat, [0, 0.526, 0.068], {
    scale: [0.135, 0.018, 0.072],
    rot: [0.14, 0, 0],
    castShadow: true,
  })

  // 7. 透明点击拾取包络体（放大点击热区，绝不渲染或投射阴影，确保 3D 本体单击稳定命中）
  const hitGeom = getSharedGeometry('person-hit-vol', () => new THREE.CylinderGeometry(0.25, 0.25, 0.68, 8))
  const hitMat = sharedBasicMat('invisible-hit-mat', {
    transparent: true,
    opacity: 0,
    depthWrite: false,
  })
  addSharedUnitMesh(group, hitGeom, hitMat, [0, 0.36, 0])

  return group
}

// =========================================================================
// 2. 精致工业重卡（智能分型：厢式/平板钢筋/粉煤灰罐车 + 自动道路朝向对齐）
// =========================================================================

export function buildVehicle3D(
  eq: EquipmentPoint,
  wx: number,
  wz: number,
  vehH: number,
  accentColor: number,
  theme: Map3DTheme,
): THREE.Group {
  const dims = resolveVehicleDimensions(eq, vehH)
  const { subtype, length, width, height } = dims
  const truck = new THREE.Group()
  truck.name = `vehicle-3d-${eq.id}`
  truck.position.set(wx, 0, wz)
  truck.rotation.y = resolveVehicleHeadingRad(wx, wz)
  truck.userData = { equipmentId: eq.id, modelKind: 'vehicle', vehicleSubtype: subtype }

  const dark = theme === 'dark'
  const state = eq.state
  const box = unitBoxGeom()
  const cyl = unitCylGeom(14)

  const wheelR = 0.115
  const wheelW = 0.092
  const chassisY = wheelR + 0.065
  const deckTopY = chassisY + 0.055

  // 1. 底盘 Contact AO 阴影
  const shadowMat = getContactShadowMaterial('rect', theme, dark ? 0.78 : 0.62)
  if (shadowMat) {
    addSharedUnitMesh(truck, unitPlaneXZGeom(), shadowMat, [0, 0.052, 0], {
      scale: [length + 0.42, 1, width + 0.38],
      noPick: true,
    })
  }

  // 共享重卡工业材质
  const chassisMat = sharedStdMat(`truck-chassis:${theme}`, {
    color: dark ? 0x1e293b : 0x334155,
    roughness: 0.72,
    metalness: 0.46,
  })
  const tireMat = sharedStdMat('truck-tire', { color: 0x1c222a, roughness: 0.92, metalness: 0.06 })
  const hubMat = sharedStdMat(`truck-hub:${theme}`, {
    color: dark ? 0xcbd5e1 : 0xdbe4ee,
    roughness: 0.24,
    metalness: 0.82,
  })
  const fenderMat = sharedStdMat(`truck-fender:${theme}`, {
    color: dark ? 0x334155 : 0x475569,
    roughness: 0.64,
    metalness: 0.35,
  })
  const cabMat = sharedStdMat(`truck-cab:${accentColor}:${theme}`, {
    color: accentColor,
    roughness: 0.36,
    metalness: 0.28,
  })
  const glassMat = sharedStdMat(`truck-glass:${theme}`, {
    color: dark ? 0x0b192c : 0x1b2b3e,
    roughness: 0.14,
    metalness: 0.76,
  })
  const grilleMat = sharedStdMat(`truck-grille:${theme}`, {
    color: dark ? 0x94a3b8 : 0xcbd5e1,
    roughness: 0.28,
    metalness: 0.78,
  })
  const headlightMat = sharedStdMat(`truck-headlight:${theme}`, {
    color: 0xfff8dc,
    emissive: 0xffe8a3,
    emissiveIntensity: dark ? 0.62 : 0.18,
    roughness: 0.2,
    metalness: 0.1,
  })
  const taillightMat = sharedStdMat(`truck-taillight:${theme}`, {
    color: 0xdc2626,
    emissive: 0xef4444,
    emissiveIntensity: dark ? 0.58 : 0.18,
    roughness: 0.25,
    metalness: 0.1,
  })
  const acUnitMat = sharedStdMat(`truck-ac:${theme}`, {
    color: dark ? 0xcbd5e1 : 0xf1f5f9,
    roughness: 0.5,
    metalness: 0.15,
  })

  // 2. 双纵梁底盘 + 侧油箱/工具箱 + 前后保险杠 + 前后车灯
  const cabLen = clamp(length * 0.26, 0.40, 0.48)
  const cabGap = 0.05
  const cargoLen = length - cabLen - cabGap
  const cabCenterX = length / 2 - cabLen / 2
  const cargoCenterX = -length / 2 + cargoLen / 2

  for (const zRail of [-width * 0.28, width * 0.28]) {
    addSharedUnitMesh(truck, box, chassisMat, [0, chassisY, zRail], {
      scale: [length * 0.96, 0.085, 0.075],
      castShadow: true,
    })
  }
  // 中心底盘连接板与侧油箱
  addSharedUnitMesh(truck, box, chassisMat, [-0.06, chassisY, 0], {
    scale: [length * 0.88, 0.06, width * 0.54],
  })
  for (const zTank of [-width * 0.42, width * 0.42]) {
    addSharedUnitMesh(truck, box, fenderMat, [cabCenterX - cabLen * 0.78, chassisY - 0.02, zTank], {
      scale: [0.28, 0.11, 0.10],
    })
  }

  // 前保险杠 + 尾部防钻杠 + 暖白前大灯 + 红色尾灯
  const frontX = length / 2 + 0.02
  const rearX = -length / 2 - 0.01
  addSharedUnitMesh(truck, box, fenderMat, [frontX, chassisY + 0.02, 0], {
    scale: [0.06, 0.11, width * 0.98],
    castShadow: true,
  })
  addSharedUnitMesh(truck, box, fenderMat, [rearX, chassisY - 0.01, 0], {
    scale: [0.05, 0.08, width * 0.92],
  })
  for (const zLight of [-width * 0.34, width * 0.34]) {
    addSharedUnitMesh(truck, box, headlightMat, [frontX + 0.032, chassisY + 0.03, zLight], {
      scale: [0.022, 0.048, 0.085],
    })
    addSharedUnitMesh(truck, box, taillightMat, [rearX - 0.026, chassisY + 0.02, zLight], {
      scale: [0.022, 0.045, 0.082],
    })
  }

  // 3. 重卡车轮（前桥 + 双后桥 / 平板半挂三后桥）+ 亮银轮毂盖 + 车轴 + 挡泥板
  const frontAxleX = cabCenterX + 0.02
  const rearAxlesX = subtype === 'flatbed'
    ? [-length / 2 + 0.24, -length / 2 + 0.50, -length / 2 + 0.76]
    : [-length / 2 + 0.24, -length / 2 + 0.51]
  const allAxles = [frontAxleX, ...rearAxlesX]
  const wheelZ = width * 0.45

  for (const axX of allAxles) {
    // 车轴钢杆
    addSharedUnitMesh(truck, cyl, chassisMat, [axX, wheelR + 0.035, 0], {
      scale: [0.048, width * 0.92, 0.048],
      rot: [Math.PI / 2, 0, 0],
    })
    // 左右轮胎 + 亮银金属轮毂盖
    for (const dir of [-1, 1]) {
      addSharedUnitMesh(truck, cyl, tireMat, [axX, wheelR + 0.035, dir * wheelZ], {
        scale: [wheelR * 2, wheelW, wheelR * 2],
        rot: [Math.PI / 2, 0, 0],
        castShadow: true,
      })
      addSharedUnitMesh(truck, cyl, hubMat, [axX, wheelR + 0.035, dir * (wheelZ + wheelW * 0.36)], {
        scale: [wheelR * 1.12, 0.036, wheelR * 1.12],
        rot: [Math.PI / 2, 0, 0],
      })
    }
  }
  // 后桥群挡泥板护罩
  const rearMinX = Math.min(...rearAxlesX) - 0.14
  const rearMaxX = Math.max(...rearAxlesX) + 0.14
  for (const dir of [-1, 1]) {
    addSharedUnitMesh(truck, box, fenderMat, [(rearMinX + rearMaxX) / 2, wheelR * 2 + 0.045, dir * wheelZ], {
      scale: [rearMaxX - rearMinX, 0.028, wheelW + 0.025],
    })
  }

  // 4. 斜切挡风玻璃重卡驾驶室 + 后视镜 + 进气格栅 + 车顶空调罩 + 风险警示灯
  const cabH = clamp((height - deckTopY) * 0.88, 0.36, 0.50)
  const cabW = width * 0.93
  const cabGeom = createSlopedCabGeometry()
  const cabMesh = addSharedUnitMesh(truck, cabGeom, cabMat, [cabCenterX, deckTopY, 0], {
    scale: [cabLen, cabH, cabW],
    castShadow: true,
    receiveShadow: true,
  })
  cabMesh.userData = { part: 'cab' }

  // 前斜挡风玻璃（严格贴合驾驶室 0.44..0.94 斜面倾角）
  const wsAngle = Math.atan2(0.18 * cabLen, 0.50 * cabH)
  const wsLen = Math.hypot(0.18 * cabLen, 0.50 * cabH) * 0.82
  addSharedUnitMesh(truck, box, glassMat, [cabCenterX + cabLen * 0.415, deckTopY + cabH * 0.69, 0], {
    scale: [0.026, wsLen, cabW * 0.88],
    rot: [0, 0, wsAngle],
  })
  // 左右侧窗玻璃
  addSharedUnitMesh(truck, box, glassMat, [cabCenterX + cabLen * 0.05, deckTopY + cabH * 0.68, 0], {
    scale: [cabLen * 0.56, cabH * 0.38, cabW + 0.012],
  })
  // 金属进气格栅（深色凹底 + 三道银色金属格栅条）
  addSharedUnitMesh(truck, box, chassisMat, [cabCenterX + cabLen * 0.495, deckTopY + cabH * 0.24, 0], {
    scale: [0.024, cabH * 0.28, cabW * 0.66],
  })
  for (const frac of [0.16, 0.24, 0.32]) {
    addSharedUnitMesh(truck, box, grilleMat, [cabCenterX + cabLen * 0.508, deckTopY + cabH * frac, 0], {
      scale: [0.016, 0.018, cabW * 0.60],
    })
  }
  // 左右后视镜（支架 + 镜片）
  for (const dir of [-1, 1]) {
    addSharedUnitMesh(truck, box, chassisMat, [cabCenterX + cabLen * 0.34, deckTopY + cabH * 0.72, dir * (cabW * 0.55)], {
      scale: [0.022, 0.018, 0.075],
    })
    addSharedUnitMesh(truck, box, chassisMat, [cabCenterX + cabLen * 0.35, deckTopY + cabH * 0.68, dir * (cabW * 0.61)], {
      scale: [0.028, 0.11, 0.036],
    })
  }
  // 车顶空调罩
  addSharedUnitMesh(truck, box, acUnitMat, [cabCenterX - cabLen * 0.1, deckTopY + cabH + 0.035, 0], {
    scale: [cabLen * 0.42, 0.068, cabW * 0.56],
    castShadow: true,
  })

  // 5. 按子车型构建差异化货厢/载物上装
  const bodyH = Math.max(0.38, height - deckTopY)

  if (subtype === 'flatbed') {
    // 钢筋/钢材平板半挂车：低栏板拖板 + 驾驶室后挡板 + 码放金属钢筋捆与捆扎带
    const deckMat = sharedStdMat(`flatbed-deck:${theme}`, {
      color: dark ? 0x2c4461 : 0x64748b,
      roughness: 0.64,
      metalness: 0.42,
    })
    const headboardMat = sharedStdMat(`flatbed-head:${accentColor}:${theme}`, {
      color: accentColor,
      roughness: 0.45,
      metalness: 0.3,
    })
    const rebarMat = sharedStdMat(`flatbed-rebar:${theme}`, {
      color: dark ? 0x94a3b8 : 0x7c8ea3,
      roughness: 0.36,
      metalness: 0.74,
    })
    const strapMat = sharedStdMat(`flatbed-strap:${theme}`, {
      color: dark ? 0x0f172a : 0x1e293b,
      roughness: 0.42,
      metalness: 0.35,
    })

    // 平板主甲板 + 低侧边护栏
    addSharedUnitMesh(truck, box, deckMat, [cargoCenterX, deckTopY + 0.032, 0], {
      scale: [cargoLen, 0.064, width],
      castShadow: true,
      receiveShadow: true,
    })
    for (const dir of [-1, 1]) {
      addSharedUnitMesh(truck, box, headboardMat, [cargoCenterX, deckTopY + 0.092, dir * (width / 2 - 0.018)], {
        scale: [cargoLen, 0.062, 0.028],
      })
    }
    // 车头后防撞龙门挡板
    addSharedUnitMesh(truck, box, headboardMat, [cargoCenterX + cargoLen / 2 - 0.035, deckTopY + 0.22, 0], {
      scale: [0.055, 0.34, width * 0.96],
      castShadow: true,
    })
    // 码放双层金属钢筋捆（共 9 捆长圆钢束，层次分明）
    const bundleLen = cargoLen * 0.88
    const bundleCenterX = cargoCenterX - 0.02
    const rows: Array<{ y: number; zs: number[] }> = [
      { y: deckTopY + 0.115, zs: [-width * 0.30, -width * 0.10, width * 0.10, width * 0.30] },
      { y: deckTopY + 0.205, zs: [-width * 0.20, 0, width * 0.20] },
    ]
    for (const row of rows) {
      for (const zPos of row.zs) {
        addSharedUnitMesh(truck, cyl, rebarMat, [bundleCenterX, row.y, zPos], {
          scale: [0.092, bundleLen, 0.092],
          rot: [0, 0, Math.PI / 2],
          castShadow: true,
        })
      }
    }
    // 三道高对比捆扎带（环箍整捆钢筋）
    for (const frac of [-0.32, 0, 0.32]) {
      addSharedUnitMesh(truck, box, strapMat, [bundleCenterX + bundleLen * frac, deckTopY + 0.165, 0], {
        scale: [0.042, 0.19, width * 0.82],
      })
    }
  } else if (subtype === 'tanker') {
    // 粉煤灰/水泥散装罐车：卧式圆柱压力罐体 + 前后封头 + 顶部人孔盖 + 侧护栏 + 尾梯
    const tankRadius = Math.min(width * 0.48, bodyH * 0.50)
    const tankCylLen = Math.max(0.55, cargoLen - tankRadius * 1.15)
    const tankCenterY = deckTopY + tankRadius + 0.045
    const tankBodyColor = state === 'danger'
      ? (dark ? 0xb91c1c : 0xfee2e2)
      : state === 'warning'
        ? (dark ? 0xb45309 : 0xfef3c7)
        : (dark ? 0x6f93ba : 0xf1f5fa)
    const tankMat = sharedStdMat(`tanker-body:${state}:${theme}`, {
      color: tankBodyColor,
      roughness: 0.34,
      metalness: 0.46,
    })
    const tankBandMat = sharedStdMat(`tanker-band:${accentColor}:${theme}`, {
      color: accentColor,
      roughness: 0.38,
      metalness: 0.25,
    })
    const railMat = sharedStdMat(`tanker-rail:${theme}`, {
      color: dark ? 0xcbd5e1 : 0x475569,
      roughness: 0.42,
      metalness: 0.68,
    })

    // 卧式圆柱主罐体
    addSharedUnitMesh(truck, cyl, tankMat, [cargoCenterX, tankCenterY, 0], {
      scale: [tankRadius * 2, tankCylLen, tankRadius * 2],
      rot: [0, 0, Math.PI / 2],
      castShadow: true,
      receiveShadow: true,
    })
    // 前后半球封头
    const domeGeom = getSharedGeometry('tanker-dome', () => new THREE.SphereGeometry(0.5, 14, 10))
    for (const dir of [-1, 1]) {
      addSharedUnitMesh(truck, domeGeom, tankMat, [cargoCenterX + dir * (tankCylLen / 2), tankCenterY, 0], {
        scale: [tankRadius * 1.12, tankRadius * 2, tankRadius * 2],
        castShadow: true,
      })
    }
    // 罐体加强环箍与状态色带
    for (const frac of [-0.30, 0, 0.30]) {
      addSharedUnitMesh(truck, cyl, tankBandMat, [cargoCenterX + tankCylLen * frac, tankCenterY, 0], {
        scale: [tankRadius * 2.04, 0.055, tankRadius * 2.04],
        rot: [0, 0, Math.PI / 2],
      })
    }
    // 罐底鞍座支腿
    for (const frac of [-0.32, 0.32]) {
      addSharedUnitMesh(truck, box, chassisMat, [cargoCenterX + tankCylLen * frac, deckTopY + 0.06, 0], {
        scale: [0.10, 0.12, width * 0.72],
      })
    }
    // 顶部走道与 3 座人孔盖
    const tankTopY = tankCenterY + tankRadius
    addSharedUnitMesh(truck, box, railMat, [cargoCenterX, tankTopY + 0.015, 0], {
      scale: [tankCylLen * 0.88, 0.02, 0.18],
    })
    for (const frac of [-0.28, 0, 0.28]) {
      addSharedUnitMesh(truck, cyl, railMat, [cargoCenterX + tankCylLen * frac, tankTopY + 0.045, 0], {
        scale: [0.14, 0.052, 0.14],
      })
    }
    // 顶部左右安全侧护栏
    for (const dir of [-1, 1]) {
      addSharedUnitMesh(truck, box, railMat, [cargoCenterX, tankTopY + 0.095, dir * 0.135], {
        scale: [tankCylLen * 0.88, 0.016, 0.016],
      })
      for (const frac of [-0.42, 0, 0.42]) {
        addSharedUnitMesh(truck, box, railMat, [cargoCenterX + tankCylLen * frac, tankTopY + 0.052, dir * 0.135], {
          scale: [0.016, 0.088, 0.016],
        })
      }
    }
    // 尾部攀爬梯（双立杆 + 5 级横档）
    const ladderX = cargoCenterX - tankCylLen / 2 - tankRadius * 0.56
    for (const dir of [-1, 1]) {
      addSharedUnitMesh(truck, box, railMat, [ladderX, deckTopY + bodyH * 0.52, dir * 0.085], {
        scale: [0.018, bodyH * 0.96, 0.018],
      })
    }
    for (let r = 0; r < 5; r++) {
      const ry = deckTopY + 0.08 + (r * (bodyH * 0.82)) / 4
      addSharedUnitMesh(truck, box, railMat, [ladderX, ry, 0], {
        scale: [0.016, 0.016, 0.17],
      })
    }
  } else {
    // 厢式/集装箱货车：瓦楞钢板侧壁程序化纹理 + 尾部双开门锁杆 + 状态腰线
    const cargoColor = state === 'danger'
      ? (dark ? 0x991b1b : 0xfee2e2)
      : state === 'warning'
        ? (dark ? 0x92400e : 0xfef3c7)
        : (dark ? 0x3b6594 : 0xeef4fb)
    const corrugatedTex = getSharedContainerCorrugatedTexture(theme)
    const sideMat = sharedStdMat(`box-side:${state}:${theme}:${corrugatedTex ? 1 : 0}`, {
      color: cargoColor,
      ...(corrugatedTex ? { map: corrugatedTex } : {}),
      roughness: 0.44,
      metalness: 0.24,
    })
    const plainMat = sharedStdMat(`box-plain:${state}:${theme}`, {
      color: cargoColor,
      roughness: 0.48,
      metalness: 0.22,
    })
    // BoxGeometry 6 面顺序：+X(前), -X(后门), +Y(顶), -Y(底), +Z(右侧), -Z(左侧)
    const boxMaterials = [plainMat, plainMat, plainMat, plainMat, sideMat, sideMat]
    const cargoMesh = new THREE.Mesh(box, boxMaterials)
    cargoMesh.position.set(cargoCenterX, deckTopY + bodyH / 2, 0)
    cargoMesh.scale.set(cargoLen, bodyH, width)
    cargoMesh.castShadow = true
    cargoMesh.receiveShadow = true
    truck.add(cargoMesh)

    addCrispBoxEdges(
      truck,
      cargoLen,
      bodyH,
      width,
      [cargoCenterX, deckTopY + bodyH / 2, 0],
      accentColor,
      state === 'normal' ? 0.65 : 0.94,
    )

    // 侧面状态色腰带条
    const stripeMat = sharedStdMat(`box-stripe:${accentColor}:${state}`, {
      color: accentColor,
      roughness: 0.34,
      metalness: 0.16,
      emissive: state === 'danger' ? accentColor : 0x000000,
      emissiveIntensity: state === 'danger' ? 0.32 : 0,
    })
    addSharedUnitMesh(truck, box, stripeMat, [cargoCenterX, deckTopY + bodyH * 0.24, 0], {
      scale: [cargoLen + 0.012, 0.068, width + 0.014],
    })

    // 尾部双开门中缝 + 4 根金属竖向锁杆
    const doorX = cargoCenterX - cargoLen / 2 - 0.008
    addSharedUnitMesh(truck, box, chassisMat, [doorX, deckTopY + bodyH / 2, 0], {
      scale: [0.014, bodyH * 0.94, 0.016],
    })
    for (const zRod of [-width * 0.34, -width * 0.12, width * 0.12, width * 0.34]) {
      addSharedUnitMesh(truck, cyl, grilleMat, [doorX - 0.01, deckTopY + bodyH / 2, zRod], {
        scale: [0.018, bodyH * 0.88, 0.018],
      })
    }
  }

  // 6. 风险态车顶警示灯 + 地面高亮警示框
  if (state === 'danger' || state === 'warning') {
    const beaconMat = sharedStdMat(`truck-beacon:${accentColor}`, {
      color: accentColor,
      emissive: accentColor,
      emissiveIntensity: 0.72,
      roughness: 0.25,
    })
    addSharedUnitMesh(truck, cyl, beaconMat, [cabCenterX + cabLen * 0.15, deckTopY + cabH + 0.045, 0], {
      scale: [0.095, 0.08, 0.095],
    })

    const halfL = length / 2 + 0.16
    const halfW = width / 2 + 0.14
    const haloPts = [
      new THREE.Vector3(-halfL, 0.075, -halfW),
      new THREE.Vector3(halfL, 0.075, -halfW),
      new THREE.Vector3(halfL, 0.075, halfW),
      new THREE.Vector3(-halfL, 0.075, halfW),
    ]
    const haloGeom = new THREE.BufferGeometry().setFromPoints(haloPts)
    const haloMat = getSharedMaterial(`truck-halo:${accentColor}`, () =>
      new THREE.LineBasicMaterial({ color: accentColor, transparent: true, opacity: 0.9 }),
    )
    truck.add(markNoPick(new THREE.LineLoop(haloGeom, haloMat)))
  }

  return truck
}

// =========================================================================
// 3. 龙门吊动态吊具升级（立体钢缆 + 滑轮组细节 + 四只转锁爪/双钩头）
// =========================================================================

export function buildCraneSpreader3D(
  eq: EquipmentPoint,
  wx: number,
  wz: number,
  hookM: number,
  accentColor: number,
  theme: Map3DTheme,
): THREE.Group {
  const crane = new THREE.Group()
  crane.name = `crane-3d-${eq.id}`
  crane.userData = { equipmentId: eq.id, modelKind: 'crane' }

  const topY = CRANE_TROLLEY_TOP_Y
  const hookY = clampCraneHookWorldY(hookM)
  const dark = theme === 'dark'
  const box = unitBoxGeom()
  const cyl = unitCylGeom(10)
  const spreaderTex = getSharedSpreaderStripeTexture()

  // 共享材质
  const carriageMat = sharedStdMat(`crane-carriage:${theme}`, {
    color: dark ? 0xfef3c7 : 0xfff7ed,
    roughness: 0.42,
    metalness: 0.3,
  })
  const cableMat = sharedStdMat(`crane-cable:${theme}`, {
    color: dark ? 0xcbd5e1 : 0x475569,
    roughness: 0.34,
    metalness: 0.78,
  })
  const pulleyHousingMat = sharedStdMat('crane-pulley-housing', {
    color: 0xd97706,
    roughness: 0.38,
    metalness: 0.42,
  })
  const sheaveMat = sharedStdMat(`crane-sheave:${theme}`, {
    color: dark ? 0x64748b : 0x334155,
    roughness: 0.36,
    metalness: 0.72,
  })
  const steelDarkMat = sharedStdMat(`crane-steel-dark:${theme}`, {
    color: dark ? 0x94a3b8 : 0x334155,
    roughness: 0.38,
    metalness: 0.74,
  })
  const lockMat = sharedStdMat(`crane-lock:${theme}`, {
    color: dark ? 0xf59e0b : 0xb45309,
    roughness: 0.44,
    metalness: 0.38,
  })

  // 1. 上部卷扬小车与卷筒
  addSharedUnitMesh(crane, box, carriageMat, [wx, topY + 0.08, wz], {
    scale: [0.68, 0.22, 0.62],
    castShadow: true,
  })
  addCrispBoxEdges(crane, 0.68, 0.22, 0.62, [wx, topY + 0.08, wz], 0xd97706, 0.85)
  for (const xDrum of [-0.19, 0.19]) {
    addSharedUnitMesh(crane, cyl, sheaveMat, [wx + xDrum, topY - 0.02, wz], {
      scale: [0.11, 0.36, 0.11],
      rot: [Math.PI / 2, 0, 0],
    })
  }

  // 2. 四根立体圆柱钢缆（替换原先 1px 细线，挂载 ropeTopY / ropeBottomY 便于单测校验零倒挂）
  const pulleyY = hookY + 0.25
  const cableStartY = topY - 0.02
  const cableGeom = getSharedGeometry('crane-cable-cyl', () => new THREE.CylinderGeometry(0.017, 0.017, 1, 6))
  const upVec = new THREE.Vector3(0, 1, 0)
  for (const xOff of [-0.22, 0.22]) {
    for (const zOff of [-0.14, 0.14]) {
      const start = new THREE.Vector3(wx + xOff, cableStartY, wz + zOff)
      const end = new THREE.Vector3(wx + xOff * 0.86, pulleyY, wz + zOff * 0.72)
      const delta = end.clone().sub(start)
      const len = Math.max(0.05, delta.length())
      const ropeMesh = new THREE.Mesh(cableGeom, cableMat)
      ropeMesh.position.copy(start).addScaledVector(delta, 0.5)
      ropeMesh.scale.set(1, len, 1)
      ropeMesh.quaternion.setFromUnitVectors(upVec, delta.clone().normalize())
      ropeMesh.castShadow = true
      ropeMesh.userData = {
        isCraneRope: true,
        ropeTopY: start.y,
        ropeBottomY: end.y,
      }
      crane.add(ropeMesh)
    }
  }

  // 3. 金属双滑轮组（滑轮滚筒 + 中心钢轴 + 护板壳体 + 下挂卸扣）
  for (const xOff of [-0.19, 0.19]) {
    addSharedUnitMesh(crane, cyl, sheaveMat, [wx + xOff, pulleyY, wz], {
      scale: [0.16, 0.14, 0.16],
      rot: [Math.PI / 2, 0, 0],
    })
    addSharedUnitMesh(crane, cyl, steelDarkMat, [wx + xOff, pulleyY, wz], {
      scale: [0.055, 0.26, 0.055],
      rot: [Math.PI / 2, 0, 0],
    })
    addSharedUnitMesh(crane, box, pulleyHousingMat, [wx + xOff, pulleyY - 0.055, wz], {
      scale: [0.15, 0.19, 0.24],
      castShadow: true,
    })
    // 连接吊具横梁的钢制卸扣耳板
    addSharedUnitMesh(crane, box, steelDarkMat, [wx + xOff, hookY + 0.11, wz], {
      scale: [0.065, 0.12, 0.09],
    })
  }

  // 4. 警示斜纹吊具主梁 + 两端旋锁端梁
  const beamMat = sharedStdMat(`crane-beam:${spreaderTex ? 1 : 0}`, {
    color: spreaderTex ? 0xffffff : 0xf59e0b,
    ...(spreaderTex ? { map: spreaderTex } : {}),
    roughness: 0.42,
    metalness: 0.22,
  })
  addSharedUnitMesh(crane, box, beamMat, [wx, hookY, wz], {
    scale: [1.36, 0.16, 0.46],
    castShadow: true,
  })
  addCrispBoxEdges(crane, 1.36, 0.16, 0.46, [wx, hookY, wz], dark ? 0xfef3c7 : 0x78350f, 0.88)

  for (const xOff of [-0.66, 0.66]) {
    addSharedUnitMesh(crane, box, lockMat, [wx + xOff, hookY - 0.02, wz], {
      scale: [0.18, 0.22, 0.54],
      castShadow: true,
    })
    // 四只底部转锁爪（每端前后各 1 只，含导向翼与锁舌）
    for (const zClaw of [-0.21, 0.21]) {
      addSharedUnitMesh(crane, box, steelDarkMat, [wx + xOff, hookY - 0.17, wz + zClaw], {
        scale: [0.068, 0.11, 0.068],
      })
      addSharedUnitMesh(crane, box, pulleyHousingMat, [wx + xOff, hookY - 0.23, wz + zClaw], {
        scale: [0.092, 0.036, 0.045],
      })
    }
  }

  // 双锻钢吊钩头（吊具内侧双钩）
  for (const xHook of [-0.26, 0.26]) {
    addSharedUnitMesh(crane, cyl, steelDarkMat, [wx + xHook, hookY - 0.13, wz], {
      scale: [0.048, 0.10, 0.048],
    })
    addSharedUnitMesh(crane, box, steelDarkMat, [wx + xHook + 0.022, hookY - 0.19, wz], {
      scale: [0.09, 0.042, 0.045],
      rot: [0, 0, -0.35],
    })
  }

  // 5. 吊具地面投影双圈 + 垂准虚线
  const spotGeom = getSharedGeometry('crane-spot-ring', () => {
    const g = new THREE.RingGeometry(0.36, 0.5, 24)
    g.rotateX(-Math.PI / 2)
    return g
  })
  const spotMat = sharedBasicMat(`crane-spot:${accentColor}`, {
    color: accentColor,
    transparent: true,
    opacity: 0.65,
    side: THREE.DoubleSide,
    depthWrite: false,
  })
  addSharedUnitMesh(crane, spotGeom, spotMat, [wx, 0.088, wz], { noPick: true })

  const plumbGeom = new THREE.BufferGeometry().setFromPoints([
    new THREE.Vector3(wx, 0.09, wz),
    new THREE.Vector3(wx, hookY - 0.22, wz),
  ])
  const plumbMat = getSharedMaterial(`crane-plumb:${accentColor}`, () =>
    new THREE.LineDashedMaterial({
      color: accentColor,
      dashSize: 0.18,
      gapSize: 0.14,
      transparent: true,
      opacity: 0.68,
    }),
  )
  const plumb = markNoPick(new THREE.Line(plumbGeom, plumbMat))
  plumb.computeLineDistances()
  crane.add(plumb)

  return crane
}

// =========================================================================
// 4. 立体翻箱机精模（底座导轨 + 加强肋龙门架 + 双液压油缸 + 顶框倾翻车斗 + 三色灯塔）
// =========================================================================

export function buildTipper3D(
  eq: EquipmentPoint,
  wx: number,
  wz: number,
  accentColor: number,
  theme: Map3DTheme,
): THREE.Group {
  const tipper = new THREE.Group()
  tipper.name = `tipper-3d-${eq.id}`
  tipper.position.set(wx, 0, wz)
  tipper.userData = { equipmentId: eq.id, modelKind: 'tipper' }

  const dark = theme === 'dark'
  const box = unitBoxGeom()
  const cyl = unitCylGeom(12)
  const spreaderTex = getSharedSpreaderStripeTexture()

  // 1. Contact AO 底影
  const shadowMat = getContactShadowMaterial('rect', theme, dark ? 0.74 : 0.60)
  if (shadowMat) {
    addSharedUnitMesh(tipper, unitPlaneXZGeom(), shadowMat, [0, 0.052, 0], { scale: [1.62, 1, 1.24], noPick: true })
  }

  const baseMat = sharedStdMat(`tipper-base:${theme}`, {
    color: dark ? 0x243b57 : 0x475569,
    roughness: 0.66,
    metalness: 0.44,
  })
  const frameMat = sharedStdMat(`tipper-frame:${accentColor}:${theme}`, {
    color: accentColor,
    roughness: 0.42,
    metalness: 0.36,
  })
  const cradleMat = sharedStdMat(`tipper-cradle:${theme}`, {
    color: dark ? 0x3b608a : 0xdce6f2,
    roughness: 0.46,
    metalness: 0.28,
  })
  const barrelMat = sharedStdMat(`tipper-hyd-barrel:${theme}`, {
    color: dark ? 0x1e3a5f : 0x1f2937,
    roughness: 0.42,
    metalness: 0.56,
  })
  const pistonMat = sharedStdMat('tipper-hyd-piston', {
    color: 0xe2e8f0,
    roughness: 0.16,
    metalness: 0.90,
  })
  const guardMat = sharedStdMat(`tipper-guard:${spreaderTex ? 1 : 0}`, {
    color: spreaderTex ? 0xffffff : 0xf59e0b,
    ...(spreaderTex ? { map: spreaderTex } : {}),
    roughness: 0.42,
    metalness: 0.2,
  })

  // 2. 底座双导轨（跨置在翻箱区外缘 z=±0.38，避免与静态轨道台穿模）+ 两端横梁
  for (const zRail of [-0.38, 0.38]) {
    addSharedUnitMesh(tipper, box, baseMat, [0, 0.10, zRail], {
      scale: [1.26, 0.12, 0.14],
      castShadow: true,
      receiveShadow: true,
    })
  }
  for (const xTie of [-0.55, 0.55]) {
    addSharedUnitMesh(tipper, box, baseMat, [xTie, 0.085, 0], {
      scale: [0.14, 0.09, 0.88],
      receiveShadow: true,
    })
  }

  // 3. 带加强肋板重型龙门架（双侧 H 型立柱 + 底部/顶部三角形加强肋 + 顶横梁 + 黑黄护角）
  for (const xCol of [-0.50, 0.50]) {
    for (const zCol of [-0.36, 0.36]) {
      addSharedUnitMesh(tipper, box, frameMat, [xCol, 0.68, zCol], {
        scale: [0.11, 1.08, 0.11],
        castShadow: true,
      })
      // 底座加强肋板（斜撑腹板）
      addSharedUnitMesh(tipper, box, baseMat, [xCol * 0.84, 0.23, zCol], {
        scale: [0.15, 0.18, 0.055],
        rot: [0, 0, xCol > 0 ? 0.52 : -0.52],
      })
    }
    // 侧向联系纵梁
    addSharedUnitMesh(tipper, box, frameMat, [xCol, 1.18, 0], {
      scale: [0.12, 0.13, 0.84],
      castShadow: true,
    })
  }
  // 顶部双主横梁
  for (const zBeam of [-0.36, 0.36]) {
    addSharedUnitMesh(tipper, box, frameMat, [0, 1.24, zBeam], {
      scale: [1.14, 0.13, 0.13],
      castShadow: true,
    })
    addCrispBoxEdges(tipper, 1.14, 0.13, 0.13, [0, 1.24, zBeam], dark ? 0xbae6fd : 0x1e293b, 0.55)
  }
  // 四角黑黄警示护角
  for (const xC of [-0.56, 0.56]) {
    for (const zC of [-0.39, 0.39]) {
      addSharedUnitMesh(tipper, box, guardMat, [xC, 0.30, zC], {
        scale: [0.13, 0.22, 0.13],
      })
    }
  }

  // 4. 双液压油缸（深色缸筒 + 亮银金属活塞杆，自底座铰支斜顶至倾翻车斗）
  for (const zHyd of [-0.30, 0.30]) {
    const hydPivot = new THREE.Group()
    hydPivot.position.set(-0.34, 0.18, zHyd)
    hydPivot.rotation.z = -0.58
    // 缸筒（下段）
    addSharedUnitMesh(hydPivot, cyl, barrelMat, [0, 0.20, 0], {
      scale: [0.078, 0.36, 0.078],
      castShadow: true,
    })
    // 缸盖法兰环
    addSharedUnitMesh(hydPivot, cyl, baseMat, [0, 0.39, 0], {
      scale: [0.095, 0.035, 0.095],
    })
    // 亮银活塞杆（上段伸出顶举车斗）
    addSharedUnitMesh(hydPivot, cyl, pistonMat, [0, 0.60, 0], {
      scale: [0.044, 0.40, 0.044],
      castShadow: true,
    })
    tipper.add(hydPivot)
  }

  // 5. 带顶框骨架的倾翻车斗（抬升至 y=0.75 彻底避开底部静态轨道槽，清晰呈现倾翻角度与顶框锁紧结构）
  const cradleGroup = new THREE.Group()
  cradleGroup.position.set(0.02, 0.75, 0)
  cradleGroup.rotation.z = 0.32
  // 车斗主箱体（底部 + 三面围板）
  addSharedUnitMesh(cradleGroup, box, cradleMat, [0, -0.06, 0], {
    scale: [0.74, 0.28, 0.48],
    castShadow: true,
  })
  addCrispBoxEdges(cradleGroup, 0.74, 0.28, 0.48, [0, -0.06, 0], accentColor, 0.8)
  // 车斗顶框骨架（四角立柱 + 顶部封闭矩形锁紧框）
  for (const xP of [-0.35, 0.35]) {
    for (const zP of [-0.22, 0.22]) {
      addSharedUnitMesh(cradleGroup, box, frameMat, [xP, 0.14, zP], {
        scale: [0.042, 0.16, 0.042],
      })
    }
  }
  for (const zR of [-0.22, 0.22]) {
    addSharedUnitMesh(cradleGroup, box, frameMat, [0, 0.22, zR], {
      scale: [0.74, 0.036, 0.036],
    })
  }
  for (const xR of [-0.35, 0.35]) {
    addSharedUnitMesh(cradleGroup, box, frameMat, [xR, 0.22, 0], {
      scale: [0.036, 0.036, 0.46],
    })
  }
  tipper.add(cradleGroup)

  // 6. 顶部三色信号灯塔（红 / 黄 / 绿三层叠装，随设备状态点亮对应灯段）
  const towerX = 0.42
  const towerZ = 0.36
  addSharedUnitMesh(tipper, cyl, baseMat, [towerX, 1.35, towerZ], {
    scale: [0.032, 0.14, 0.032],
  })
  const activeTier = eq.state === 'danger' ? 'red' : eq.state === 'warning' ? 'amber' : 'green'
  const tiers: Array<{ id: 'green' | 'amber' | 'red'; y: number; color: number }> = [
    { id: 'green', y: 1.44, color: 0x22c55e },
    { id: 'amber', y: 1.50, color: 0xf59e0b },
    { id: 'red', y: 1.56, color: 0xef4444 },
  ]
  for (const t of tiers) {
    const lit = t.id === activeTier
    const tierMat = sharedStdMat(`tipper-tower:${t.id}:${lit ? 1 : 0}`, {
      color: t.color,
      emissive: lit ? t.color : 0x000000,
      emissiveIntensity: lit ? 0.78 : 0.05,
      roughness: 0.28,
      metalness: 0.1,
    })
    addSharedUnitMesh(tipper, cyl, tierMat, [towerX, t.y, towerZ], {
      scale: [0.068, 0.052, 0.068],
    })
  }
  addSharedUnitMesh(tipper, cyl, baseMat, [towerX, 1.60, towerZ], {
    scale: [0.072, 0.022, 0.072],
  })

  return tipper
}

// =========================================================================
// 5. 独立监控摄像头精模（锥形立杆 + 挑臂横杆 + 云台机身 + 蓝黑微反光镜头 + 可视扇区）
// =========================================================================

export function buildCamera3D(
  eq: EquipmentPoint,
  wx: number,
  wz: number,
  accentColor: number,
  theme: Map3DTheme,
): THREE.Group {
  const cam = new THREE.Group()
  cam.name = `camera-3d-${eq.id}`
  cam.position.set(wx, 0, wz)
  cam.userData = { equipmentId: eq.id, modelKind: 'camera' }

  const dark = theme === 'dark'
  const box = unitBoxGeom()
  const cyl = unitCylGeom(12)

  // 1. Contact AO 圆形底影 + 方形混凝土/钢底座法兰
  const shadowMat = getContactShadowMaterial('circle', theme, dark ? 0.68 : 0.50)
  if (shadowMat) {
    addSharedUnitMesh(cam, unitPlaneXZGeom(), shadowMat, [0, 0.052, 0], { scale: [0.64, 1, 0.64], noPick: true })
  }

  const plinthMat = sharedStdMat(`cam-plinth:${theme}`, {
    color: dark ? 0x263f5e : 0x64748b,
    roughness: 0.74,
    metalness: 0.35,
  })
  const poleMat = sharedStdMat(`cam-pole:${theme}`, {
    color: dark ? 0x94a3b8 : 0xcbd5e1,
    roughness: 0.36,
    metalness: 0.68,
  })
  const bodyMat = sharedStdMat(`cam-body:${theme}`, {
    color: dark ? 0xdbeafe : 0xf8fafc,
    roughness: 0.32,
    metalness: 0.22,
  })
  const lensMat = sharedStdMat(`cam-lens:${theme}`, {
    color: 0x0b223d,
    emissive: 0x1d4ed8,
    emissiveIntensity: dark ? 0.42 : 0.22,
    roughness: 0.1,
    metalness: 0.88,
  })
  const ledMat = sharedStdMat(`cam-led:${accentColor}`, {
    color: accentColor,
    emissive: accentColor,
    emissiveIntensity: 0.75,
    roughness: 0.2,
  })

  addSharedUnitMesh(cam, box, plinthMat, [0, 0.085, 0], {
    scale: [0.28, 0.09, 0.28],
    castShadow: true,
    receiveShadow: true,
  })

  // 2. 独立锥形监控立杆 + 杆身接线盒
  const poleGeom = getSharedGeometry('cam-tapered-pole', () => new THREE.CylinderGeometry(0.038, 0.072, 1.42, 12))
  addSharedUnitMesh(cam, poleGeom, poleMat, [0, 0.82, 0], { castShadow: true })
  addSharedUnitMesh(cam, box, plinthMat, [0.072, 0.50, 0], {
    scale: [0.10, 0.18, 0.14],
    castShadow: true,
  })

  // 3. 挑臂横杆 + 斜拉加强杆
  addSharedUnitMesh(cam, cyl, poleMat, [0.22, 1.48, 0], {
    scale: [0.042, 0.46, 0.042],
    rot: [0, 0, Math.PI / 2],
    castShadow: true,
  })
  addSharedUnitMesh(cam, cyl, poleMat, [0.14, 1.37, 0], {
    scale: [0.026, 0.30, 0.026],
    rot: [0, 0, -0.78],
  })

  // 4. 云台机身（U 型支架 + 枪机机身 + 防雨遮阳罩 + 蓝黑微反光镜头 + 状态指示灯）
  const headX = 0.43
  const headY = 1.39
  addSharedUnitMesh(cam, box, plinthMat, [headX, 1.45, 0], {
    scale: [0.07, 0.09, 0.07],
  })
  const headGroup = new THREE.Group()
  headGroup.position.set(headX, headY, 0)
  // 镜头微微向下俯视监控地面作业面（沿 +X / +Z 方向斜俯）
  headGroup.rotation.y = -0.35
  headGroup.rotation.z = -0.38

  // 枪机主机身 + 遮阳罩
  addSharedUnitMesh(headGroup, box, bodyMat, [0, 0, 0], {
    scale: [0.28, 0.14, 0.15],
    castShadow: true,
  })
  addSharedUnitMesh(headGroup, box, plinthMat, [0.025, 0.078, 0], {
    scale: [0.32, 0.026, 0.165],
  })
  // 镜头外圈与蓝黑微反光镜片
  addSharedUnitMesh(headGroup, cyl, plinthMat, [0.15, 0, 0], {
    scale: [0.105, 0.056, 0.105],
    rot: [0, 0, Math.PI / 2],
  })
  addSharedUnitMesh(headGroup, cyl, lensMat, [0.18, 0, 0], {
    scale: [0.084, 0.022, 0.084],
    rot: [0, 0, Math.PI / 2],
  })
  // 顶部运行状态 LED
  addSharedUnitMesh(headGroup, cyl, ledMat, [-0.04, 0.096, 0], {
    scale: [0.038, 0.026, 0.038],
  })
  cam.add(headGroup)

  // 5. 柔和半透明地面可视扇区示意（低饱和克制质感，带柔和扇弧边线）
  const fovSpread = Math.PI * 0.28
  const fovRadius = 2.15
  const fovGeom = getSharedGeometry('cam-fov-sector', () => {
    const g = new THREE.CircleGeometry(fovRadius, 20, -fovSpread / 2, fovSpread)
    g.rotateX(-Math.PI / 2)
    return g
  })
  const fovColor = eq.state === 'normal' ? (dark ? 0x38bdf8 : 0x0ea5e9) : accentColor
  const fovMat = sharedBasicMat(`cam-fov-mat:${fovColor}:${theme}`, {
    color: fovColor,
    transparent: true,
    opacity: dark ? 0.22 : 0.17,
    side: THREE.DoubleSide,
    depthWrite: false,
  })
  const fovSector = markNoPick(new THREE.Mesh(fovGeom, fovMat))
  fovSector.position.set(headX, 0.072, 0)
  fovSector.rotation.y = -0.35
  fovSector.renderOrder = 2
  cam.add(fovSector)

  // 两条极细视野边界参考线 + 地面扇弧边界线
  const baseYaw = 0.35
  const leftYaw = baseYaw - fovSpread / 2
  const rightYaw = baseYaw + fovSpread / 2
  const rayPts = [
    new THREE.Vector3(headX, headY - 0.02, 0),
    new THREE.Vector3(headX + Math.cos(leftYaw) * fovRadius, 0.075, Math.sin(leftYaw) * fovRadius),
    new THREE.Vector3(headX, headY - 0.02, 0),
    new THREE.Vector3(headX + Math.cos(rightYaw) * fovRadius, 0.075, Math.sin(rightYaw) * fovRadius),
  ]
  const arcSteps = 12
  for (let i = 0; i < arcSteps; i++) {
    const a0 = leftYaw + (fovSpread * i) / arcSteps
    const a1 = leftYaw + (fovSpread * (i + 1)) / arcSteps
    rayPts.push(
      new THREE.Vector3(headX + Math.cos(a0) * fovRadius, 0.076, Math.sin(a0) * fovRadius),
      new THREE.Vector3(headX + Math.cos(a1) * fovRadius, 0.076, Math.sin(a1) * fovRadius),
    )
  }
  const rayGeom = new THREE.BufferGeometry().setFromPoints(rayPts)
  const rayMat = getSharedMaterial(`cam-fov-ray:${fovColor}:${theme}`, () =>
    new THREE.LineBasicMaterial({
      color: fovColor,
      transparent: true,
      opacity: dark ? 0.52 : 0.42,
    }),
  )
  cam.add(markNoPick(new THREE.LineSegments(rayGeom, rayMat)))

  return cam
}

// =========================================================================
// 6. 独立通用工业设备（控制柜/传感终端：底座 + 散热百叶面板 + 状态灯带 + 顶部天线/指示灯）
// =========================================================================

export function buildIndustrialDevice3D(
  eq: EquipmentPoint,
  wx: number,
  wz: number,
  accentColor: number,
  theme: Map3DTheme,
): THREE.Group {
  const dev = new THREE.Group()
  dev.name = `device-3d-${eq.id}`
  dev.position.set(wx, 0, wz)
  dev.userData = { equipmentId: eq.id, modelKind: 'device' }

  const dark = theme === 'dark'
  const box = unitBoxGeom()
  const cyl = unitCylGeom(10)

  // 1. Contact AO 矩形底影 + 重型底座
  const shadowMat = getContactShadowMaterial('rect', theme, dark ? 0.72 : 0.56)
  if (shadowMat) {
    addSharedUnitMesh(dev, unitPlaneXZGeom(), shadowMat, [0, 0.052, 0], { scale: [1.05, 1, 0.84], noPick: true })
  }

  const plinthMat = sharedStdMat(`dev-plinth:${theme}`, {
    color: dark ? 0x1e293b : 0x475569,
    roughness: 0.74,
    metalness: 0.45,
  })
  const shellMat = sharedStdMat(`dev-shell:${theme}`, {
    color: dark ? 0x264366 : 0xe2eaf3,
    roughness: 0.48,
    metalness: 0.32,
  })
  const louverTex = getSharedCabinetLouverTexture(theme)
  const frontMat = sharedStdMat(`dev-front:${theme}:${louverTex ? 1 : 0}`, {
    color: louverTex ? 0xffffff : (dark ? 0x264366 : 0xe2eaf3),
    ...(louverTex ? { map: louverTex } : {}),
    roughness: 0.46,
    metalness: 0.28,
  })
  const stripMat = sharedStdMat(`dev-strip:${accentColor}:${theme}`, {
    color: accentColor,
    emissive: accentColor,
    emissiveIntensity: dark ? 0.68 : 0.32,
    roughness: 0.25,
    metalness: 0.15,
  })
  const antennaMat = sharedStdMat(`dev-antenna:${theme}`, {
    color: dark ? 0xcbd5e1 : 0x334155,
    roughness: 0.32,
    metalness: 0.78,
  })

  // 底座台座
  addSharedUnitMesh(dev, box, plinthMat, [0, 0.095, 0], {
    scale: [0.74, 0.11, 0.52],
    castShadow: true,
    receiveShadow: true,
  })

  // 2. 工业控制柜主体（+Z 正面与 -Z 背面贴散热百叶与柜门程序化纹理）
  const cabW = 0.66
  const cabH = 0.80
  const cabD = 0.44
  const cabY = 0.15 + cabH / 2
  const cabMaterials = [shellMat, shellMat, shellMat, shellMat, frontMat, frontMat]
  const cabMesh = new THREE.Mesh(box, cabMaterials)
  cabMesh.position.set(0, cabY, 0)
  cabMesh.scale.set(cabW, cabH, cabD)
  cabMesh.castShadow = true
  cabMesh.receiveShadow = true
  dev.add(cabMesh)
  addCrispBoxEdges(dev, cabW, cabH, cabD, [0, cabY, 0], accentColor, 0.72)

  // 防雨斜顶帽檐 + 侧面穿线接线盒
  addSharedUnitMesh(dev, box, plinthMat, [0, cabY + cabH / 2 + 0.032, 0.015], {
    scale: [cabW + 0.08, 0.055, cabD + 0.10],
    rot: [0.06, 0, 0],
    castShadow: true,
  })
  addSharedUnitMesh(dev, box, plinthMat, [cabW / 2 + 0.045, cabY - 0.10, 0], {
    scale: [0.09, 0.22, 0.18],
    castShadow: true,
  })

  // 3. 正面高辨识状态灯带（顶额横带）
  addSharedUnitMesh(dev, box, stripMat, [0, cabY + cabH / 2 - 0.045, cabD / 2 + 0.01], {
    scale: [cabW * 0.82, 0.042, 0.02],
  })

  // 4. 顶部遥测天线 + 状态警示球灯
  const roofTopY = cabY + cabH / 2 + 0.06
  addSharedUnitMesh(dev, cyl, antennaMat, [-0.18, roofTopY + 0.18, -0.06], {
    scale: [0.024, 0.36, 0.024],
    castShadow: true,
  })
  addSharedUnitMesh(dev, cyl, plinthMat, [-0.18, roofTopY + 0.02, -0.06], {
    scale: [0.07, 0.045, 0.07],
  })
  const tipGeom = getSharedGeometry('dev-beacon-dome', () => new THREE.SphereGeometry(0.055, 10, 10))
  addSharedUnitMesh(dev, cyl, plinthMat, [0.16, roofTopY + 0.03, 0.04], {
    scale: [0.085, 0.06, 0.085],
  })
  addSharedUnitMesh(dev, tipGeom, stripMat, [0.16, roofTopY + 0.078, 0.04])

  return dev
}
