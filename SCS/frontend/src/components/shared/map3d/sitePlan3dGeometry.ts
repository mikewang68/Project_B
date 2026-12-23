import * as THREE from 'three'
import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'

export type Map3DTheme = 'light' | 'dark'

/** 世界坐标原点取站场中心，+X 向东、+Y 向上、+Z 向南（与 CAD 上北下南一致）。 */
export const WORLD_CENTER_X = 50
export const WORLD_CENTER_Z = sitePlan.viewHeight / 2

/** 视觉高度缩放（1 米 -> 世界单位）：适度抬升以呈现高德白模的清晰楼高层次。 */
export const METRE_TO_WORLD_Y = 0.22

export function planToWorld(x: number, y: number): [number, number] {
  return [x - WORLD_CENTER_X, y - WORLD_CENTER_Z]
}

export function pctToWorld(pctX: number, pctY: number): [number, number] {
  const planY = (pctY * sitePlan.viewHeight) / 100
  return [pctX - WORLD_CENTER_X, planY - WORLD_CENTER_Z]
}

export interface SiteThemePalette {
  background: number
  fogNear: number
  fogFar: number
  outerGround: number
  shell: number
  shellBorder: number
  greenbelt: number
  road: number
  roadStripe: number
  curb: number
  ballast: number
  rail: number
  runway: number
  buildingDefault: number
  buildingOffice: number
  buildingUtility: number
  buildingWater: number
  buildingEdge: number
  buildingEdgeOpacity: number
  plannedFill: number
  plannedEdge: number
  warehouseWall: number
  warehouseRidge: number
  siloBody: number
  siloTop: number
  siloWalkway: number
  roomWall: number
  roomRail: number
  gantrySteel: number
  gantryTrolley: number
  weighbridge: number
  yardFill: number
  hemiSky: number
  hemiGround: number
  hemiIntensity: number
  sunColor: number
  sunIntensity: number
  rimColor: number
  rimIntensity: number
}

export const SITE_PALETTES: Record<Map3DTheme, SiteThemePalette> = {
  light: {
    background: 0xe8eef6,
    fogNear: 95,
    fogFar: 230,
    outerGround: 0xeaf0f6,
    shell: 0xf6f9fc,
    shellBorder: 0xc2cedd,
    greenbelt: 0xd9ebd4,
    road: 0xcad4e2,
    roadStripe: 0xf8fafc,
    curb: 0xb2bfcf,
    ballast: 0xdde3ec,
    rail: 0x627388,
    runway: 0x8d9db0,
    buildingDefault: 0xf4f7fc,
    buildingOffice: 0xf8fbff,
    buildingUtility: 0xf6ede7,
    buildingWater: 0xe3eef8,
    buildingEdge: 0xa9b8cc,
    buildingEdgeOpacity: 0.78,
    plannedFill: 0xe5ebf2,
    plannedEdge: 0xa4b2c4,
    warehouseWall: 0xf0f5fb,
    warehouseRidge: 0xd7e2ef,
    siloBody: 0xf0f5fb,
    siloTop: 0xfafcff,
    siloWalkway: 0xb4c4d8,
    roomWall: 0xf5e9df,
    roomRail: 0xd8a880,
    gantrySteel: 0xe57e25,
    gantryTrolley: 0xfff5e8,
    weighbridge: 0xefc296,
    yardFill: 0xe7edf5,
    hemiSky: 0xffffff,
    hemiGround: 0xa6b9d2,
    hemiIntensity: 1.12,
    sunColor: 0xfffdf8,
    sunIntensity: 1.32,
    rimColor: 0xcfe2fa,
    rimIntensity: 0.32,
  },
  dark: {
    background: 0x071222,
    fogNear: 95,
    fogFar: 235,
    outerGround: 0x091629,
    shell: 0x0d1f36,
    shellBorder: 0x26466b,
    greenbelt: 0x0f2d34,
    road: 0x162d49,
    roadStripe: 0x3b638f,
    curb: 0x254468,
    ballast: 0x11253d,
    rail: 0x6c8cb0,
    runway: 0x456b96,
    buildingDefault: 0x1d3759,
    buildingOffice: 0x24436b,
    buildingUtility: 0x3a3245,
    buildingWater: 0x15395b,
    buildingEdge: 0x5caeff,
    buildingEdgeOpacity: 0.5,
    plannedFill: 0x10253f,
    plannedEdge: 0x355c87,
    warehouseWall: 0x1f3c61,
    warehouseRidge: 0x2e5482,
    siloBody: 0x274973,
    siloTop: 0x366294,
    siloWalkway: 0x5a8ac0,
    roomWall: 0x3f3742,
    roomRail: 0x996b45,
    gantrySteel: 0xf59e0b,
    gantryTrolley: 0xfef3c7,
    weighbridge: 0x8a5b32,
    yardFill: 0x122844,
    hemiSky: 0x8cc2ff,
    hemiGround: 0x0a192e,
    hemiIntensity: 1.05,
    sunColor: 0xdbeeff,
    sunIntensity: 1.18,
    rimColor: 0x38bdf8,
    rimIntensity: 0.45,
  },
}

function shapeFromPlanPolygon(polygon: PlanPoint[]): THREE.Shape | null {
  if (polygon.length < 3) return null
  const shape = new THREE.Shape()
  const [x0, z0] = planToWorld(polygon[0]![0], polygon[0]![1])
  shape.moveTo(x0, -z0)
  for (let i = 1; i < polygon.length; i++) {
    const [xi, zi] = planToWorld(polygon[i]![0], polygon[i]![1])
    shape.lineTo(xi, -zi)
  }
  shape.closePath()
  return shape
}

function addCrispEdges(parent: THREE.Object3D, geometry: THREE.BufferGeometry, color: number, opacity: number) {
  const edges = new THREE.EdgesGeometry(geometry, 24)
  const mat = new THREE.LineBasicMaterial({ color, transparent: opacity < 1, opacity })
  const line = new THREE.LineSegments(edges, mat)
  parent.add(line)
}

function buildingHeightMetres(category: string, planned: boolean): number {
  if (planned || category === 'yard' || category === 'parking') return 0
  switch (category) {
    case 'office': return 16
    case 'dorm': return 14
    case 'warehouse': return 10.5
    case 'industrial_shed': return 9.5
    case 'industrial': return 7.5
    case 'utility': return 7
    case 'gate': return 6.2
    case 'service': return 6
    case 'water': return 5.2
    default: return 6
  }
}

function buildingFillColor(category: string, palette: SiteThemePalette): number {
  if (category === 'office' || category === 'dorm') return palette.buildingOffice
  if (category === 'utility') return palette.buildingUtility
  if (category === 'water') return palette.buildingWater
  return palette.buildingDefault
}

function buildExtrudedPolygon(
  polygon: PlanPoint[],
  height: number,
  fillColor: number,
  palette: SiteThemePalette,
  options?: { bevel?: boolean; parapet?: boolean },
): THREE.Group | null {
  const shape = shapeFromPlanPolygon(polygon)
  if (!shape) return null
  const group = new THREE.Group()
  const geom = new THREE.ExtrudeGeometry(shape, {
    depth: height,
    bevelEnabled: options?.bevel ?? false,
    bevelThickness: 0.04,
    bevelSize: 0.03,
    bevelSegments: 1,
  })
  geom.rotateX(-Math.PI / 2)
  const mat = new THREE.MeshStandardMaterial({
    color: fillColor,
    roughness: 0.88,
    metalness: 0.04,
  })
  const mesh = new THREE.Mesh(geom, mat)
  mesh.castShadow = true
  mesh.receiveShadow = true
  group.add(mesh)
  addCrispEdges(mesh, geom, palette.buildingEdge, palette.buildingEdgeOpacity)

  if (options?.parapet && height >= 2.2) {
    // 顶部微凸女儿墙/采光顶体块，让高楼屋顶更有建筑层次
    const box = new THREE.Box3().setFromObject(mesh)
    const size = new THREE.Vector3()
    const center = new THREE.Vector3()
    box.getSize(size)
    box.getCenter(center)
    if (size.x > 1.4 && size.z > 0.9) {
      const capW = Math.min(size.x * 0.42, 1.8)
      const capD = Math.min(size.z * 0.45, 0.72)
      const capH = 0.28
      const capGeom = new THREE.BoxGeometry(capW, capH, capD)
      const capMesh = new THREE.Mesh(capGeom, mat)
      capMesh.position.set(center.x, height + capH / 2, center.z)
      capMesh.castShadow = true
      capMesh.receiveShadow = true
      addCrispEdges(capMesh, capGeom, palette.buildingEdge, palette.buildingEdgeOpacity * 0.85)
      group.add(capMesh)
    }
  }
  return group
}

function buildFlatPolygon(
  polygon: PlanPoint[],
  y: number,
  color: number,
  opacity = 1,
  borderColor?: number,
): THREE.Group | null {
  const shape = shapeFromPlanPolygon(polygon)
  if (!shape) return null
  const group = new THREE.Group()
  const geom = new THREE.ShapeGeometry(shape)
  geom.rotateX(-Math.PI / 2)
  const mat = new THREE.MeshStandardMaterial({
    color,
    roughness: 0.94,
    metalness: 0,
    transparent: opacity < 1,
    opacity,
    polygonOffset: true,
    polygonOffsetFactor: 1,
    polygonOffsetUnits: 1,
  })
  const mesh = new THREE.Mesh(geom, mat)
  mesh.position.y = y
  mesh.receiveShadow = true
  group.add(mesh)

  if (borderColor !== undefined) {
    const pts = polygon.map(([px, py]) => {
      const [wx, wz] = planToWorld(px, py)
      return new THREE.Vector3(wx, y + 0.015, wz)
    })
    pts.push(pts[0]!.clone())
    const lineGeom = new THREE.BufferGeometry().setFromPoints(pts)
    const lineMat = new THREE.LineBasicMaterial({ color: borderColor, transparent: true, opacity: 0.75 })
    group.add(new THREE.Line(lineGeom, lineMat))
  }
  return group
}

function buildRoadRibbon(
  points: PlanPoint[],
  width: number,
  y: number,
  roadMat: THREE.Material,
  stripeMat: THREE.Material,
): THREE.Group {
  const group = new THREE.Group()
  if (points.length < 2) return group
  const half = width / 2

  for (let i = 0; i < points.length - 1; i++) {
    const [x1, z1] = planToWorld(points[i]![0], points[i]![1])
    const [x2, z2] = planToWorld(points[i + 1]![0], points[i + 1]![1])
    const dx = x2 - x1
    const dz = z2 - z1
    const len = Math.hypot(dx, dz)
    if (len < 0.001) continue
    const angle = Math.atan2(dz, dx)
    const segGeom = new THREE.PlaneGeometry(len, width)
    segGeom.rotateX(-Math.PI / 2)
    const seg = new THREE.Mesh(segGeom, roadMat)
    seg.position.set((x1 + x2) / 2, y, (z1 + z2) / 2)
    seg.rotation.y = -angle
    seg.receiveShadow = true
    group.add(seg)

    // 较宽主干道补柔和虚线中分标线
    if (width >= 0.85 && len >= 2.2) {
      const dashLen = 0.75
      const gap = 0.65
      const step = dashLen + gap
      const count = Math.floor((len - 0.5) / step)
      for (let k = 0; k < count; k++) {
        const t = (0.4 + k * step + dashLen / 2) / len
        const dashGeom = new THREE.PlaneGeometry(dashLen, 0.055)
        dashGeom.rotateX(-Math.PI / 2)
        const dash = new THREE.Mesh(dashGeom, stripeMat)
        dash.position.set(x1 + dx * t, y + 0.008, z1 + dz * t)
        dash.rotation.y = -angle
        group.add(dash)
      }
    }
  }

  // 节点圆角补片，避免折弯出现缺口
  const capGeom = new THREE.CircleGeometry(half, 12)
  capGeom.rotateX(-Math.PI / 2)
  for (const pt of points) {
    const [wx, wz] = planToWorld(pt[0], pt[1])
    const cap = new THREE.Mesh(capGeom, roadMat)
    cap.position.set(wx, y, wz)
    cap.receiveShadow = true
    group.add(cap)
  }
  return group
}

function buildRailwayTrack(points: PlanPoint[], palette: SiteThemePalette): THREE.Group {
  const group = new THREE.Group()
  if (points.length < 2) return group
  const [x1, z1] = planToWorld(points[0]![0], points[0]![1])
  const [x2, z2] = planToWorld(points[points.length - 1]![0], points[points.length - 1]![1])
  const dx = x2 - x1
  const dz = z2 - z1
  const len = Math.hypot(dx, dz)
  if (len < 0.05) return group
  const angle = Math.atan2(dz, dx)
  const cx = (x1 + x2) / 2
  const cz = (z1 + z2) / 2

  const ballastGeom = new THREE.BoxGeometry(len, 0.04, 0.3)
  const ballastMat = new THREE.MeshStandardMaterial({ color: palette.ballast, roughness: 0.98 })
  const ballast = new THREE.Mesh(ballastGeom, ballastMat)
  ballast.position.set(cx, 0.025, cz)
  ballast.rotation.y = -angle
  ballast.receiveShadow = true
  group.add(ballast)

  const railMat = new THREE.MeshStandardMaterial({ color: palette.rail, roughness: 0.45, metalness: 0.45 })
  const railGeom = new THREE.BoxGeometry(len, 0.045, 0.032)
  for (const offset of [-0.07, 0.07]) {
    const rail = new THREE.Mesh(railGeom, railMat)
    rail.position.set(cx - Math.sin(angle) * offset, 0.06, cz + Math.cos(angle) * offset)
    rail.rotation.y = -angle
    group.add(rail)
  }
  return group
}

function buildWarehouse(palette: SiteThemePalette): THREE.Group {
  const group = new THREE.Group()
  const [left, top, right, bottom] = sitePlan.warehouse.rect
  const [xMin, zMin] = planToWorld(left, top)
  const [xMax, zMax] = planToWorld(right, bottom)
  const w = xMax - xMin
  const d = zMax - zMin
  const h = 12 * METRE_TO_WORLD_Y
  const cx = (xMin + xMax) / 2
  const cz = (zMin + zMax) / 2

  const bodyGeom = new THREE.BoxGeometry(w, h, d)
  const bodyMat = new THREE.MeshStandardMaterial({
    color: palette.warehouseWall,
    roughness: 0.84,
    metalness: 0.06,
  })
  const body = new THREE.Mesh(bodyGeom, bodyMat)
  body.position.set(cx, h / 2, cz)
  body.castShadow = true
  body.receiveShadow = true
  addCrispEdges(body, bodyGeom, palette.buildingEdge, palette.buildingEdgeOpacity)
  group.add(body)

  // 13 跨屋面采光脊与结构分隔筋
  const ridgeMat = new THREE.MeshStandardMaterial({
    color: palette.warehouseRidge,
    roughness: 0.78,
    metalness: 0.08,
  })
  const seenBayX: number[] = []
  for (const bx of sitePlan.warehouse.bayLines) {
    if (seenBayX.length && Math.abs(bx - seenBayX[seenBayX.length - 1]!) < 0.35) continue
    seenBayX.push(bx)
    const [wx] = planToWorld(bx, top)
    const ribGeom = new THREE.BoxGeometry(0.08, 0.14, d + 0.04)
    const rib = new THREE.Mesh(ribGeom, ridgeMat)
    rib.position.set(wx, h + 0.07, cz)
    rib.castShadow = true
    group.add(rib)
  }

  // 屋顶纵向采光带
  const skylightGeom = new THREE.BoxGeometry(w - 0.6, 0.16, d * 0.24)
  const skylight = new THREE.Mesh(skylightGeom, ridgeMat)
  skylight.position.set(cx, h + 0.08, cz)
  addCrispEdges(skylight, skylightGeom, palette.buildingEdge, palette.buildingEdgeOpacity * 0.75)
  group.add(skylight)

  return group
}

function buildSilos(palette: SiteThemePalette): THREE.Group {
  const group = new THREE.Group()
  const siloH = 24 * METRE_TO_WORLD_Y
  const bodyMat = new THREE.MeshStandardMaterial({
    color: palette.siloBody,
    roughness: 0.62,
    metalness: 0.16,
  })
  const topMat = new THREE.MeshStandardMaterial({
    color: palette.siloTop,
    roughness: 0.72,
    metalness: 0.1,
  })
  const walkwayMat = new THREE.MeshStandardMaterial({
    color: palette.siloWalkway,
    roughness: 0.6,
    metalness: 0.22,
  })

  // 模块底板（水泥筒仓 + 粉煤灰筒仓 I~III）
  for (const mod of sitePlan.siloModules) {
    const [l, t, r, b] = mod.rect
    const [x1, z1] = planToWorld(l, t)
    const [x2, z2] = planToWorld(r, b)
    const padGeom = new THREE.BoxGeometry(x2 - x1, 0.14, z2 - z1)
    const padMat = new THREE.MeshStandardMaterial({ color: palette.yardFill, roughness: 0.9 })
    const pad = new THREE.Mesh(padGeom, padMat)
    pad.position.set((x1 + x2) / 2, 0.07, (z1 + z2) / 2)
    pad.receiveShadow = true
    addCrispEdges(pad, padGeom, palette.buildingEdge, 0.5)
    group.add(pad)
  }

  // 40 座 24m 圆柱筒仓
  for (const s of sitePlan.silos) {
    const [wx, wz] = planToWorld(s.x, s.y)
    const cylGeom = new THREE.CylinderGeometry(s.r * 0.96, s.r * 0.98, siloH, 20)
    const cyl = new THREE.Mesh(cylGeom, bodyMat)
    cyl.position.set(wx, siloH / 2 + 0.12, wz)
    cyl.castShadow = true
    cyl.receiveShadow = true
    group.add(cyl)

    // 筒仓顶盖环与人孔
    const capGeom = new THREE.CylinderGeometry(s.r * 0.98, s.r * 0.98, 0.09, 20)
    const cap = new THREE.Mesh(capGeom, topMat)
    cap.position.set(wx, siloH + 0.16, wz)
    addCrispEdges(cap, capGeom, palette.buildingEdge, palette.buildingEdgeOpacity * 0.85)
    group.add(cap)

    const hatchGeom = new THREE.CylinderGeometry(s.r * 0.26, s.r * 0.3, 0.16, 12)
    const hatch = new THREE.Mesh(hatchGeom, walkwayMat)
    hatch.position.set(wx, siloH + 0.26, wz)
    group.add(hatch)
  }

  // 仓顶纵向通廊栈桥
  if (sitePlan.silos.length > 0) {
    const xs = sitePlan.silos.map(s => s.x)
    const ys = sitePlan.silos.map(s => s.y)
    const [xMin] = planToWorld(Math.min(...xs), ys[0]!)
    const [xMax] = planToWorld(Math.max(...xs), ys[0]!)
    const [, zMid] = planToWorld(xs[0]!, (Math.min(...ys) + Math.max(...ys)) / 2)
    const bridgeGeom = new THREE.BoxGeometry(xMax - xMin + 0.4, 0.18, 0.38)
    const bridge = new THREE.Mesh(bridgeGeom, walkwayMat)
    bridge.position.set((xMin + xMax) / 2, siloH + 0.34, zMid)
    bridge.castShadow = true
    group.add(bridge)
  }

  return group
}

function buildTipperRooms(palette: SiteThemePalette): THREE.Group {
  const group = new THREE.Group()
  const roomH = 9 * METRE_TO_WORLD_Y
  const roomMat = new THREE.MeshStandardMaterial({
    color: palette.roomWall,
    roughness: 0.85,
    metalness: 0.05,
  })
  const railMat = new THREE.MeshStandardMaterial({
    color: palette.roomRail,
    roughness: 0.72,
    metalness: 0.15,
  })

  for (const room of sitePlan.tipperRooms) {
    const [l, t, r, b] = room.rect
    const [x1, z1] = planToWorld(l, t)
    const [x2, z2] = planToWorld(r, b)
    const geom = new THREE.BoxGeometry(x2 - x1, roomH, z2 - z1)
    const mesh = new THREE.Mesh(geom, roomMat)
    mesh.position.set((x1 + x2) / 2, roomH / 2 + 0.04, (z1 + z2) / 2)
    mesh.castShadow = true
    mesh.receiveShadow = true
    addCrispEdges(mesh, geom, palette.buildingEdge, palette.buildingEdgeOpacity)
    group.add(mesh)

    const [rl, rt, rr, rb] = room.rail
    const [rx1, rz1] = planToWorld(rl, rt)
    const [rx2, rz2] = planToWorld(rr, rb)
    const chuteGeom = new THREE.BoxGeometry(rx2 - rx1, 0.42, rz2 - rz1)
    const chute = new THREE.Mesh(chuteGeom, railMat)
    chute.position.set((rx1 + rx2) / 2, 0.25, (rz1 + rz2) / 2)
    chute.castShadow = true
    addCrispEdges(chute, chuteGeom, palette.buildingEdge, 0.5)
    group.add(chute)
  }
  return group
}

function buildGantries(palette: SiteThemePalette): THREE.Group {
  const group = new THREE.Group()
  const gantryH = 15 * METRE_TO_WORLD_Y
  const steelMat = new THREE.MeshStandardMaterial({
    color: palette.gantrySteel,
    roughness: 0.45,
    metalness: 0.35,
  })
  const trolleyMat = new THREE.MeshStandardMaterial({
    color: palette.gantryTrolley,
    roughness: 0.5,
    metalness: 0.2,
  })

  for (const g of sitePlan.gantries) {
    const p1 = g.points[0]
    const p2 = g.points[1]
    if (!p1 || !p2) continue
    const [wx, z1] = planToWorld(p1[0], p1[1])
    const [, z2] = planToWorld(p2[0], p2[1])
    const zNorth = Math.min(z1, z2)
    const zSouth = Math.max(z1, z2)
    const span = zSouth - zNorth
    const zMid = (zNorth + zSouth) / 2

    const crane = new THREE.Group()

    // 南北端梁底座（跨门吊轨道）
    const bogieGeom = new THREE.BoxGeometry(0.68, 0.16, 0.22)
    for (const zLeg of [zNorth, zSouth]) {
      const bogie = new THREE.Mesh(bogieGeom, steelMat)
      bogie.position.set(wx, 0.1, zLeg)
      bogie.castShadow = true
      crane.add(bogie)

      // A 字型双支腿
      const legGeom = new THREE.BoxGeometry(0.11, gantryH, 0.12)
      for (const xOff of [-0.22, 0.22]) {
        const leg = new THREE.Mesh(legGeom, steelMat)
        leg.position.set(wx + xOff * 0.5, gantryH / 2 + 0.08, zLeg)
        leg.rotation.z = xOff > 0 ? 0.075 : -0.075
        leg.castShadow = true
        crane.add(leg)
      }
    }

    // 顶部双主梁 + 两侧悬臂
    const beamLen = span + 0.9
    const beamGeom = new THREE.BoxGeometry(0.14, 0.24, beamLen)
    for (const xOff of [-0.14, 0.14]) {
      const beam = new THREE.Mesh(beamGeom, steelMat)
      beam.position.set(wx + xOff, gantryH + 0.12, zMid)
      beam.castShadow = true
      crane.add(beam)
    }

    // 起重小车 + 驾驶室
    const trolleyGeom = new THREE.BoxGeometry(0.56, 0.26, 0.56)
    const trolley = new THREE.Mesh(trolleyGeom, trolleyMat)
    trolley.position.set(wx, gantryH + 0.28, zMid)
    trolley.castShadow = true
    addCrispEdges(trolley, trolleyGeom, palette.gantrySteel, 0.85)
    crane.add(trolley)

    group.add(crane)
  }
  return group
}

/**
 * 根据站场 CAD 拓扑一次性构建完整的 3D 白模静态场景组。
 */
export function buildSitePlan3DGroup(theme: Map3DTheme): THREE.Group {
  const palette = SITE_PALETTES[theme]
  const root = new THREE.Group()
  root.name = 'site-plan-3d'

  // 1. 无限延伸底面（与雾效融合，消除边缘黑框）
  const outerGeom = new THREE.PlaneGeometry(520, 520)
  outerGeom.rotateX(-Math.PI / 2)
  const outerMat = new THREE.MeshStandardMaterial({ color: palette.outerGround, roughness: 0.98, metalness: 0 })
  const outerGround = new THREE.Mesh(outerGeom, outerMat)
  outerGround.position.y = -0.04
  outerGround.receiveShadow = true
  root.add(outerGround)

  // 2. 站场围界底盘
  const shellGroup = buildFlatPolygon(sitePlan.shell, 0, palette.shell, 1, palette.shellBorder)
  if (shellGroup) root.add(shellGroup)

  // 3. 绿化带（微微抬起 0.04 形成高德绿地层次）
  for (const belt of sitePlan.greenbelts) {
    const g = buildFlatPolygon(belt, 0.025, palette.greenbelt, 0.95)
    if (g) root.add(g)
  }

  // 4. 堆场 / 附属雨棚底面
  for (const annex of sitePlan.annexes) {
    const color = annex.kind === 'canopy' ? palette.buildingDefault : palette.yardFill
    const g = buildFlatPolygon(annex.polygon, 0.03, color, annex.kind === 'canopy' ? 0.55 : 0.72, palette.curb)
    if (g) root.add(g)
  }

  // 5. 场区道路网络（带圆角拼接与主干道标线）
  const roadMat = new THREE.MeshStandardMaterial({
    color: palette.road,
    roughness: 0.92,
    metalness: 0,
    polygonOffset: true,
    polygonOffsetFactor: -1,
  })
  const stripeMat = new THREE.MeshBasicMaterial({
    color: palette.roadStripe,
    transparent: true,
    opacity: theme === 'light' ? 0.82 : 0.55,
  })
  for (const road of sitePlan.roads) {
    root.add(buildRoadRibbon(road.points, road.width, 0.036, roadMat, stripeMat))
  }

  // 6. 铁路股道（货1~货4）与门吊轨道线
  for (const rail of sitePlan.rails) {
    root.add(buildRailwayTrack(rail.points, palette))
  }
  const runwayMat = new THREE.LineDashedMaterial({
    color: palette.runway,
    dashSize: 0.45,
    gapSize: 0.25,
    transparent: true,
    opacity: 0.85,
  })
  for (const rw of sitePlan.craneRunways) {
    for (const line of rw.lines) {
      const pts = line.map(([px, py]) => {
        const [wx, wz] = planToWorld(px, py)
        return new THREE.Vector3(wx, 0.055, wz)
      })
      const g = new THREE.BufferGeometry().setFromPoints(pts)
      const l = new THREE.Line(g, runwayMat)
      l.computeLineDistances()
      root.add(l)
    }
  }

  // 7. 常规建筑群（按真实类别高度挤出，带女儿墙与高德白模细描边）
  for (const item of sitePlan.buildings) {
    const hm = buildingHeightMetres(item.category, item.planned)
    if (hm <= 0) {
      const pad = buildFlatPolygon(
        item.polygon,
        0.04,
        item.planned ? palette.plannedFill : palette.yardFill,
        item.planned ? 0.7 : 0.82,
        item.planned ? palette.plannedEdge : palette.curb,
      )
      if (pad) root.add(pad)
      continue
    }
    const ext = buildExtrudedPolygon(
      item.polygon,
      hm * METRE_TO_WORLD_Y,
      buildingFillColor(item.category, palette),
      palette,
      { parapet: item.category === 'office' || item.category === 'dorm' || item.category === 'warehouse' },
    )
    if (ext) root.add(ext)
  }

  // 8. 钢筋仓库（13 跨大棚 + 屋脊采光带）
  root.add(buildWarehouse(palette))

  // 9. 40 座 24m 圆柱筒仓群 + 仓顶栈桥
  root.add(buildSilos(palette))

  // 10. 4 组 9m 翻箱卸料室 + 室外翻箱轨道
  root.add(buildTipperRooms(palette))

  // 11. 6 台 15m 铁路龙门吊立体龙门架
  root.add(buildGantries(palette))

  // 12. 3 座汽车衡/轨道衡台面
  for (const wb of sitePlan.weighbridges) {
    const ext = buildExtrudedPolygon(wb.polygon, 0.16, palette.weighbridge, palette)
    if (ext) root.add(ext)
  }

  return root
}

/** 递归释放 Three.js 对象树中的所有几何体与材质。 */
export function disposeObject3D(obj: THREE.Object3D) {
  obj.traverse((child) => {
    const mesh = child as THREE.Mesh
    if (mesh.geometry) mesh.geometry.dispose()
    const mat = mesh.material
    if (Array.isArray(mat)) {
      mat.forEach((m) => m.dispose())
    } else if (mat) {
      mat.dispose()
    }
  })
}
