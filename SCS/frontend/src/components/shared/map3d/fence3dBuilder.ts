import * as THREE from 'three'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'
import type { TrackPoint } from '@/types/personnel'
import { METRE_TO_WORLD_Y, pctToWorld } from './sitePlan3dGeometry'
import type { Map3DTheme } from './sitePlan3dGeometry'
import { getSharedContactShadowTexture, getSharedSpreaderStripeTexture } from './textures3d'

export const TRACK_CURSOR_NAME = 'track-cursor-3d'

function resolveTrackCursorWorldPos(
  track: readonly TrackPoint[],
  trackIndex: number,
): [number, number] | null {
  if (!track.length) return null
  const safeIdx = Number.isFinite(trackIndex)
    ? Math.min(Math.max(0, Math.trunc(trackIndex)), track.length - 1)
    : 0
  const pt = track[safeIdx]
  if (!pt) return null
  return pctToWorld(pt.x, pt.y)
}

function buildTrackCursor3D(wx: number, wz: number): THREE.Group {
  const cursor = new THREE.Group()
  cursor.name = TRACK_CURSOR_NAME
  cursor.position.set(wx, 0, wz)

  const ringGeom = new THREE.RingGeometry(0.2, 0.38, 20)
  ringGeom.rotateX(-Math.PI / 2)
  const ringMat = new THREE.MeshBasicMaterial({
    color: 0xf59e0b,
    transparent: true,
    opacity: 0.9,
    side: THREE.DoubleSide,
    depthWrite: false,
  })
  const ring = new THREE.Mesh(ringGeom, ringMat)
  ring.position.y = 0.11
  cursor.add(ring)

  const stemGeom = new THREE.BufferGeometry().setFromPoints([
    new THREE.Vector3(0, 0.11, 0),
    new THREE.Vector3(0, 0.34, 0),
  ])
  const stemMat = new THREE.LineBasicMaterial({ color: 0xf59e0b, transparent: true, opacity: 0.92 })
  cursor.add(new THREE.Line(stemGeom, stemMat))

  const headGeom = new THREE.SphereGeometry(0.16, 14, 14)
  const headMat = new THREE.MeshStandardMaterial({
    color: 0xf59e0b,
    emissive: 0xd97706,
    emissiveIntensity: 0.55,
    roughness: 0.3,
    metalness: 0.15,
  })
  const head = new THREE.Mesh(headGeom, headMat)
  head.position.y = 0.34
  head.castShadow = true
  cursor.add(head)

  return cursor
}

/** 原地更新 3D 历史轨迹回放游标位置，避免 trackIndex 步进时整组销毁重建动态实体层。 */
export function updateTrackCursor3D(
  dynamicGroup: THREE.Group | null | undefined,
  track: readonly TrackPoint[],
  trackIndex: number,
  showTrack: boolean,
): boolean {
  if (!dynamicGroup) return false
  const cursor = dynamicGroup.getObjectByName(TRACK_CURSOR_NAME)
  if (!cursor) return false
  const pos = showTrack ? resolveTrackCursorWorldPos(track, trackIndex) : null
  if (!pos) {
    if (!cursor.visible) return false
    cursor.visible = false
    return true
  }
  const [wx, wz] = pos
  const moved = !cursor.visible
    || Math.abs(cursor.position.x - wx) > 1e-6
    || Math.abs(cursor.position.z - wz) > 1e-6
  cursor.visible = true
  cursor.position.set(wx, 0, wz)
  return moved
}

/** 生成垂直渐变光幕纹理（底部高亮、向上柔化淡出、顶缘细光带）。 */
export function createLightCurtainTexture(): THREE.CanvasTexture | null {
  if (typeof document === 'undefined') return null
  const canvas = document.createElement('canvas')
  canvas.width = 16
  canvas.height = 128
  const ctx = canvas.getContext('2d')
  if (!ctx) return null
  const grad = ctx.createLinearGradient(0, 128, 0, 0)
  grad.addColorStop(0.0, 'rgba(255,255,255,0.88)')
  grad.addColorStop(0.14, 'rgba(255,255,255,0.52)')
  grad.addColorStop(0.68, 'rgba(255,255,255,0.16)')
  grad.addColorStop(0.94, 'rgba(255,255,255,0.08)')
  grad.addColorStop(1.0, 'rgba(255,255,255,0.55)')
  ctx.fillStyle = grad
  ctx.fillRect(0, 0, 16, 128)
  const tex = new THREE.CanvasTexture(canvas)
  tex.wrapS = THREE.ClampToEdgeWrapping
  tex.wrapT = THREE.ClampToEdgeWrapping
  tex.userData = { shared: true }
  tex.needsUpdate = true
  return tex
}

function fenceColor(fence: FenceRecord, theme: Map3DTheme): { fill: number; edge: number; height: number } {
  const isTrack = fence.id.startsWith('FENCE-TRACK-')
  const isDynamicDanger = fence.kind === '设备区域' && fence.dynamicActive
  if (isDynamicDanger || fence.kind === '危险区域' || fence.tone === 'danger') {
    return {
      fill: 0xef4444,
      edge: theme === 'dark' ? 0xff7875 : 0xdc2626,
      height: isTrack ? 0.36 : 1.55,
    }
  }
  if (fence.kind === '设备区域') {
    return {
      fill: theme === 'dark' ? 0x38bdf8 : 0x3b82f6,
      edge: theme === 'dark' ? 0x7dd3fc : 0x2563eb,
      height: 0.92,
    }
  }
  if (fence.kind === '预警区域' || fence.tone === 'warning' || fence.tone === 'temporary') {
    return {
      fill: 0xf59e0b,
      edge: theme === 'dark' ? 0xfcd34d : 0xd97706,
      height: isTrack ? 0.36 : 1.05,
    }
  }
  return {
    fill: 0x409eff,
    edge: theme === 'dark' ? 0x79bbff : 0x2563eb,
    height: isTrack ? 0.36 : 0.95,
  }
}

function buildCurtainRingGeometry(ring: FencePoint[], baseY: number, height: number): THREE.BufferGeometry | null {
  if (ring.length < 3) return null
  const positions: number[] = []
  const uvs: number[] = []
  const indices: number[] = []

  for (let i = 0; i < ring.length; i++) {
    const a = ring[i]!
    const b = ring[(i + 1) % ring.length]!
    const [ax, az] = pctToWorld(a.x, a.y)
    const [bx, bz] = pctToWorld(b.x, b.y)
    const baseIdx = i * 4
    positions.push(
      ax, baseY, az,
      bx, baseY, bz,
      bx, baseY + height, bz,
      ax, baseY + height, az,
    )
    uvs.push(
      0, 0,
      1, 0,
      1, 1,
      0, 1,
    )
    indices.push(
      baseIdx, baseIdx + 1, baseIdx + 2,
      baseIdx, baseIdx + 2, baseIdx + 3,
    )
  }

  const geom = new THREE.BufferGeometry()
  geom.setAttribute('position', new THREE.Float32BufferAttribute(positions, 3))
  geom.setAttribute('uv', new THREE.Float32BufferAttribute(uvs, 2))
  geom.setIndex(indices)
  geom.computeVertexNormals()
  return geom
}

function buildRimLoop(ring: FencePoint[], y: number, color: number, opacity: number): THREE.LineLoop | null {
  if (ring.length < 3) return null
  const pts = ring.map((p) => {
    const [wx, wz] = pctToWorld(p.x, p.y)
    return new THREE.Vector3(wx, y, wz)
  })
  const geom = new THREE.BufferGeometry().setFromPoints(pts)
  const mat = new THREE.LineBasicMaterial({ color, transparent: opacity < 1, opacity })
  return new THREE.LineLoop(geom, mat)
}

/**
 * 构建所有可见电子围栏的 3D 地面填充（支持镂空孔洞）+ 半透明垂直光幕围墙。
 */
export function buildFences3DGroup(
  fences: FenceRecord[],
  selectedFenceId: string,
  theme: Map3DTheme,
  curtainTexture: THREE.Texture | null,
): THREE.Group {
  const group = new THREE.Group()
  group.name = 'fences-3d'

  for (const fence of fences) {
    if (!fence.polygon || fence.polygon.length < 3) continue
    const selected = fence.id === selectedFenceId
    const style = fenceColor(fence, theme)
    const curtainH = style.height + (selected ? 0.35 : 0)
    const baseY = 0.068

    // 1. 地面多边形填充（保留 holes 镂空）
    const shape = new THREE.Shape()
    const [x0, z0] = pctToWorld(fence.polygon[0]!.x, fence.polygon[0]!.y)
    shape.moveTo(x0, -z0)
    for (let i = 1; i < fence.polygon.length; i++) {
      const [xi, zi] = pctToWorld(fence.polygon[i]!.x, fence.polygon[i]!.y)
      shape.lineTo(xi, -zi)
    }
    shape.closePath()

    if (fence.holes?.length) {
      for (const hole of fence.holes) {
        if (hole.length < 3) continue
        const path = new THREE.Path()
        const [hx0, hz0] = pctToWorld(hole[0]!.x, hole[0]!.y)
        path.moveTo(hx0, -hz0)
        for (let i = 1; i < hole.length; i++) {
          const [hxi, hzi] = pctToWorld(hole[i]!.x, hole[i]!.y)
          path.lineTo(hxi, -hzi)
        }
        path.closePath()
        shape.holes.push(path)
      }
    }

    const floorGeom = new THREE.ShapeGeometry(shape)
    floorGeom.rotateX(-Math.PI / 2)
    const floorMat = new THREE.MeshBasicMaterial({
      color: style.fill,
      transparent: true,
      opacity: selected ? (theme === 'dark' ? 0.32 : 0.24) : (theme === 'dark' ? 0.2 : 0.13),
      depthWrite: false,
      polygonOffset: true,
      polygonOffsetFactor: -2,
    })
    const floorMesh = new THREE.Mesh(floorGeom, floorMat)
    floorMesh.position.y = baseY
    floorMesh.userData = { fenceId: fence.id }
    group.add(floorMesh)

    // 2. 垂直光幕围墙（外环 + 镂空内环）
    const rings: FencePoint[][] = [fence.polygon, ...(fence.holes ?? [])]
    const wallMat = new THREE.MeshBasicMaterial({
      color: style.fill,
      map: curtainTexture,
      transparent: true,
      opacity: selected ? 0.72 : (theme === 'dark' ? 0.58 : 0.48),
      side: THREE.DoubleSide,
      depthWrite: false,
    })

    for (const ring of rings) {
      const wallGeom = buildCurtainRingGeometry(ring, baseY, curtainH)
      if (wallGeom) {
        const wallMesh = new THREE.Mesh(wallGeom, wallMat)
        wallMesh.renderOrder = 2
        group.add(wallMesh)
      }
      const bottomRim = buildRimLoop(ring, baseY + 0.015, style.edge, selected ? 0.98 : 0.8)
      if (bottomRim) group.add(bottomRim)
      const topRim = buildRimLoop(ring, baseY + curtainH, style.edge, selected ? 0.95 : 0.62)
      if (topRim) group.add(topRim)
    }
  }

  return group
}

function stateColorHex(state: string): number {
  if (state === 'danger') return 0xef4444
  if (state === 'warning' || state === 'uncertain') return 0xf59e0b
  if (state === 'offline') return 0x94a3b8
  if (state === 'mitigated') return 0x60a5fa
  return 0x22c55e
}

function addEdges(parent: THREE.Object3D, geometry: THREE.BufferGeometry, color: number, opacity = 0.78) {
  const edges = new THREE.EdgesGeometry(geometry, 24)
  const mat = new THREE.LineBasicMaterial({ color, transparent: opacity < 1, opacity })
  parent.add(new THREE.LineSegments(edges, mat))
}

/** 立体工业货车模型：底盘阴影 + 四轮底盘 + 立体驾驶室/挡风玻璃 + 货箱体块 + 状态高亮边。 */
function buildVehicle3D(
  wx: number,
  wz: number,
  vehH: number,
  state: string,
  accentColor: number,
  theme: Map3DTheme,
  shadowTex: THREE.Texture | null,
): THREE.Group {
  const truck = new THREE.Group()
  truck.position.set(wx, 0, wz)

  const totalH = Math.max(0.62, vehH * METRE_TO_WORLD_Y)
  const wheelR = 0.13
  const chassisY = wheelR + 0.06
  const dark = theme === 'dark'

  // 底盘接触阴影
  if (shadowTex) {
    const shGeom = new THREE.PlaneGeometry(1.95, 0.96)
    shGeom.rotateX(-Math.PI / 2)
    const shMat = new THREE.MeshBasicMaterial({
      map: shadowTex,
      transparent: true,
      opacity: dark ? 0.75 : 0.65,
      depthWrite: false,
    })
    const sh = new THREE.Mesh(shGeom, shMat)
    sh.position.y = 0.056
    truck.add(sh)
  }

  // 底盘大梁
  const chassisMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x1e293b : 0x334155,
    roughness: 0.7,
    metalness: 0.4,
  })
  const chassisGeom = new THREE.BoxGeometry(1.48, 0.11, 0.46)
  const chassis = new THREE.Mesh(chassisGeom, chassisMat)
  chassis.position.set(0, chassisY, 0)
  chassis.castShadow = true
  truck.add(chassis)

  // 四组橡胶车轮
  const wheelGeom = new THREE.CylinderGeometry(wheelR, wheelR, 0.11, 14)
  wheelGeom.rotateX(Math.PI / 2)
  const tireMat = new THREE.MeshStandardMaterial({ color: 0x1e242c, roughness: 0.9, metalness: 0.08 })
  for (const xPos of [-0.46, 0.46]) {
    for (const zPos of [-0.25, 0.25]) {
      const wheel = new THREE.Mesh(wheelGeom, tireMat)
      wheel.position.set(xPos, wheelR + 0.04, zPos)
      wheel.castShadow = true
      truck.add(wheel)
    }
  }

  // 货箱主体（后部 70%）
  const cargoH = Math.max(0.36, totalH - chassisY - 0.04)
  const cargoColor = state === 'danger'
    ? (dark ? 0x7f1d1d : 0xfee2e2)
    : state === 'warning'
      ? (dark ? 0x78350f : 0xfef3c7)
      : (dark ? 0x264b75 : 0xe8f0fa)
  const cargoGeom = new THREE.BoxGeometry(1.04, cargoH, 0.56)
  const cargoMat = new THREE.MeshStandardMaterial({
    color: cargoColor,
    roughness: 0.45,
    metalness: 0.24,
  })
  const cargo = new THREE.Mesh(cargoGeom, cargoMat)
  cargo.position.set(-0.22, chassisY + 0.055 + cargoH / 2, 0)
  cargo.castShadow = true
  cargo.receiveShadow = true
  addEdges(cargo, cargoGeom, accentColor, state === 'normal' ? 0.72 : 0.96)
  truck.add(cargo)

  // 货箱侧面状态色腰带条
  const stripeGeom = new THREE.BoxGeometry(1.055, 0.08, 0.575)
  const stripeMat = new THREE.MeshStandardMaterial({
    color: accentColor,
    roughness: 0.35,
    metalness: 0.15,
    emissive: state === 'danger' ? accentColor : 0x000000,
    emissiveIntensity: state === 'danger' ? 0.35 : 0,
  })
  const stripe = new THREE.Mesh(stripeGeom, stripeMat)
  stripe.position.set(-0.22, chassisY + 0.055 + cargoH * 0.26, 0)
  truck.add(stripe)

  // 驾驶室（前部 28%，略低且前倾立体感）
  const cabH = Math.max(0.34, cargoH * 0.86)
  const cabGeom = new THREE.BoxGeometry(0.42, cabH, 0.52)
  const cabMat = new THREE.MeshStandardMaterial({
    color: accentColor,
    roughness: 0.38,
    metalness: 0.25,
  })
  const cab = new THREE.Mesh(cabGeom, cabMat)
  cab.position.set(0.55, chassisY + 0.055 + cabH / 2, 0)
  cab.castShadow = true
  addEdges(cab, cabGeom, dark ? 0x93c5fd : 0x1e3a5f, 0.65)
  truck.add(cab)

  // 前挡风玻璃与侧窗深色玻璃带
  const glassGeom = new THREE.BoxGeometry(0.24, cabH * 0.44, 0.535)
  const glassMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x0f172a : 0x1e293b,
    roughness: 0.16,
    metalness: 0.65,
  })
  const glass = new THREE.Mesh(glassGeom, glassMat)
  glass.position.set(0.65, chassisY + 0.055 + cabH * 0.66, 0)
  truck.add(glass)

  // 风险态车顶警示灯 + 地面高亮框
  if (state === 'danger' || state === 'warning') {
    const beacon = new THREE.Mesh(
      new THREE.CylinderGeometry(0.06, 0.07, 0.09, 10),
      new THREE.MeshStandardMaterial({
        color: accentColor,
        emissive: accentColor,
        emissiveIntensity: 0.7,
      }),
    )
    beacon.position.set(0.54, chassisY + 0.055 + cabH + 0.05, 0)
    truck.add(beacon)

    const haloPts = [
      new THREE.Vector3(-0.92, 0.08, -0.44),
      new THREE.Vector3(0.92, 0.08, -0.44),
      new THREE.Vector3(0.92, 0.08, 0.44),
      new THREE.Vector3(-0.92, 0.08, 0.44),
    ]
    const haloGeom = new THREE.BufferGeometry().setFromPoints(haloPts)
    const haloMat = new THREE.LineBasicMaterial({ color: accentColor, transparent: true, opacity: 0.9 })
    truck.add(new THREE.LineLoop(haloGeom, haloMat))
  }

  return truck
}

/** 立体翻箱机/其他工业设备模型：机架底座 + 龙门倾翻框 + 液压支臂 + 顶部状态灯。 */
function buildTipper3D(
  wx: number,
  wz: number,
  accentColor: number,
  theme: Map3DTheme,
  shadowTex: THREE.Texture | null,
): THREE.Group {
  const tipper = new THREE.Group()
  tipper.position.set(wx, 0, wz)
  const dark = theme === 'dark'

  if (shadowTex) {
    const shGeom = new THREE.PlaneGeometry(1.55, 1.15)
    shGeom.rotateX(-Math.PI / 2)
    const sh = new THREE.Mesh(
      shGeom,
      new THREE.MeshBasicMaterial({ map: shadowTex, transparent: true, opacity: dark ? 0.72 : 0.6, depthWrite: false }),
    )
    sh.position.y = 0.056
    tipper.add(sh)
  }

  // 重型机架底座
  const baseGeom = new THREE.BoxGeometry(1.16, 0.16, 0.78)
  const baseMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x263f5e : 0x475569,
    roughness: 0.72,
    metalness: 0.36,
  })
  const base = new THREE.Mesh(baseGeom, baseMat)
  base.position.y = 0.12
  base.castShadow = true
  base.receiveShadow = true
  addEdges(base, baseGeom, accentColor, 0.75)
  tipper.add(base)

  // 两侧龙门倾翻立柱 + 顶横梁
  const frameMat = new THREE.MeshStandardMaterial({
    color: accentColor,
    roughness: 0.44,
    metalness: 0.34,
  })
  const colGeom = new THREE.BoxGeometry(0.12, 0.96, 0.14)
  for (const xOff of [-0.46, 0.46]) {
    const col = new THREE.Mesh(colGeom, frameMat)
    col.position.set(xOff, 0.68, 0)
    col.castShadow = true
    addEdges(col, colGeom, dark ? 0xbae6fd : 0x1e293b, 0.55)
    tipper.add(col)
  }
  const topBeamGeom = new THREE.BoxGeometry(1.06, 0.13, 0.18)
  const topBeam = new THREE.Mesh(topBeamGeom, frameMat)
  topBeam.position.set(0, 1.18, 0)
  topBeam.castShadow = true
  addEdges(topBeam, topBeamGeom, dark ? 0xbae6fd : 0x1e293b, 0.6)
  tipper.add(topBeam)

  // 中央倾斜倾翻箱架体块
  const cradleGeom = new THREE.BoxGeometry(0.68, 0.42, 0.46)
  const cradleMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x3b608a : 0xdce6f2,
    roughness: 0.48,
    metalness: 0.25,
  })
  const cradle = new THREE.Mesh(cradleGeom, cradleMat)
  cradle.position.set(0, 0.52, 0)
  cradle.rotation.z = 0.28
  cradle.castShadow = true
  addEdges(cradle, cradleGeom, accentColor, 0.85)
  tipper.add(cradle)

  // 顶部运行指示灯
  const beacon = new THREE.Mesh(
    new THREE.SphereGeometry(0.08, 12, 12),
    new THREE.MeshStandardMaterial({
      color: accentColor,
      emissive: accentColor,
      emissiveIntensity: 0.55,
    }),
  )
  beacon.position.set(0, 1.32, 0)
  tipper.add(beacon)

  return tipper
}

export const CRANE_TROLLEY_TOP_Y = 15 * METRE_TO_WORLD_Y
export const MAX_CRANE_HOOK_WORLD_Y = CRANE_TROLLEY_TOP_Y - 0.32

export function clampCraneHookWorldY(hookM: number): number {
  const safeM = Number.isFinite(hookM) ? hookM : 8.5
  return Math.min(Math.max(0.55, safeM * METRE_TO_WORLD_Y), MAX_CRANE_HOOK_WORLD_Y)
}

/**
 * 按设备类型与自身遥测精确解析吊钩高度/车辆高度映射，避免双门机或多配对共享 fromId/toId 时互相串写覆盖。
 */
export function resolveEquipmentElevationMaps(
  equipment: readonly EquipmentPoint[],
  collisionPairs: readonly MapCollisionPair[],
): { hookHeightMap: Map<string, number>; vehicleHeightMap: Map<string, number> } {
  const eqById = new Map(equipment.map(e => [e.id, e]))
  const hookHeightMap = new Map<string, number>()
  const vehicleHeightMap = new Map<string, number>()

  for (const eq of equipment) {
    if (eq.type === 'crane' && eq.hookHeight !== undefined && Number.isFinite(eq.hookHeight)) {
      hookHeightMap.set(eq.id, eq.hookHeight)
    } else if (eq.type !== 'crane' && eq.vehicleHeight !== undefined && Number.isFinite(eq.vehicleHeight)) {
      vehicleHeightMap.set(eq.id, eq.vehicleHeight)
    }
  }

  // 第一轮：异构配对（单侧门机 <-> 地面设备），严格按角色归属写入，绝不串写至对端
  for (const pair of collisionPairs) {
    const a = eqById.get(pair.fromId)
    const b = eqById.get(pair.toId)
    const aIsCrane = a?.type === 'crane'
    const bIsCrane = b?.type === 'crane'
    if (aIsCrane !== bIsCrane) {
      const craneId = aIsCrane ? pair.fromId : pair.toId
      const groundId = aIsCrane ? pair.toId : pair.fromId
      if (pair.hookHeight !== undefined && Number.isFinite(pair.hookHeight) && !hookHeightMap.has(craneId)) {
        hookHeightMap.set(craneId, pair.hookHeight)
      }
      if (pair.vehicleHeight !== undefined && Number.isFinite(pair.vehicleHeight) && !vehicleHeightMap.has(groundId)) {
        vehicleHeightMap.set(groundId, pair.vehicleHeight)
      }
    }
  }

  // 第二轮：同型配对（双门机同轨或双车）仅做缺失兜底，绝不覆盖任何已明确解析的高度
  for (const pair of collisionPairs) {
    const a = eqById.get(pair.fromId)
    const b = eqById.get(pair.toId)
    if (pair.hookHeight !== undefined && Number.isFinite(pair.hookHeight)) {
      if ((a === undefined || a.type === 'crane') && !hookHeightMap.has(pair.fromId)) {
        hookHeightMap.set(pair.fromId, pair.hookHeight)
      } else if (b?.type === 'crane' && !hookHeightMap.has(pair.toId) && a?.type !== 'crane') {
        hookHeightMap.set(pair.toId, pair.hookHeight)
      }
    }
    if (pair.vehicleHeight !== undefined && Number.isFinite(pair.vehicleHeight)) {
      if ((a === undefined || a.type !== 'crane') && !vehicleHeightMap.has(pair.fromId)) {
        vehicleHeightMap.set(pair.fromId, pair.vehicleHeight)
      } else if (b !== undefined && b.type !== 'crane' && !vehicleHeightMap.has(pair.toId) && a?.type === 'crane') {
        vehicleHeightMap.set(pair.toId, pair.vehicleHeight)
      }
    }
  }

  return { hookHeightMap, vehicleHeightMap }
}

/** 龙门吊立体吊具组件：上部卷扬小车 + 双组钢丝绳 + 滑轮组 + 警示条纹吊具横梁 + 地面投影圈。 */
function buildCraneSpreader3D(
  wx: number,
  wz: number,
  hookM: number,
  accentColor: number,
  theme: Map3DTheme,
  spreaderTex: THREE.Texture | null,
): THREE.Group {
  const crane = new THREE.Group()
  const topY = CRANE_TROLLEY_TOP_Y
  const hookY = clampCraneHookWorldY(hookM)
  const dark = theme === 'dark'

  // 上部小车与双滑轮座
  const carriageGeom = new THREE.BoxGeometry(0.68, 0.22, 0.62)
  const carriageMat = new THREE.MeshStandardMaterial({
    color: dark ? 0xfef3c7 : 0xfff7ed,
    roughness: 0.42,
    metalness: 0.3,
  })
  const carriage = new THREE.Mesh(carriageGeom, carriageMat)
  carriage.position.set(wx, topY + 0.08, wz)
  carriage.castShadow = true
  addEdges(carriage, carriageGeom, 0xd97706, 0.85)
  crane.add(carriage)

  // 双组（四根）钢丝绳：由上部卷扬小车垂降至下方滑轮组
  const pulleyY = hookY + 0.24
  const ropeMat = new THREE.LineBasicMaterial({
    color: dark ? 0xe2e8f0 : 0x475569,
    transparent: true,
    opacity: 0.92,
  })
  for (const xOff of [-0.22, 0.22]) {
    for (const zOff of [-0.14, 0.14]) {
      const ropeGeom = new THREE.BufferGeometry().setFromPoints([
        new THREE.Vector3(wx + xOff, topY - 0.02, wz + zOff),
        new THREE.Vector3(wx + xOff * 0.85, pulleyY, wz + zOff * 0.72),
      ])
      crane.add(new THREE.Line(ropeGeom, ropeMat))
    }
  }

  // 下滑轮组（双轮滑车壳体 + 滑轮滚筒）
  const pulleyHousingMat = new THREE.MeshStandardMaterial({
    color: 0xd97706,
    roughness: 0.4,
    metalness: 0.4,
  })
  const sheaveMat = new THREE.MeshStandardMaterial({
    color: 0x334155,
    roughness: 0.45,
    metalness: 0.6,
  })
  const sheaveGeom = new THREE.CylinderGeometry(0.08, 0.08, 0.12, 12)
  sheaveGeom.rotateX(Math.PI / 2)
  for (const xOff of [-0.19, 0.19]) {
    const sheave = new THREE.Mesh(sheaveGeom, sheaveMat)
    sheave.position.set(wx + xOff, pulleyY, wz)
    crane.add(sheave)
    const housing = new THREE.Mesh(new THREE.BoxGeometry(0.14, 0.18, 0.24), pulleyHousingMat)
    housing.position.set(wx + xOff, pulleyY - 0.06, wz)
    crane.add(housing)
  }

  // 立体吊具横梁（spreader）+ 两端旋锁端梁
  const beamGeom = new THREE.BoxGeometry(1.36, 0.16, 0.46)
  const beamMat = new THREE.MeshStandardMaterial({
    color: spreaderTex ? 0xffffff : 0xf59e0b,
    ...(spreaderTex ? { map: spreaderTex } : {}),
    roughness: 0.42,
    metalness: 0.22,
  })
  const beam = new THREE.Mesh(beamGeom, beamMat)
  beam.position.set(wx, hookY, wz)
  beam.castShadow = true
  addEdges(beam, beamGeom, dark ? 0xfef3c7 : 0x78350f, 0.88)
  crane.add(beam)

  const lockGeom = new THREE.BoxGeometry(0.18, 0.22, 0.52)
  const lockMat = new THREE.MeshStandardMaterial({
    color: dark ? 0xf59e0b : 0xb45309,
    roughness: 0.48,
    metalness: 0.35,
  })
  for (const xOff of [-0.66, 0.66]) {
    const lock = new THREE.Mesh(lockGeom, lockMat)
    lock.position.set(wx + xOff, hookY - 0.02, wz)
    lock.castShadow = true
    crane.add(lock)
  }

  // 吊具地面垂直投影双圈 + 柔和垂准虚线
  const outerSpot = new THREE.RingGeometry(0.36, 0.5, 24)
  outerSpot.rotateX(-Math.PI / 2)
  const spotMesh = new THREE.Mesh(
    outerSpot,
    new THREE.MeshBasicMaterial({ color: accentColor, transparent: true, opacity: 0.65, side: THREE.DoubleSide, depthWrite: false }),
  )
  spotMesh.position.set(wx, 0.088, wz)
  crane.add(spotMesh)

  const plumbGeom = new THREE.BufferGeometry().setFromPoints([
    new THREE.Vector3(wx, 0.09, wz),
    new THREE.Vector3(wx, hookY - 0.08, wz),
  ])
  const plumbMat = new THREE.LineDashedMaterial({
    color: accentColor,
    dashSize: 0.18,
    gapSize: 0.14,
    transparent: true,
    opacity: 0.68,
  })
  const plumb = new THREE.Line(plumbGeom, plumbMat)
  plumb.computeLineDistances()
  crane.add(plumb)

  return crane
}

/**
 * 2.5D 高低差净空标尺柱：直观对比龙门吊吊具高度与下方过车车顶高度。
 * 包含：地面投影圈 + 标尺立柱 + 车顶高度刻线与水平参考虚线 + 吊具高度刻线 + 净空高亮半透明柱体。
 */
function buildElevationClearanceGauge3D(params: {
  craneX: number
  craneZ: number
  vehX: number
  vehZ: number
  hookM: number
  vehH: number
  clearanceM?: number | undefined
  isRisk: boolean
  theme: Map3DTheme
}): THREE.Group {
  const gauge = new THREE.Group()
  const { craneX, craneZ, vehX, vehZ, hookM, vehH, isRisk, theme } = params
  const hookY = clampCraneHookWorldY(hookM)
  const vehY = Math.max(0.45, (Number.isFinite(vehH) ? vehH : 3.6) * METRE_TO_WORLD_Y)
  const dark = theme === 'dark'

  const clearColor = isRisk
    ? 0xef4444
    : (dark ? 0x38bdf8 : 0x0ea5e9)
  const vehTickColor = isRisk ? 0xf59e0b : (dark ? 0x93c5fd : 0x2563eb)
  const hookTickColor = isRisk ? 0xef4444 : 0xf59e0b

  // 标尺柱错位在吊具侧边 0.62 单位处（朝向车辆方向），既贴近吊具又不被横梁遮挡
  const dirX = vehX - craneX
  const dirZ = vehZ - craneZ
  const dirLen = Math.hypot(dirX, dirZ) || 1
  const gx = craneX + (dirX / dirLen) * 0.68
  const gz = craneZ + (dirZ / dirLen) * 0.68

  // 1. 地面基准投影圈
  const baseRingGeom = new THREE.RingGeometry(0.18, 0.32, 20)
  baseRingGeom.rotateX(-Math.PI / 2)
  const baseRing = new THREE.Mesh(
    baseRingGeom,
    new THREE.MeshBasicMaterial({ color: clearColor, transparent: true, opacity: 0.72, side: THREE.DoubleSide, depthWrite: false }),
  )
  baseRing.position.set(gx, 0.09, gz)
  gauge.add(baseRing)

  // 2. 垂直高度标尺主杆 + 每 2m 刻度横杠
  const poleGeom = new THREE.BufferGeometry().setFromPoints([
    new THREE.Vector3(gx, 0.09, gz),
    new THREE.Vector3(gx, Math.max(hookY, vehY) + 0.12, gz),
  ])
  const poleMat = new THREE.LineBasicMaterial({
    color: dark ? 0xbae6fd : 0x334155,
    transparent: true,
    opacity: 0.85,
  })
  gauge.add(new THREE.Line(poleGeom, poleMat))

  const tickMat = new THREE.LineBasicMaterial({
    color: dark ? 0x7dd3fc : 0x64748b,
    transparent: true,
    opacity: 0.65,
  })
  const maxM = Math.floor(Math.max(hookM, vehH))
  for (let m = 2; m <= maxM; m += 2) {
    const ty = m * METRE_TO_WORLD_Y
    const tickGeom = new THREE.BufferGeometry().setFromPoints([
      new THREE.Vector3(gx - 0.14, ty, gz),
      new THREE.Vector3(gx + 0.14, ty, gz),
    ])
    gauge.add(new THREE.Line(tickGeom, tickMat))
  }

  // 3. 车顶高度刻线环 + 水平高度参照虚线（由车顶直连至标尺杆，立体高低差一目了然）
  const vehRingGeom = new THREE.RingGeometry(0.16, 0.3, 20)
  vehRingGeom.rotateX(-Math.PI / 2)
  const vehRing = new THREE.Mesh(
    vehRingGeom,
    new THREE.MeshBasicMaterial({ color: vehTickColor, transparent: true, opacity: 0.96, side: THREE.DoubleSide, depthWrite: false }),
  )
  vehRing.position.set(gx, vehY, gz)
  gauge.add(vehRing)

  const vehRefGeom = new THREE.BufferGeometry().setFromPoints([
    new THREE.Vector3(vehX, vehY, vehZ),
    new THREE.Vector3(gx, vehY, gz),
  ])
  const vehRefMat = new THREE.LineDashedMaterial({
    color: vehTickColor,
    dashSize: 0.32,
    gapSize: 0.16,
    transparent: true,
    opacity: 0.92,
  })
  const vehRefLine = new THREE.Line(vehRefGeom, vehRefMat)
  vehRefLine.computeLineDistances()
  gauge.add(vehRefLine)

  // 4. 吊具高度刻线环 + 吊具到标尺短水平连接线
  const hookRingGeom = new THREE.RingGeometry(0.16, 0.32, 20)
  hookRingGeom.rotateX(-Math.PI / 2)
  const hookRing = new THREE.Mesh(
    hookRingGeom,
    new THREE.MeshBasicMaterial({ color: hookTickColor, transparent: true, opacity: 0.98, side: THREE.DoubleSide, depthWrite: false }),
  )
  hookRing.position.set(gx, hookY, gz)
  gauge.add(hookRing)

  const hookConnGeom = new THREE.BufferGeometry().setFromPoints([
    new THREE.Vector3(craneX, hookY, craneZ),
    new THREE.Vector3(gx, hookY, gz),
  ])
  gauge.add(new THREE.Line(hookConnGeom, new THREE.LineBasicMaterial({ color: hookTickColor, transparent: true, opacity: 0.95 })))

  // 5. 净空高亮半透明柱体（车顶高度 <-> 吊具高度）+ 轮廓边框线
  const lowY = Math.min(vehY, hookY)
  const highY = Math.max(vehY, hookY)
  const gapH = Math.max(0.18, highY - lowY)
  const colGeom = new THREE.CylinderGeometry(0.18, 0.18, gapH, 18, 1, false)
  const colMat = new THREE.MeshBasicMaterial({
    color: clearColor,
    transparent: true,
    opacity: isRisk ? 0.56 : (dark ? 0.44 : 0.36),
    depthWrite: false,
  })
  const colMesh = new THREE.Mesh(colGeom, colMat)
  colMesh.position.set(gx, lowY + gapH / 2, gz)
  colMesh.renderOrder = 3
  addEdges(colMesh, colGeom, clearColor, 0.85)
  gauge.add(colMesh)

  return gauge
}

/**
 * 构建 3D 动态业务层：人员定位光柱、3D 工业货车/翻箱机/龙门吊吊具与高低差净空标尺柱、防碰撞连线、历史轨迹线。
 */
export function buildDynamicEntities3DGroup(options: {
  people: PersonnelPoint[]
  showPeople: boolean
  equipment: EquipmentPoint[]
  showEquipment: boolean
  collisionPairs: MapCollisionPair[]
  showCollision: boolean
  track: TrackPoint[]
  trackIndex: number
  showTrack: boolean
  theme: Map3DTheme
}): THREE.Group {
  const group = new THREE.Group()
  group.name = 'dynamic-3d'

  const hasGroundEquip = options.showEquipment && options.equipment.some(e => e.type !== 'crane')
  const hasCraneEquip = options.showEquipment && options.equipment.some(e => e.type === 'crane')
  const shadowTex = hasGroundEquip ? getSharedContactShadowTexture('rect', options.theme) : null
  const spreaderTex = hasCraneEquip ? getSharedSpreaderStripeTexture() : null

  // 1. 人员定位地面锚环 + 细立柱（悬浮 HTML 头像的精准地面锚点）
  if (options.showPeople) {
    const ringGeom = new THREE.RingGeometry(0.18, 0.34, 20)
    ringGeom.rotateX(-Math.PI / 2)
    for (const p of options.people) {
      const [wx, wz] = pctToWorld(p.x, p.y)
      const color = stateColorHex(p.state)
      const ringMat = new THREE.MeshBasicMaterial({
        color,
        transparent: true,
        opacity: p.state === 'danger' ? 0.88 : 0.65,
        side: THREE.DoubleSide,
        depthWrite: false,
      })
      const ring = new THREE.Mesh(ringGeom, ringMat)
      ring.position.set(wx, 0.09, wz)
      group.add(ring)

      const stemGeom = new THREE.BufferGeometry().setFromPoints([
        new THREE.Vector3(wx, 0.09, wz),
        new THREE.Vector3(wx, 0.62, wz),
      ])
      const stemMat = new THREE.LineBasicMaterial({ color, transparent: true, opacity: 0.72 })
      group.add(new THREE.Line(stemGeom, stemMat))
    }
  }

  // 从设备与碰撞对按角色隔离提取龙门吊实时吊钩高度与车辆高度（防多配对/双门机串写）
  const { hookHeightMap, vehicleHeightMap } = resolveEquipmentElevationMaps(
    options.equipment,
    options.collisionPairs,
  )

  // 2. 设备 3D 工业精模（立体货车 / 立体翻箱机 / 龙门吊双钢丝绳滑轮与吊具横梁）
  if (options.showEquipment) {
    for (const eq of options.equipment) {
      const [wx, wz] = pctToWorld(eq.x, eq.y)
      const color = eq.state === 'normal' ? (options.theme === 'dark' ? 0x38bdf8 : 0x2563eb) : stateColorHex(eq.state)
      if (eq.type === 'vehicle') {
        const vehH = vehicleHeightMap.get(eq.id) ?? 3.6
        group.add(buildVehicle3D(wx, wz, vehH, eq.state, color, options.theme, shadowTex))
      } else if (eq.type === 'crane') {
        const hookM = hookHeightMap.get(eq.id) ?? 8.5
        group.add(buildCraneSpreader3D(wx, wz, hookM, color, options.theme, spreaderTex))
      } else {
        group.add(buildTipper3D(wx, wz, color, options.theme, shadowTex))
      }
    }
  }

  // 3. 防碰撞 3D 距离弧线 + 2.5D 高低差净空标尺柱
  if (options.showEquipment && options.showCollision && options.collisionPairs.length) {
    const eqMap = new Map(options.equipment.map(e => [e.id, e]))
    for (const pair of options.collisionPairs) {
      const a = eqMap.get(pair.fromId)
      const b = eqMap.get(pair.toId)
      if (!a || !b) continue
      const [ax, az] = pctToWorld(a.x, a.y)
      const [bx, bz] = pctToWorld(b.x, b.y)
      const ay = a.type === 'crane'
        ? clampCraneHookWorldY(hookHeightMap.get(a.id) ?? pair.hookHeight ?? 8.5)
        : Math.max(0.45, (vehicleHeightMap.get(a.id) ?? pair.vehicleHeight ?? 3.6) * METRE_TO_WORLD_Y)
      const by = b.type === 'crane'
        ? clampCraneHookWorldY(hookHeightMap.get(b.id) ?? pair.hookHeight ?? 8.5)
        : Math.max(0.45, (vehicleHeightMap.get(b.id) ?? pair.vehicleHeight ?? 3.6) * METRE_TO_WORLD_Y)
      const midY = Math.max(ay, by) + 0.62
      const curve = new THREE.QuadraticBezierCurve3(
        new THREE.Vector3(ax, ay, az),
        new THREE.Vector3((ax + bx) / 2, midY, (az + bz) / 2),
        new THREE.Vector3(bx, by, bz),
      )
      const pts = curve.getPoints(20)
      const geom = new THREE.BufferGeometry().setFromPoints(pts)
      const mat = new THREE.LineBasicMaterial({
        color: stateColorHex(pair.state),
        transparent: true,
        opacity: pair.state === 'danger' ? 0.96 : pair.state === 'normal' ? 0.52 : 0.88,
      })
      group.add(new THREE.Line(geom, mat))

      // 存在显式高度净空或属于龙门吊-车辆防碰撞对时，绘制 2.5D 垂直高度差标尺柱
      const crane = a.type === 'crane' ? a : b.type === 'crane' ? b : undefined
      const other = crane === a ? b : a
      const hasHeightData = pair.hookHeight !== undefined || pair.verticalClearance !== undefined
      if (!pair.radarDown && (hasHeightData || (crane && other.type === 'vehicle'))) {
        const targetCrane = crane ?? a
        const targetVeh = crane ? other : b
        const [cx, cz] = pctToWorld(targetCrane.x, targetCrane.y)
        const [vx, vz] = pctToWorld(targetVeh.x, targetVeh.y)
        const hookM = hookHeightMap.get(targetCrane.id) ?? pair.hookHeight ?? 8.5
        const vehH = vehicleHeightMap.get(targetVeh.id) ?? pair.vehicleHeight ?? 3.6
        const clearanceM = pair.verticalClearance ?? Math.max(0, hookM - vehH)
        const isRisk = pair.state === 'danger'
          || pair.state === 'warning'
          || (pair.mitigationCode !== 'HEIGHT_CLEAR' && clearanceM <= 1.5)
        group.add(buildElevationClearanceGauge3D({
          craneX: cx,
          craneZ: cz,
          vehX: vx,
          vehZ: vz,
          hookM,
          vehH,
          clearanceM,
          isRisk,
          theme: options.theme,
        }))
      }
    }
  }

  // 4. 人员历史轨迹回放 3D 光带 + 当前回放帧 3D 游标
  if (options.showTrack && options.track.length > 0) {
    if (options.track.length > 1) {
      const pts = options.track.map((pt) => {
        const [wx, wz] = pctToWorld(pt.x, pt.y)
        return new THREE.Vector3(wx, 0.22, wz)
      })
      const geom = new THREE.BufferGeometry().setFromPoints(pts)
      const mat = new THREE.LineBasicMaterial({ color: 0x3b82f6, transparent: true, opacity: 0.88 })
      group.add(new THREE.Line(geom, mat))
    }
    const cursorPos = resolveTrackCursorWorldPos(options.track, options.trackIndex)
    if (cursorPos) {
      group.add(buildTrackCursor3D(cursorPos[0], cursorPos[1]))
    }
  }

  return group
}
