import * as THREE from 'three'
import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'
import {
  createContactShadowTexture,
  createOfficeFacadeTexture,
  createWarehouseFacadeTexture,
} from './textures3d'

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
    buildingDefault: 0xf1f5fb,
    buildingOffice: 0xf7faff,
    buildingUtility: 0xf4e8e0,
    buildingWater: 0xdfebf7,
    buildingEdge: 0x90a4bd,
    buildingEdgeOpacity: 0.82,
    plannedFill: 0xe5ebf2,
    plannedEdge: 0xa4b2c4,
    warehouseWall: 0xedf3fa,
    warehouseRidge: 0xd0ddec,
    siloBody: 0xedf3fa,
    siloTop: 0xfafcff,
    siloWalkway: 0xa9bbd2,
    roomWall: 0xf3e4d7,
    roomRail: 0xd5a176,
    gantrySteel: 0xe57e25,
    gantryTrolley: 0xfff5e8,
    weighbridge: 0xefc296,
    yardFill: 0xe7edf5,
    hemiSky: 0xf8fbff,
    hemiGround: 0x8ea4c2,
    hemiIntensity: 0.78,
    sunColor: 0xfffcf5,
    sunIntensity: 1.62,
    rimColor: 0xc2daf8,
    rimIntensity: 0.36,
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
    buildingEdgeOpacity: 0.52,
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
    hemiSky: 0x82bcff,
    hemiGround: 0x081528,
    hemiIntensity: 0.88,
    sunColor: 0xdbeeff,
    sunIntensity: 1.38,
    rimColor: 0x38bdf8,
    rimIntensity: 0.48,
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

function addContactShadow(
  parent: THREE.Object3D,
  cx: number,
  cz: number,
  width: number,
  depth: number,
  y: number,
  shadowTex: THREE.Texture | null,
  opacity: number,
) {
  if (!shadowTex) return
  const geom = new THREE.PlaneGeometry(width, depth)
  geom.rotateX(-Math.PI / 2)
  const mat = new THREE.MeshBasicMaterial({
    map: shadowTex,
    transparent: true,
    opacity,
    depthWrite: false,
    polygonOffset: true,
    polygonOffsetFactor: -1,
  })
  const mesh = new THREE.Mesh(geom, mat)
  mesh.position.set(cx, y, cz)
  parent.add(mesh)
}

function buildExtrudedPolygon(
  polygon: PlanPoint[],
  height: number,
  fillColor: number,
  palette: SiteThemePalette,
  options?: {
    bevel?: boolean
    parapet?: boolean
    wallTexture?: THREE.Texture | null
    contactShadowTex?: THREE.Texture | null
    contactShadowOpacity?: number
  },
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
  const roofMat = new THREE.MeshStandardMaterial({
    color: fillColor,
    roughness: 0.86,
    metalness: 0.04,
  })
  let material: THREE.Material | THREE.Material[] = roofMat
  if (options?.wallTexture) {
    const wallMat = new THREE.MeshStandardMaterial({
      color: 0xffffff,
      map: options.wallTexture,
      roughness: 0.78,
      metalness: 0.08,
    })
    material = [roofMat, wallMat]
  }
  const mesh = new THREE.Mesh(geom, material)
  mesh.castShadow = true
  mesh.receiveShadow = true
  group.add(mesh)
  addCrispEdges(mesh, geom, palette.buildingEdge, palette.buildingEdgeOpacity)

  const box = new THREE.Box3().setFromObject(mesh)
  const size = new THREE.Vector3()
  const center = new THREE.Vector3()
  box.getSize(size)
  box.getCenter(center)

  if (options?.contactShadowTex && height >= 0.8) {
    addContactShadow(
      group,
      center.x,
      center.z,
      size.x + 0.55,
      size.z + 0.55,
      0.042,
      options.contactShadowTex,
      options.contactShadowOpacity ?? 0.85,
    )
  }

  if (options?.parapet && height >= 2.2) {
    // 顶部微凸女儿墙/采光顶体块，让高楼屋顶更有建筑层次
    if (size.x > 1.4 && size.z > 0.9) {
      const capW = Math.min(size.x * 0.42, 1.8)
      const capD = Math.min(size.z * 0.45, 0.72)
      const capH = 0.28
      const capGeom = new THREE.BoxGeometry(capW, capH, capD)
      const capMesh = new THREE.Mesh(capGeom, roofMat)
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

function buildRailwayTrack(points: PlanPoint[], palette: SiteThemePalette, theme: Map3DTheme): THREE.Group {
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

  const ballastGeom = new THREE.BoxGeometry(len, 0.04, 0.34)
  const ballastMat = new THREE.MeshStandardMaterial({ color: palette.ballast, roughness: 0.98 })
  const ballast = new THREE.Mesh(ballastGeom, ballastMat)
  ballast.position.set(cx, 0.025, cz)
  ballast.rotation.y = -angle
  ballast.receiveShadow = true
  group.add(ballast)

  // 低饱和工业枕木阵列（单次 InstancedMesh 合批渲染，增强货场铁轨质感不抢业务视线）
  const sleeperSpacing = 0.44
  const sleeperCount = Math.floor(len / sleeperSpacing)
  if (sleeperCount > 1) {
    const sleeperGeom = new THREE.BoxGeometry(0.09, 0.024, 0.26)
    const sleeperMat = new THREE.MeshStandardMaterial({
      color: theme === 'dark' ? 0x263d5a : 0xb3becc,
      roughness: 0.95,
      metalness: 0.05,
    })
    const instanced = new THREE.InstancedMesh(sleeperGeom, sleeperMat, sleeperCount)
    const dummy = new THREE.Object3D()
    for (let i = 0; i < sleeperCount; i++) {
      const t = (i + 0.5) / sleeperCount
      dummy.position.set(x1 + dx * t, 0.048, z1 + dz * t)
      dummy.rotation.set(0, -angle, 0)
      dummy.updateMatrix()
      instanced.setMatrixAt(i, dummy.matrix)
    }
    instanced.instanceMatrix.needsUpdate = true
    instanced.receiveShadow = true
    group.add(instanced)
  }

  const railMat = new THREE.MeshStandardMaterial({ color: palette.rail, roughness: 0.42, metalness: 0.5 })
  const railGeom = new THREE.BoxGeometry(len, 0.046, 0.032)
  for (const offset of [-0.075, 0.075]) {
    const rail = new THREE.Mesh(railGeom, railMat)
    rail.position.set(cx - Math.sin(angle) * offset, 0.068, cz + Math.cos(angle) * offset)
    rail.rotation.y = -angle
    group.add(rail)
  }
  return group
}

/** 露天堆放区低饱和钢材堆垛体块（工业货场环境点缀，克制不抢主体标注）。 */
function buildYardSteelStacks(theme: Map3DTheme, rectShadowTex: THREE.Texture | null): THREE.Group {
  const group = new THREE.Group()
  const steelMat = new THREE.MeshStandardMaterial({
    color: theme === 'dark' ? 0x33557a : 0x9eb0c4,
    roughness: 0.52,
    metalness: 0.42,
  })
  const bandMat = new THREE.MeshStandardMaterial({
    color: theme === 'dark' ? 0x1e3857 : 0x768ba3,
    roughness: 0.72,
    metalness: 0.25,
  })

  // 落位在露天堆放区南半部空地（避开维修间轮廓 12.4..13.8, 13.98..14.91）
  const stacks: Array<[number, number, number, number, number]> = [
    [11.2, 16.0, 1.35, 0.36, 0.48],
    [11.35, 16.75, 1.45, 0.42, 0.5],
    [12.7, 16.15, 1.15, 0.32, 0.44],
    [12.75, 17.05, 1.3, 0.38, 0.46],
    [11.9, 17.55, 1.5, 0.34, 0.44],
  ]

  for (const [px, py, sw, sh, sd] of stacks) {
    const [wx, wz] = planToWorld(px, py)
    addContactShadow(group, wx, wz, sw + 0.26, sd + 0.24, 0.042, rectShadowTex, 0.65)
    // 底部枕木垫块
    for (const dxOff of [-sw * 0.32, sw * 0.32]) {
      const dunnage = new THREE.Mesh(new THREE.BoxGeometry(0.12, 0.06, sd + 0.04), bandMat)
      dunnage.position.set(wx + dxOff, 0.065, wz)
      group.add(dunnage)
    }
    // 钢材主体双层堆垛
    const lower = new THREE.Mesh(new THREE.BoxGeometry(sw, sh * 0.58, sd), steelMat)
    lower.position.set(wx, 0.095 + sh * 0.29, wz)
    lower.castShadow = true
    lower.receiveShadow = true
    group.add(lower)

    const upper = new THREE.Mesh(new THREE.BoxGeometry(sw * 0.88, sh * 0.44, sd * 0.78), steelMat)
    upper.position.set(wx, 0.095 + sh * 0.58 + sh * 0.22, wz)
    upper.castShadow = true
    group.add(upper)
  }
  return group
}

function buildWarehouse(
  palette: SiteThemePalette,
  frontTex: THREE.Texture | null,
  sideTex: THREE.Texture | null,
  rectShadowTex: THREE.Texture | null,
): THREE.Group {
  const group = new THREE.Group()
  const [left, top, right, bottom] = sitePlan.warehouse.rect
  const [xMin, zMin] = planToWorld(left, top)
  const [xMax, zMax] = planToWorld(right, bottom)
  const w = xMax - xMin
  const d = zMax - zMin
  const h = 12 * METRE_TO_WORLD_Y
  const cx = (xMin + xMax) / 2
  const cz = (zMin + zMax) / 2

  addContactShadow(group, cx, cz, w + 0.9, d + 0.9, 0.042, rectShadowTex, 0.92)

  const bodyGeom = new THREE.BoxGeometry(w, h, d)
  const roofMat = new THREE.MeshStandardMaterial({
    color: palette.warehouseWall,
    roughness: 0.84,
    metalness: 0.06,
  })
  const frontMat = frontTex
    ? new THREE.MeshStandardMaterial({ color: 0xffffff, map: frontTex, roughness: 0.78, metalness: 0.12 })
    : roofMat
  const sideMat = sideTex
    ? new THREE.MeshStandardMaterial({ color: 0xffffff, map: sideTex, roughness: 0.78, metalness: 0.12 })
    : roofMat
  const body = new THREE.Mesh(bodyGeom, [sideMat, sideMat, roofMat, roofMat, frontMat, frontMat])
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

function buildSilos(
  palette: SiteThemePalette,
  circleShadowTex: THREE.Texture | null,
  rectShadowTex: THREE.Texture | null,
): THREE.Group {
  const group = new THREE.Group()
  const siloH = 24 * METRE_TO_WORLD_Y
  const bodyMat = new THREE.MeshStandardMaterial({
    color: palette.siloBody,
    roughness: 0.56,
    metalness: 0.2,
  })
  const topMat = new THREE.MeshStandardMaterial({
    color: palette.siloTop,
    roughness: 0.72,
    metalness: 0.1,
  })
  const walkwayMat = new THREE.MeshStandardMaterial({
    color: palette.siloWalkway,
    roughness: 0.58,
    metalness: 0.24,
  })

  // 模块底板（水泥筒仓 + 粉煤灰筒仓 I~III）及模块接触底影
  for (const mod of sitePlan.siloModules) {
    const [l, t, r, b] = mod.rect
    const [x1, z1] = planToWorld(l, t)
    const [x2, z2] = planToWorld(r, b)
    const padW = x2 - x1
    const padD = z2 - z1
    const padCx = (x1 + x2) / 2
    const padCz = (z1 + z2) / 2
    addContactShadow(group, padCx, padCz, padW + 0.55, padD + 0.55, 0.042, rectShadowTex, 0.8)
    const padGeom = new THREE.BoxGeometry(padW, 0.14, padD)
    const padMat = new THREE.MeshStandardMaterial({ color: palette.yardFill, roughness: 0.9 })
    const pad = new THREE.Mesh(padGeom, padMat)
    pad.position.set(padCx, 0.07, padCz)
    pad.receiveShadow = true
    addCrispEdges(pad, padGeom, palette.buildingEdge, 0.5)
    group.add(pad)
  }

  // 40 座 24m 圆柱筒仓 + 单仓底座 Contact AO 底影
  for (const s of sitePlan.silos) {
    const [wx, wz] = planToWorld(s.x, s.y)
    addContactShadow(group, wx, wz, s.r * 2.55, s.r * 2.55, 0.145, circleShadowTex, 0.9)

    const cylGeom = new THREE.CylinderGeometry(s.r * 0.96, s.r * 0.98, siloH, 20)
    const cyl = new THREE.Mesh(cylGeom, bodyMat)
    cyl.position.set(wx, siloH / 2 + 0.14, wz)
    cyl.castShadow = true
    cyl.receiveShadow = true
    group.add(cyl)

    // 筒仓顶盖环与人孔
    const capGeom = new THREE.CylinderGeometry(s.r * 0.98, s.r * 0.98, 0.09, 20)
    const cap = new THREE.Mesh(capGeom, topMat)
    cap.position.set(wx, siloH + 0.18, wz)
    addCrispEdges(cap, capGeom, palette.buildingEdge, palette.buildingEdgeOpacity * 0.85)
    group.add(cap)

    const hatchGeom = new THREE.CylinderGeometry(s.r * 0.26, s.r * 0.3, 0.16, 12)
    const hatch = new THREE.Mesh(hatchGeom, walkwayMat)
    hatch.position.set(wx, siloH + 0.28, wz)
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
    bridge.position.set((xMin + xMax) / 2, siloH + 0.36, zMid)
    bridge.castShadow = true
    group.add(bridge)
  }

  return group
}

function buildTipperRooms(palette: SiteThemePalette, rectShadowTex: THREE.Texture | null): THREE.Group {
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
    const rw = x2 - x1
    const rd = z2 - z1
    const rcx = (x1 + x2) / 2
    const rcz = (z1 + z2) / 2
    addContactShadow(group, rcx, rcz, rw + 0.42, rd + 0.42, 0.042, rectShadowTex, 0.82)
    const geom = new THREE.BoxGeometry(rw, roomH, rd)
    const mesh = new THREE.Mesh(geom, roomMat)
    mesh.position.set(rcx, roomH / 2 + 0.04, rcz)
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

function buildGantries(palette: SiteThemePalette, theme: Map3DTheme): THREE.Group {
  const group = new THREE.Group()
  const gantryH = 15 * METRE_TO_WORLD_Y
  const dark = theme === 'dark'

  const steelMat = new THREE.MeshStandardMaterial({
    color: palette.gantrySteel,
    roughness: 0.44,
    metalness: 0.36,
  })
  const trussMat = new THREE.MeshStandardMaterial({
    color: dark ? 0xd97706 : 0xc96b1c,
    roughness: 0.48,
    metalness: 0.38,
  })
  const bogieMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x263b56 : 0x475569,
    roughness: 0.58,
    metalness: 0.48,
  })
  const wheelMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x64748b : 0x334155,
    roughness: 0.42,
    metalness: 0.72,
  })
  const bumperYellowMat = new THREE.MeshStandardMaterial({
    color: 0xfacc15,
    roughness: 0.4,
    metalness: 0.18,
  })
  const bumperPadMat = new THREE.MeshStandardMaterial({
    color: 0x1e293b,
    roughness: 0.85,
    metalness: 0.12,
  })
  const railWalkwayMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x94a3b8 : 0x64748b,
    roughness: 0.5,
    metalness: 0.55,
  })
  const trolleyMat = new THREE.MeshStandardMaterial({
    color: palette.gantryTrolley,
    roughness: 0.48,
    metalness: 0.22,
  })
  const cabinGlassMat = new THREE.MeshStandardMaterial({
    color: dark ? 0x0f2544 : 0x1e293b,
    roughness: 0.16,
    metalness: 0.72,
    emissive: dark ? 0x1e3a5f : 0x000000,
    emissiveIntensity: dark ? 0.35 : 0,
  })

  // A 字腿精确几何参数：底端落于端梁两侧 x=±0.34，顶端汇入主梁底部 x=±0.15
  const legBottomY = 0.22
  const legTopY = gantryH
  const legDy = legTopY - legBottomY
  const legBotHalfX = 0.34
  const legTopHalfX = 0.15
  const legDx = legBotHalfX - legTopHalfX
  const legLen = Math.hypot(legDx, legDy)
  const legTilt = Math.atan2(legDx, legDy)
  const legMidX = (legBotHalfX + legTopHalfX) / 2
  const legMidY = (legBottomY + legTopY) / 2

  const halfXAt = (frac: number) => legBotHalfX + (legTopHalfX - legBotHalfX) * frac
  const yAt = (frac: number) => legBottomY + legDy * frac

  // 共享局地几何体（随 siteGroup 统一被 disposeObject3D 清理，不标记 userData.shared）
  const sillGeom = new THREE.BoxGeometry(0.98, 0.14, 0.22)
  const wheelGeom = new THREE.CylinderGeometry(0.068, 0.068, 0.14, 12)
  wheelGeom.rotateX(Math.PI / 2)
  const bumperBaseGeom = new THREE.BoxGeometry(0.09, 0.12, 0.16)
  const bumperPadGeom = new THREE.BoxGeometry(0.04, 0.1, 0.13)
  const legGeom = new THREE.BoxGeometry(0.105, legLen, 0.115)
  const saddleGeom = new THREE.BoxGeometry(0.46, 0.14, 0.2)
  const stanchionGeom = new THREE.BoxGeometry(0.025, 0.26, 0.025)
  const trolleyGeom = new THREE.BoxGeometry(0.56, 0.26, 0.56)
  const trolleyVentGeom = new THREE.BoxGeometry(0.28, 0.08, 0.24)
  const cabinBodyGeom = new THREE.BoxGeometry(0.32, 0.34, 0.42)
  const cabinGlassGeom = new THREE.BoxGeometry(0.335, 0.17, 0.36)
  const cabinFrontGlassGeom = new THREE.BoxGeometry(0.26, 0.17, 0.435)
  const cabinVisorGeom = new THREE.BoxGeometry(0.38, 0.035, 0.48)
  const cabinHangerGeom = new THREE.BoxGeometry(0.05, 0.22, 0.05)

  // A 字腿双层横向联系梁 + X 型交叉斜撑桁架尺寸（所有龙门吊同高可复用）
  const tieFrac1 = 0.36
  const tieFrac2 = 0.72
  const tieWidth1 = halfXAt(tieFrac1) * 2
  const tieWidth2 = halfXAt(tieFrac2) * 2
  const tie1Geom = new THREE.BoxGeometry(tieWidth1, 0.085, 0.095)
  const tie2Geom = new THREE.BoxGeometry(tieWidth2, 0.085, 0.095)

  // 计算两层桁架格间交叉斜撑精确长度与倾角
  const buildBraceSpec = (f0: number, f1: number) => {
    const x0 = halfXAt(f0) - 0.03
    const x1 = halfXAt(f1) - 0.03
    const y0 = yAt(f0)
    const y1 = yAt(f1)
    const dx = x0 + x1
    const dy = y1 - y0
    return {
      len: Math.hypot(dx, dy),
      angle: Math.atan2(dx, dy),
      midY: (y0 + y1) / 2,
      midX: (x0 - x1) / 2,
    }
  }
  const braceLow = buildBraceSpec(0.05, tieFrac1)
  const braceMid = buildBraceSpec(tieFrac1, tieFrac2)
  const braceLowGeom = new THREE.BoxGeometry(0.048, braceLow.len, 0.055)
  const braceMidGeom = new THREE.BoxGeometry(0.045, braceMid.len, 0.052)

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

    for (const zLeg of [zNorth, zSouth]) {
      // 1. 端梁行走台车 + 四组钢轨行走轮 + 两端黄色防撞缓冲器
      const sill = new THREE.Mesh(sillGeom, bogieMat)
      sill.position.set(wx, 0.16, zLeg)
      sill.castShadow = true
      sill.receiveShadow = true
      crane.add(sill)

      for (const xWheel of [-0.36, -0.18, 0.18, 0.36]) {
        const wheel = new THREE.Mesh(wheelGeom, wheelMat)
        wheel.position.set(wx + xWheel, 0.088, zLeg)
        crane.add(wheel)
      }

      for (const dir of [-1, 1]) {
        const bumperBase = new THREE.Mesh(bumperBaseGeom, bumperYellowMat)
        bumperBase.position.set(wx + dir * 0.53, 0.16, zLeg)
        crane.add(bumperBase)

        const bumperPad = new THREE.Mesh(bumperPadGeom, bumperPadMat)
        bumperPad.position.set(wx + dir * 0.59, 0.16, zLeg)
        crane.add(bumperPad)
      }

      // 2. A 字型双支腿（严丝合缝连接端梁与主梁鞍座）
      for (const dir of [-1, 1]) {
        const leg = new THREE.Mesh(legGeom, steelMat)
        leg.position.set(wx + dir * legMidX, legMidY, zLeg)
        leg.rotation.z = dir * legTilt
        leg.castShadow = true
        crane.add(leg)
      }

      // 3. A 字腿双道横向联系梁 + 上部鞍座
      const tie1 = new THREE.Mesh(tie1Geom, trussMat)
      tie1.position.set(wx, yAt(tieFrac1), zLeg)
      tie1.castShadow = true
      crane.add(tie1)

      const tie2 = new THREE.Mesh(tie2Geom, trussMat)
      tie2.position.set(wx, yAt(tieFrac2), zLeg)
      tie2.castShadow = true
      crane.add(tie2)

      const saddle = new THREE.Mesh(saddleGeom, trussMat)
      saddle.position.set(wx, gantryH - 0.02, zLeg)
      crane.add(saddle)

      // 4. 下层与中层 X 型交叉斜撑桁架
      for (const dir of [-1, 1]) {
        const b1 = new THREE.Mesh(braceLowGeom, trussMat)
        b1.position.set(wx + dir * braceLow.midX, braceLow.midY, zLeg)
        b1.rotation.z = dir * braceLow.angle
        crane.add(b1)

        const b2 = new THREE.Mesh(braceMidGeom, trussMat)
        b2.position.set(wx + dir * braceMid.midX, braceMid.midY, zLeg)
        b2.rotation.z = dir * braceMid.angle
        crane.add(b2)
      }
    }

    // 5. 顶部双箱型主梁 + 悬臂端封隔板
    const beamLen = span + 1.02
    const beamGeom = new THREE.BoxGeometry(0.14, 0.24, beamLen)
    for (const xOff of [-0.15, 0.15]) {
      const beam = new THREE.Mesh(beamGeom, steelMat)
      beam.position.set(wx + xOff, gantryH + 0.12, zMid)
      beam.castShadow = true
      addCrispEdges(beam, beamGeom, dark ? 0xfde68a : 0x9a3412, 0.55)
      crane.add(beam)
    }

    const endCapGeom = new THREE.BoxGeometry(0.44, 0.22, 0.09)
    for (const zEnd of [zMid - beamLen / 2 + 0.05, zMid + beamLen / 2 - 0.05]) {
      const endCap = new THREE.Mesh(endCapGeom, trussMat)
      endCap.position.set(wx, gantryH + 0.12, zEnd)
      crane.add(endCap)
    }

    // 6. 主梁顶部检修走道平台 + 护栏立柱与双道扶手
    const walkwayX = wx + 0.27
    const walkwayDeckGeom = new THREE.BoxGeometry(0.13, 0.035, beamLen - 0.16)
    const walkwayDeck = new THREE.Mesh(walkwayDeckGeom, railWalkwayMat)
    walkwayDeck.position.set(walkwayX, gantryH + 0.24, zMid)
    crane.add(walkwayDeck)

    const handrailGeom = new THREE.BoxGeometry(0.022, 0.022, beamLen - 0.18)
    for (const yBar of [gantryH + 0.37, gantryH + 0.48]) {
      const bar = new THREE.Mesh(handrailGeom, railWalkwayMat)
      bar.position.set(walkwayX + 0.055, yBar, zMid)
      crane.add(bar)
    }
    const postCount = Math.max(4, Math.round(beamLen / 0.58))
    for (let i = 0; i <= postCount; i++) {
      const zPost = zMid - (beamLen - 0.22) / 2 + ((beamLen - 0.22) * i) / postCount
      const post = new THREE.Mesh(stanchionGeom, railWalkwayMat)
      post.position.set(walkwayX + 0.055, gantryH + 0.37, zPost)
      crane.add(post)
    }

    // 7. 主梁侧下方悬吊司机室（带深色全景观察窗与防雨檐）
    const cabinX = wx - 0.31
    const cabinY = gantryH - 0.34
    const cabinZ = zSouth - span * 0.24
    for (const zH of [-0.14, 0.14]) {
      const hanger = new THREE.Mesh(cabinHangerGeom, bogieMat)
      hanger.position.set(wx - 0.23, gantryH - 0.09, cabinZ + zH)
      hanger.rotation.z = -0.32
      crane.add(hanger)
    }
    const cabinBody = new THREE.Mesh(cabinBodyGeom, trolleyMat)
    cabinBody.position.set(cabinX, cabinY, cabinZ)
    cabinBody.castShadow = true
    addCrispEdges(cabinBody, cabinBodyGeom, palette.gantrySteel, 0.72)
    crane.add(cabinBody)

    const cabinGlass = new THREE.Mesh(cabinGlassGeom, cabinGlassMat)
    cabinGlass.position.set(cabinX, cabinY + 0.02, cabinZ)
    crane.add(cabinGlass)

    const cabinFrontGlass = new THREE.Mesh(cabinFrontGlassGeom, cabinGlassMat)
    cabinFrontGlass.position.set(cabinX, cabinY + 0.02, cabinZ)
    crane.add(cabinFrontGlass)

    const cabinVisor = new THREE.Mesh(cabinVisorGeom, bogieMat)
    cabinVisor.position.set(cabinX, cabinY + 0.185, cabinZ)
    crane.add(cabinVisor)

    // 8. 顶部起重小车机房 + 检修盖
    const trolley = new THREE.Mesh(trolleyGeom, trolleyMat)
    trolley.position.set(wx, gantryH + 0.28, zMid)
    trolley.castShadow = true
    addCrispEdges(trolley, trolleyGeom, palette.gantrySteel, 0.85)
    crane.add(trolley)

    const trolleyVent = new THREE.Mesh(trolleyVentGeom, bogieMat)
    trolleyVent.position.set(wx, gantryH + 0.44, zMid)
    crane.add(trolleyVent)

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

  // 程序化建筑立面纹理与接触底影（由 disposeObject3D 随场景组一并释放）
  const officeFacadeTex = createOfficeFacadeTexture(theme)
  if (officeFacadeTex) officeFacadeTex.repeat.set(0.55, 0.42)
  const warehouseFrontTex = createWarehouseFacadeTexture(theme, true)
  if (warehouseFrontTex) warehouseFrontTex.repeat.set(13, 1)
  const warehouseSideTex = createWarehouseFacadeTexture(theme, false)
  if (warehouseSideTex) warehouseSideTex.repeat.set(2.5, 1)
  const shedWallTex = createWarehouseFacadeTexture(theme, false)
  if (shedWallTex) shedWallTex.repeat.set(0.42, 0.48)
  const rectShadowTex = createContactShadowTexture('rect', theme)
  const circleShadowTex = createContactShadowTexture('circle', theme)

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

  // 3. 绿化带（微微抬起形成高德绿地层次）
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

  // 6. 铁路股道（货1~货4，含低饱和枕木）与门吊轨道线
  for (const rail of sitePlan.rails) {
    root.add(buildRailwayTrack(rail.points, palette, theme))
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

  // 7. 常规建筑群（按真实类别高度挤出，办公楼/宿舍挂水平窗带，仓库挂竖向压型钢板，配接触底影）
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
    const isOfficeLike = item.category === 'office' || item.category === 'dorm'
    const isIndustrialWall = item.category === 'warehouse' || item.category === 'industrial_shed'
    const ext = buildExtrudedPolygon(
      item.polygon,
      hm * METRE_TO_WORLD_Y,
      buildingFillColor(item.category, palette),
      palette,
      {
        parapet: isOfficeLike || item.category === 'warehouse',
        wallTexture: isOfficeLike ? officeFacadeTex : isIndustrialWall ? shedWallTex : null,
        contactShadowTex: rectShadowTex,
        contactShadowOpacity: isOfficeLike ? 0.92 : 0.78,
      },
    )
    if (ext) root.add(ext)
  }

  // 8. 钢筋仓库（13 跨大棚 + 压型钢板/工业门立面 + 接触底影 + 屋脊采光带）
  root.add(buildWarehouse(palette, warehouseFrontTex, warehouseSideTex, rectShadowTex))

  // 9. 40 座 24m 圆柱筒仓群 + 单仓/模块接触底影 + 仓顶栈桥
  root.add(buildSilos(palette, circleShadowTex, rectShadowTex))

  // 10. 4 组 9m 翻箱卸料室 + 接触底影 + 室外翻箱轨道
  root.add(buildTipperRooms(palette, rectShadowTex))

  // 11. 6 台 15m 铁路龙门吊立体龙门架（含桁架斜撑、行走轮组/防撞器、检修护栏与悬吊司机室）
  root.add(buildGantries(palette, theme))

  // 12. 露天堆场低饱和钢材堆垛点缀
  root.add(buildYardSteelStacks(theme, rectShadowTex))

  // 13. 3 座汽车衡/轨道衡台面
  for (const wb of sitePlan.weighbridges) {
    const ext = buildExtrudedPolygon(wb.polygon, 0.16, palette.weighbridge, palette)
    if (ext) root.add(ext)
  }

  return root
}

const TEXTURE_SLOTS = [
  'map',
  'alphaMap',
  'aoMap',
  'bumpMap',
  'emissiveMap',
  'metalnessMap',
  'normalMap',
  'roughnessMap',
] as const

/** 递归释放 Three.js 对象树中的非共享几何体、材质及纹理（跳过 userData.shared === true 缓存资源，去重防重复 dispose）。 */
export function disposeObject3D(obj: THREE.Object3D) {
  const geometries = new Set<THREE.BufferGeometry>()
  const materials = new Set<THREE.Material>()
  const textures = new Set<THREE.Texture>()

  obj.traverse((child) => {
    const mesh = child as THREE.Mesh
    if (mesh.geometry && !mesh.geometry.userData?.shared) {
      geometries.add(mesh.geometry)
    }
    const mat = mesh.material
    const list = Array.isArray(mat) ? mat : mat ? [mat] : []
    for (const m of list) {
      if (!m.userData?.shared) {
        materials.add(m)
      }
      const rec = m as unknown as Record<string, unknown>
      for (const slot of TEXTURE_SLOTS) {
        const tex = rec[slot]
        if (tex && typeof (tex as THREE.Texture).dispose === 'function') {
          const t = tex as THREE.Texture
          if (!t.userData?.shared) textures.add(t)
        }
      }
    }
  })

  textures.forEach((t) => t.dispose())
  materials.forEach((m) => m.dispose())
  geometries.forEach((g) => g.dispose())
}
