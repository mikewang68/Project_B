import * as THREE from 'three'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'
import type { TrackPoint } from '@/types/personnel'
import { METRE_TO_WORLD_Y, pctToWorld } from './sitePlan3dGeometry'
import type { Map3DTheme } from './sitePlan3dGeometry'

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

/**
 * 构建 3D 动态业务层：人员定位光柱、3D 车辆/吊钩高度标尺、防碰撞连线、历史轨迹线。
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

  // 从碰撞对提取龙门吊实时吊钩高度与车辆高度
  const hookHeightMap = new Map<string, number>()
  const vehicleHeightMap = new Map<string, number>()
  for (const pair of options.collisionPairs) {
    if (pair.hookHeight !== undefined) {
      hookHeightMap.set(pair.fromId, pair.hookHeight)
      hookHeightMap.set(pair.toId, pair.hookHeight)
    }
    if (pair.vehicleHeight !== undefined) {
      vehicleHeightMap.set(pair.fromId, pair.vehicleHeight)
      vehicleHeightMap.set(pair.toId, pair.vehicleHeight)
    }
  }

  // 2. 设备 3D 实体轮廓 + 门吊实时吊钩高度标尺
  if (options.showEquipment) {
    for (const eq of options.equipment) {
      const [wx, wz] = pctToWorld(eq.x, eq.y)
      const color = eq.state === 'normal' ? (options.theme === 'dark' ? 0x38bdf8 : 0x2563eb) : stateColorHex(eq.state)
      if (eq.type === 'vehicle') {
        const vehH = vehicleHeightMap.get(eq.id) ?? 3.4
        const bodyH = Math.max(0.45, vehH * METRE_TO_WORLD_Y)
        const truckGeom = new THREE.BoxGeometry(0.98, bodyH, 0.44)
        const truckMat = new THREE.MeshStandardMaterial({ color, roughness: 0.45, metalness: 0.2 })
        const truck = new THREE.Mesh(truckGeom, truckMat)
        truck.position.set(wx, bodyH / 2 + 0.06, wz)
        truck.castShadow = true
        group.add(truck)
      } else if (eq.type === 'crane') {
        const topY = 15 * METRE_TO_WORLD_Y
        const hookM = hookHeightMap.get(eq.id) ?? 8.5
        const hookY = Math.max(0.28, hookM * METRE_TO_WORLD_Y)
        const cableGeom = new THREE.BufferGeometry().setFromPoints([
          new THREE.Vector3(wx, topY, wz),
          new THREE.Vector3(wx, hookY, wz),
        ])
        const cableMat = new THREE.LineBasicMaterial({ color: 0xf59e0b, transparent: true, opacity: 0.92 })
        group.add(new THREE.Line(cableGeom, cableMat))

        const hookGeom = new THREE.SphereGeometry(0.22, 12, 12)
        const hookMat = new THREE.MeshStandardMaterial({ color: 0xf59e0b, emissive: 0xd97706, emissiveIntensity: 0.35 })
        const hook = new THREE.Mesh(hookGeom, hookMat)
        hook.position.set(wx, hookY, wz)
        group.add(hook)

        // 地面投影点
        const spotGeom = new THREE.RingGeometry(0.24, 0.42, 20)
        spotGeom.rotateX(-Math.PI / 2)
        const spotMat = new THREE.MeshBasicMaterial({ color, transparent: true, opacity: 0.55, side: THREE.DoubleSide })
        const spot = new THREE.Mesh(spotGeom, spotMat)
        spot.position.set(wx, 0.09, wz)
        group.add(spot)
      } else {
        const padGeom = new THREE.CylinderGeometry(0.32, 0.38, 0.24, 16)
        const padMat = new THREE.MeshStandardMaterial({ color, roughness: 0.5, metalness: 0.2 })
        const pad = new THREE.Mesh(padGeom, padMat)
        pad.position.set(wx, 0.18, wz)
        group.add(pad)
      }
    }
  }

  // 3. 防碰撞 3D 距离弧线
  if (options.showEquipment && options.showCollision && options.collisionPairs.length) {
    const eqMap = new Map(options.equipment.map(e => [e.id, e]))
    for (const pair of options.collisionPairs) {
      const a = eqMap.get(pair.fromId)
      const b = eqMap.get(pair.toId)
      if (!a || !b) continue
      const [ax, az] = pctToWorld(a.x, a.y)
      const [bx, bz] = pctToWorld(b.x, b.y)
      const ay = a.type === 'crane' ? (pair.hookHeight ?? 8.5) * METRE_TO_WORLD_Y : 0.78
      const by = b.type === 'crane' ? (pair.hookHeight ?? 8.5) * METRE_TO_WORLD_Y : 0.78
      const midY = Math.max(ay, by) + 0.65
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
        opacity: pair.state === 'danger' ? 0.96 : pair.state === 'normal' ? 0.45 : 0.85,
      })
      group.add(new THREE.Line(geom, mat))
    }
  }

  // 4. 人员历史轨迹回放 3D 光带
  if (options.showTrack && options.track.length > 1) {
    const pts = options.track.map((pt) => {
      const [wx, wz] = pctToWorld(pt.x, pt.y)
      return new THREE.Vector3(wx, 0.22, wz)
    })
    const geom = new THREE.BufferGeometry().setFromPoints(pts)
    const mat = new THREE.LineBasicMaterial({ color: 0x3b82f6, transparent: true, opacity: 0.88 })
    group.add(new THREE.Line(geom, mat))
  }

  return group
}
