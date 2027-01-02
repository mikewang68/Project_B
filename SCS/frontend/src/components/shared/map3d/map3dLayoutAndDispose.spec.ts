import * as THREE from 'three'
import { describe, expect, it, vi } from 'vitest'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'
import {
  estimateTextWidth,
  layout3DAnnotations,
  PAIR_MAX_OFFSET_PX,
  shouldShowPersonName,
} from './labelLayout3d'
import type { BusinessLabelInput, StaticLabelInput } from './labelLayout3d'
import { buildSitePlan3DGroup, disposeObject3D } from './sitePlan3dGeometry'
import {
  buildDynamicEntities3DGroup,
  buildFences3DGroup,
  classifyVehicleSubtype,
  clampCraneHookWorldY,
  CRANE_TROLLEY_TOP_Y,
  disposeSharedDynamicResources,
  MAX_CRANE_HOOK_WORLD_Y,
  resolveEquipmentElevationMaps,
  resolveVehicleDimensions,
  resolveVehicleHeadingRad,
  TRACK_CURSOR_NAME,
  updateTrackCursor3D,
} from './fence3dBuilder'
import { pctToWorld } from './sitePlan3dGeometry'

function boxesOverlap(
  a: { x: number; y: number; halfW: number; halfH: number; offsetY?: number },
  b: { x: number; y: number; halfW: number; halfH: number; offsetY?: number },
): boolean {
  const ay = a.y + (a.offsetY ?? 0)
  const by = b.y + (b.offsetY ?? 0)
  return (
    a.x - a.halfW < b.x + b.halfW
    && a.x + a.halfW > b.x - b.halfW
    && ay - a.halfH < by + b.halfH
    && ay + a.halfH > by - b.halfH
  )
}

describe('2.5D screen-space annotation layout', () => {
  it('separates coincident business markers (person + vehicle + distance + active fence) with zero overlap and emits leader lines', () => {
    const business: BusinessLabelInput[] = [
      { id: 'person:P-005', kind: 'person', anchorX: 460, anchorY: 300, halfW: 16, halfH: 16, priority: 82, tone: 'normal' },
      { id: 'equip:VEH-07', kind: 'equip', anchorX: 460, anchorY: 296, halfW: 40, halfH: 14, priority: 76, tone: 'normal' },
      { id: 'pair:VEH-07:TIP-02', kind: 'pair', anchorX: 455, anchorY: 312, halfW: 38, halfH: 13, priority: 71, tone: 'normal' },
      { id: 'fence:FENCE-TIPPER-02', kind: 'fence', anchorX: 458, anchorY: 316, halfW: 78, halfH: 12, priority: 67, tone: 'danger' },
      { id: 'equip:TIP-02', kind: 'equip', anchorX: 452, anchorY: 326, halfW: 38, halfH: 14, priority: 76, tone: 'normal' },
    ]

    const result = layout3DAnnotations(business, [], { width: 960, height: 540 })
    expect(result.business.size).toBe(5)

    // Verify pairwise zero overlap across all 5 resolved boxes
    const placed = business.map((item) => {
      const pos = result.business.get(item.id)!
      return { id: item.id, x: pos.x, y: pos.y, halfW: item.halfW, halfH: item.halfH }
    })
    for (let i = 0; i < placed.length; i++) {
      for (let j = i + 1; j < placed.length; j++) {
        expect(boxesOverlap(placed[i]!, placed[j]!)).toBe(false)
      }
    }

    // Displaced items should emit subtle leader lines back to their true 3D anchor
    expect(result.leaders.length).toBeGreaterThanOrEqual(3)
    for (const line of result.leaders) {
      expect(Math.hypot(line.x2 - line.x1, line.y2 - line.y1)).toBeGreaterThanOrEqual(12)
    }
  })

  it('auto-hides static labels that would clip viewport edges and clamps near-edge business labels safely inside', () => {
    const business: BusinessLabelInput[] = [
      { id: 'equip:EDGE-OK', kind: 'equip', anchorX: 20, anchorY: 260, halfW: 44, halfH: 14, priority: 86, tone: 'danger' },
      { id: 'fence:OFFSCREEN', kind: 'fence', anchorX: -12, anchorY: 260, halfW: 68, halfH: 12, priority: 67, tone: 'danger' },
    ]
    const statics: StaticLabelInput[] = [
      { id: 'site:clipped-right', anchorX: 945, anchorY: 200, halfW: 40, halfH: 10 },
      { id: 'site:clipped-top', anchorX: 480, anchorY: 30, halfW: 36, halfH: 10 },
      { id: 'site:inside', anchorX: 480, anchorY: 220, halfW: 36, halfH: 10 },
    ]

    const result = layout3DAnnotations(business, statics, { width: 960, height: 540, left: 14, right: 14, top: 56, bottom: 54 })
    // Offscreen anchor is dropped rather than dragged into view
    expect(result.business.has('fence:OFFSCREEN')).toBe(false)
    // Near-edge visible anchor is clamped safely inside [14 + 44, ...]
    const clamped = result.business.get('equip:EDGE-OK')!
    expect(clamped.x).toBeGreaterThanOrEqual(58)
    // Clipped static labels are hidden; safe interior static label stays visible
    expect(result.visibleStaticIds.has('site:clipped-right')).toBe(false)
    expect(result.visibleStaticIds.has('site:clipped-top')).toBe(false)
    expect(result.visibleStaticIds.has('site:inside')).toBe(true)
  })

  it('hides normal personnel nameplates at far zoom while always keeping risk, selected, hovered, or close-zoom names', () => {
    expect(shouldShowPersonName({ personId: 'P-1', state: 'normal', camDist: 62 })).toBe(false)
    expect(shouldShowPersonName({ personId: 'P-1', state: 'danger', camDist: 62 })).toBe(true)
    expect(shouldShowPersonName({ personId: 'P-1', state: 'warning', camDist: 62 })).toBe(true)
    expect(shouldShowPersonName({ personId: 'P-1', state: 'normal', selectedPersonId: 'P-1', camDist: 62 })).toBe(true)
    expect(shouldShowPersonName({ personId: 'P-1', state: 'normal', hoveredPersonId: 'P-1', camDist: 62 })).toBe(true)
    expect(shouldShowPersonName({ personId: 'P-1', state: 'normal', camDist: 38 })).toBe(true)
    expect(estimateTextWidth('钢筋仓库', 12)).toBeGreaterThan(estimateTextWidth('VEH-08', 11.5))
  })

  it('keeps pair distance capsules tightly anchored within PAIR_MAX_OFFSET_PX even under heavy crowding', () => {
    const business: BusinessLabelInput[] = [
      // Dense ring of higher-priority people & equipment right around the pair midpoint (480, 270)
      { id: 'person:P-1', kind: 'person', anchorX: 480, anchorY: 270, halfW: 20, halfH: 20, priority: 90, tone: 'normal' },
      { id: 'person:P-2', kind: 'person', anchorX: 460, anchorY: 252, halfW: 20, halfH: 20, priority: 89, tone: 'normal' },
      { id: 'person:P-3', kind: 'person', anchorX: 500, anchorY: 252, halfW: 20, halfH: 20, priority: 88, tone: 'normal' },
      { id: 'person:P-4', kind: 'person', anchorX: 460, anchorY: 288, halfW: 20, halfH: 20, priority: 87, tone: 'normal' },
      { id: 'person:P-5', kind: 'person', anchorX: 500, anchorY: 288, halfW: 20, halfH: 20, priority: 86, tone: 'normal' },
      { id: 'equip:CRANE-01', kind: 'equip', anchorX: 445, anchorY: 270, halfW: 48, halfH: 14, priority: 80, tone: 'warning' },
      { id: 'equip:VEH-07', kind: 'equip', anchorX: 515, anchorY: 270, halfW: 48, halfH: 14, priority: 79, tone: 'warning' },
      { id: 'equip:TIP-02', kind: 'equip', anchorX: 480, anchorY: 236, halfW: 48, halfH: 14, priority: 78, tone: 'normal' },
      { id: 'equip:VEH-08', kind: 'equip', anchorX: 480, anchorY: 304, halfW: 48, halfH: 14, priority: 77, tone: 'normal' },
      { id: 'pair:CRANE-01:VEH-07', kind: 'pair', anchorX: 480, anchorY: 270, halfW: 36, halfH: 13, priority: 71, tone: 'normal' },
      { id: 'pair:VEH-07:TIP-02', kind: 'pair', anchorX: 492, anchorY: 274, halfW: 36, halfH: 13, priority: 71, tone: 'warning' },
    ]

    const result = layout3DAnnotations(business, [], { width: 960, height: 540 })
    const p1 = result.business.get('pair:CRANE-01:VEH-07')!
    const p2 = result.business.get('pair:VEH-07:TIP-02')!
    expect(p1).toBeDefined()
    expect(p2).toBeDefined()
    expect(p1.offsetDist).toBeLessThanOrEqual(PAIR_MAX_OFFSET_PX + 0.01)
    expect(p2.offsetDist).toBeLessThanOrEqual(PAIR_MAX_OFFSET_PX + 0.01)
    // Must stay close to its connecting-line midpoint instead of flying to viewport edges
    expect(Math.hypot(p1.x - 480, p1.y - 270)).toBeLessThanOrEqual(PAIR_MAX_OFFSET_PX + 0.1)
    expect(Math.hypot(p2.x - 492, p2.y - 274)).toBeLessThanOrEqual(PAIR_MAX_OFFSET_PX + 0.1)
  })
})

describe('2.5D Three.js models, elevation gauge, and resource disposal', () => {
  function mockCanvas2D() {
    const grad = { addColorStop: vi.fn() }
    const ctx = {
      fillStyle: '',
      strokeStyle: '',
      lineWidth: 1,
      fillRect: vi.fn(),
      clearRect: vi.fn(),
      strokeRect: vi.fn(),
      beginPath: vi.fn(),
      moveTo: vi.fn(),
      lineTo: vi.fn(),
      closePath: vi.fn(),
      fill: vi.fn(),
      createLinearGradient: vi.fn(() => grad),
      createRadialGradient: vi.fn(() => grad),
    }
    return vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(ctx as unknown as CanvasRenderingContext2D)
  }

  it('builds site plan 3D groups for light & dark themes and disposes every geometry, material, and owned texture', () => {
    const ctxSpy = mockCanvas2D()
    try {
      for (const theme of ['light', 'dark'] as const) {
        const group = buildSitePlan3DGroup(theme)
        const geomSpies: Array<ReturnType<typeof vi.spyOn>> = []
        const matSpies: Array<ReturnType<typeof vi.spyOn>> = []
        const texSpies: Array<ReturnType<typeof vi.spyOn>> = []
        const seenGeom = new Set<THREE.BufferGeometry>()
        const seenMat = new Set<THREE.Material>()
        const seenTex = new Set<THREE.Texture>()

        group.traverse((child) => {
          const mesh = child as THREE.Mesh
          if (mesh.geometry && !seenGeom.has(mesh.geometry)) {
            seenGeom.add(mesh.geometry)
            geomSpies.push(vi.spyOn(mesh.geometry, 'dispose'))
          }
          const mats = Array.isArray(mesh.material) ? mesh.material : mesh.material ? [mesh.material] : []
          for (const m of mats) {
            if (!seenMat.has(m)) {
              seenMat.add(m)
              matSpies.push(vi.spyOn(m, 'dispose'))
            }
            const map = (m as THREE.MeshStandardMaterial).map
            if (map && !seenTex.has(map)) {
              seenTex.add(map)
              texSpies.push(vi.spyOn(map, 'dispose'))
            }
          }
        })

        expect(seenGeom.size).toBeGreaterThan(20)
        // 验证离屏 Canvas 程序化立面与接触阴影贴图全部生成并挂载
        expect(seenTex.size).toBeGreaterThanOrEqual(5)

        disposeObject3D(group)

        for (const spy of geomSpies) expect(spy).toHaveBeenCalledTimes(1)
        for (const spy of matSpies) expect(spy).toHaveBeenCalledTimes(1)
        for (const spy of texSpies) expect(spy).toHaveBeenCalledTimes(1)
      }
    } finally {
      ctxSpy.mockRestore()
    }
  })

  it('builds 3D truck, tipper, crane spreader, and vertical clearance gauge and disposes cleanly without touching shared textures', () => {
    const ctxSpy = mockCanvas2D()
    try {
      const people: PersonnelPoint[] = [
        { id: 'P-1', name: '李娜', team: '安全组', status: '在线', battery: 90, area: '装卸区 A', risk: '正常', state: 'normal', x: 42, y: 44 },
      ]
      const equipment: EquipmentPoint[] = [
        { id: 'CRANE-01', name: '龙门吊 01', type: 'crane', state: 'normal', x: 32.8, y: 57.6 },
        { id: 'VEH-08', name: '转运车辆 08', type: 'vehicle', state: 'danger', x: 38.4, y: 39.2 },
        { id: 'TIP-02', name: '翻箱机 02', type: 'tipper', state: 'normal', x: 41.7, y: 86.5 },
      ]
      const pairs: MapCollisionPair[] = [
        {
          id: 'VEH-08:CRANE-01',
          fromId: 'VEH-08',
          toId: 'CRANE-01',
          distance: 6.2,
          risk: '高空错层',
          state: 'mitigated',
          radarDown: false,
          hookHeight: 9.2,
          vehicleHeight: 3.6,
          verticalClearance: 5.6,
          mitigationCode: 'HEIGHT_CLEAR',
        },
      ]

      const dynamicGroup = buildDynamicEntities3DGroup({
        people,
        showPeople: true,
        equipment,
        showEquipment: true,
        collisionPairs: pairs,
        showCollision: true,
        track: [{ x: 30, y: 50, time: '10:00' }, { x: 35, y: 55, time: '10:01' }],
        trackIndex: 1,
        showTrack: true,
        theme: 'light',
      })

      let meshCount = 0
      let lineCount = 0
      const texSpies: Array<ReturnType<typeof vi.spyOn>> = []
      const seenTex = new Set<THREE.Texture>()
      dynamicGroup.traverse((obj) => {
        if ((obj as THREE.Mesh).isMesh) {
          meshCount++
          const mat = (obj as THREE.Mesh).material
          const mats = Array.isArray(mat) ? mat : mat ? [mat] : []
          for (const m of mats) {
            const map = (m as THREE.MeshStandardMaterial).map
            if (map && !seenTex.has(map)) {
              seenTex.add(map)
              texSpies.push(vi.spyOn(map, 'dispose'))
            }
          }
        }
        if ((obj as THREE.Line).isLine) lineCount++
      })
      expect(meshCount).toBeGreaterThanOrEqual(20)
      expect(lineCount).toBeGreaterThanOrEqual(10)
      expect(seenTex.size).toBeGreaterThanOrEqual(2)
      for (const tex of seenTex) {
        expect(tex.userData?.shared).toBe(true)
      }

      // P2-07: trackIndex drives in-place 3D cursor position updates without rebuilding textures
      const cursor = dynamicGroup.getObjectByName(TRACK_CURSOR_NAME)
      expect(cursor).toBeTruthy()
      const prevX = cursor!.position.x
      const prevZ = cursor!.position.z
      expect(
        updateTrackCursor3D(
          dynamicGroup,
          [{ x: 30, y: 50, time: '10:00' }, { x: 35, y: 55, time: '10:01' }],
          0,
          true,
        ),
      ).toBe(true)
      expect(cursor!.position.x).not.toBe(prevX)
      expect(cursor!.position.z).not.toBe(prevZ)

      // P2-07: shared shadowTex & spreaderTex are reused across rebuilds and NOT disposed per-frame
      const secondDynamicGroup = buildDynamicEntities3DGroup({
        people,
        showPeople: true,
        equipment,
        showEquipment: true,
        collisionPairs: pairs,
        showCollision: true,
        track: [],
        trackIndex: 0,
        showTrack: false,
        theme: 'light',
      })
      secondDynamicGroup.traverse((obj) => {
        if ((obj as THREE.Mesh).isMesh) {
          const mat = (obj as THREE.Mesh).material
          const mats = Array.isArray(mat) ? mat : mat ? [mat] : []
          for (const m of mats) {
            const map = (m as THREE.MeshStandardMaterial).map
            if (map) expect(seenTex.has(map)).toBe(true)
          }
        }
      })
      disposeObject3D(secondDynamicGroup)
      disposeObject3D(dynamicGroup)
      for (const spy of texSpies) expect(spy).not.toHaveBeenCalled()

      // Shared curtain texture on fences must NOT be disposed by disposeObject3D
      const sharedTex = new THREE.DataTexture(new Uint8Array([255, 255, 255, 255]), 1, 1)
      sharedTex.userData = { shared: true }
      const sharedDispose = vi.spyOn(sharedTex, 'dispose')

      const fence: FenceRecord = {
        id: 'FENCE-TIPPER-02',
        name: '2# 翻箱协同电子围栏',
        kind: '设备区域',
        tone: 'danger',
        dynamicActive: true,
        area: '翻箱机区',
        version: 'v1.0',
        status: '已生效',
        effectiveAt: '',
        expiresAt: '',
        teams: '',
        approver: '',
        edgeSynced: 4,
        edgeTotal: 4,
        polygon: [{ x: 41, y: 85 }, { x: 43, y: 85 }, { x: 43, y: 88 }, { x: 41, y: 88 }],
        nodes: [],
      }
      const fencesGroup = buildFences3DGroup([fence], '', 'dark', sharedTex)
      disposeObject3D(fencesGroup)
      expect(sharedDispose).not.toHaveBeenCalled()
      sharedTex.dispose()
      disposeSharedDynamicResources()
      for (const spy of texSpies) expect(spy).toHaveBeenCalledTimes(1)
    } finally {
      disposeSharedDynamicResources()
      ctxSpy.mockRestore()
    }
  })

  it('isolates dual-crane and multi-pair hookHeight/vehicleHeight mappings without cross-overwriting and clamps extreme hookY below trolley top (P2-05)', () => {
    const ctxSpy = mockCanvas2D()
    try {
      const equipment: EquipmentPoint[] = [
        { id: 'CRANE-01', name: '龙门吊 01', type: 'crane', state: 'normal', x: 25, y: 56 },
        { id: 'CRANE-02', name: '龙门吊 02', type: 'crane', state: 'warning', x: 45, y: 56 },
        { id: 'VEH-01', name: '转运车 01', type: 'vehicle', state: 'normal', x: 26, y: 40 },
        { id: 'VEH-02', name: '转运车 02', type: 'vehicle', state: 'danger', x: 46, y: 40 },
      ]
      const pairs: MapCollisionPair[] = [
        {
          id: 'CRANE-01:VEH-01',
          fromId: 'CRANE-01',
          toId: 'VEH-01',
          distance: 9.2,
          risk: '一般',
          state: 'normal',
          radarDown: false,
          hookHeight: 11.4,
          vehicleHeight: 3.7,
        },
        {
          id: 'VEH-02:CRANE-02',
          fromId: 'VEH-02',
          toId: 'CRANE-02',
          distance: 4.8,
          risk: '严重',
          state: 'danger',
          radarDown: false,
          hookHeight: 6.5,
          vehicleHeight: 4.2,
        },
        {
          // 同轨双门机配对：绝不能用 7.9 覆盖 CRANE-01(11.4) 或 CRANE-02(6.5)
          id: 'CRANE-01:CRANE-02',
          fromId: 'CRANE-01',
          toId: 'CRANE-02',
          distance: 14.0,
          risk: '一般',
          state: 'normal',
          radarDown: false,
          hookHeight: 7.9,
        },
      ]

      const { hookHeightMap, vehicleHeightMap } = resolveEquipmentElevationMaps(equipment, pairs)
      expect(hookHeightMap.get('CRANE-01')).toBe(11.4)
      expect(hookHeightMap.get('CRANE-02')).toBe(6.5)
      expect(hookHeightMap.has('VEH-01')).toBe(false)
      expect(hookHeightMap.has('VEH-02')).toBe(false)
      expect(vehicleHeightMap.get('VEH-01')).toBe(3.7)
      expect(vehicleHeightMap.get('VEH-02')).toBe(4.2)
      expect(vehicleHeightMap.has('CRANE-01')).toBe(false)
      expect(vehicleHeightMap.has('CRANE-02')).toBe(false)

      // 极端上报 hookHeight >= 14.0m 时钳制在 topY - 0.32，防止滑轮组与钢丝绳穿顶倒挂
      expect(clampCraneHookWorldY(14.5)).toBeLessThanOrEqual(MAX_CRANE_HOOK_WORLD_Y)
      expect(clampCraneHookWorldY(25.0)).toBe(CRANE_TROLLEY_TOP_Y - 0.32)

      const extremeGroup = buildDynamicEntities3DGroup({
        people: [],
        showPeople: false,
        equipment: [{ id: 'CRANE-MAX', name: '极限门吊', type: 'crane', state: 'danger', x: 30, y: 55, hookHeight: 22.0 }],
        showEquipment: true,
        collisionPairs: [],
        showCollision: false,
        track: [],
        trackIndex: 0,
        showTrack: false,
        theme: 'dark',
      })

      // 校验四根立体圆柱钢缆起点 Y > 终点 Y（始终向下垂降，零倒挂）
      let ropeMeshesChecked = 0
      extremeGroup.traverse((obj) => {
        const mesh = obj as THREE.Mesh
        if (mesh.isMesh && mesh.userData?.isCraneRope) {
          expect(Number(mesh.userData.ropeTopY)).toBeGreaterThan(Number(mesh.userData.ropeBottomY))
          expect(Number(mesh.userData.ropeTopY)).toBeLessThanOrEqual(CRANE_TROLLEY_TOP_Y)
          ropeMeshesChecked++
        }
      })
      expect(ropeMeshesChecked).toBe(4)
      disposeObject3D(extremeGroup)
    } finally {
      disposeSharedDynamicResources()
      ctxSpy.mockRestore()
    }
  })

  it('builds 3D safety workers, 3 classified vehicle subtypes with road-aligned headings, and 4 distinct equipment branches (crane/tipper/camera/device)', () => {
    const ctxSpy = mockCanvas2D()
    try {
      // 1. 车型自动分类与安全尺寸上下界校验
      expect(classifyVehicleSubtype({ id: 'VEH-01', name: '厢式转运货车 01' })).toBe('box')
      expect(classifyVehicleSubtype({ id: 'VEH-02', name: '钢筋平板半挂车 02' })).toBe('flatbed')
      expect(classifyVehicleSubtype({ id: 'VEH-03', name: '粉煤灰散装罐车 03' })).toBe('tanker')

      const clampedHuge = resolveVehicleDimensions({ id: 'V-X', name: '超长平板半挂', lengthM: 60, widthM: 12 }, 20)
      expect(clampedHuge.length).toBeLessThanOrEqual(2.12)
      expect(clampedHuge.width).toBeLessThanOrEqual(0.62)
      expect(clampedHuge.height).toBeLessThanOrEqual(0.94)

      const clampedTiny = resolveVehicleDimensions({ id: 'V-S', name: '微型货车', lengthM: 1, widthM: 0.5 }, 0.5)
      expect(clampedTiny.length).toBeGreaterThanOrEqual(1.38)
      expect(clampedTiny.width).toBeGreaterThanOrEqual(0.50)
      expect(clampedTiny.height).toBeGreaterThanOrEqual(0.68)

      // 2. 道路走向自动对齐校验（东西干道 ~0，南北筒仓通道 ~ -PI/2，斜向连接道非零倾角）
      const [ewX, ewZ] = pctToWorld(26.8, 65.11)
      expect(Math.abs(resolveVehicleHeadingRad(ewX, ewZ))).toBeLessThan(0.08)

      const [nsX, nsZ] = pctToWorld(32.78, 74.2)
      expect(Math.abs(Math.abs(resolveVehicleHeadingRad(nsX, nsZ)) - Math.PI / 2)).toBeLessThan(0.08)

      const [diagX, diagZ] = pctToWorld(54.5, 42.9)
      const diagAngle = resolveVehicleHeadingRad(diagX, diagZ)
      expect(Math.abs(diagAngle)).toBeGreaterThan(0.25)
      expect(Math.abs(diagAngle)).toBeLessThan(1.25)

      // 3. 完整动态场景：4 状态安全员小人 + 3 类分型货车 + 4 类独立设备分支
      const people: PersonnelPoint[] = [
        { id: 'P-N', name: '正常员', team: '一班', status: '在线', battery: 95, area: 'A', risk: '正常', state: 'normal', x: 28, y: 68 },
        { id: 'P-W', name: '关注员', team: '一班', status: '在线', battery: 75, area: 'A', risk: '关注', state: 'warning', x: 29, y: 68 },
        { id: 'P-D', name: '危险员', team: '一班', status: '在线', battery: 65, area: 'A', risk: '高风险', state: 'danger', x: 30, y: 68 },
        { id: 'P-O', name: '离线员', team: '一班', status: '离线', battery: 12, area: 'A', risk: '正常', state: 'offline', x: 31, y: 68 },
      ]
      const equipment: EquipmentPoint[] = [
        { id: 'VEH-BOX', name: '厢式货车 01', type: 'vehicle', state: 'normal', x: 26.8, y: 65.11, lengthM: 9.6, widthM: 2.5 },
        { id: 'VEH-FLAT', name: '钢筋平板半挂车 02', type: 'vehicle', state: 'warning', x: 32.4, y: 65.11, lengthM: 13.5, widthM: 2.55 },
        { id: 'VEH-TANK', name: '粉煤灰散装罐车 03', type: 'vehicle', state: 'danger', x: 32.78, y: 74.2, lengthM: 11.2, widthM: 2.55 },
        { id: 'CRANE-02', name: '散料门吊', type: 'crane', state: 'warning', x: 39.06, y: 87.8, hookHeight: 7.4 },
        { id: 'TIP-02', name: '2# 翻箱机', type: 'tipper', state: 'normal', x: 42.8, y: 86.5 },
        { id: 'CAM-01', name: '高清云台相机', type: 'camera', state: 'normal', x: 45.1, y: 84.6 },
        { id: 'DEV-01', name: '联锁控制柜', type: 'device', state: 'warning', x: 46.4, y: 86.8 },
      ]

      const dynamicGroup = buildDynamicEntities3DGroup({
        people,
        showPeople: true,
        equipment,
        showEquipment: true,
        collisionPairs: [],
        showCollision: false,
        track: [],
        trackIndex: 0,
        showTrack: false,
        theme: 'dark',
      })

      // 校验每个实体都挂载正确的 personId / equipmentId 及专属 modelKind/vehicleSubtype
      for (const p of people) {
        const node = dynamicGroup.getObjectByName(`person-3d-${p.id}`)
        expect(node).toBeTruthy()
        expect(node!.userData.personId).toBe(p.id)
        expect(node!.userData.modelKind).toBe('person')
        let meshes = 0
        node!.traverse((c) => { if ((c as THREE.Mesh).isMesh) meshes++ })
        expect(meshes).toBeGreaterThanOrEqual(14)
      }

      const boxNode = dynamicGroup.getObjectByName('vehicle-3d-VEH-BOX')!
      const flatNode = dynamicGroup.getObjectByName('vehicle-3d-VEH-FLAT')!
      const tankNode = dynamicGroup.getObjectByName('vehicle-3d-VEH-TANK')!
      expect(boxNode.userData).toMatchObject({ equipmentId: 'VEH-BOX', modelKind: 'vehicle', vehicleSubtype: 'box' })
      expect(flatNode.userData).toMatchObject({ equipmentId: 'VEH-FLAT', modelKind: 'vehicle', vehicleSubtype: 'flatbed' })
      expect(tankNode.userData).toMatchObject({ equipmentId: 'VEH-TANK', modelKind: 'vehicle', vehicleSubtype: 'tanker' })
      // 罐车位于南北道路，旋转角明显区别于东西向主干道货车
      expect(Math.abs(tankNode.rotation.y - boxNode.rotation.y)).toBeGreaterThan(1.0)

      const craneNode = dynamicGroup.getObjectByName('crane-3d-CRANE-02')!
      const tipperNode = dynamicGroup.getObjectByName('tipper-3d-TIP-02')!
      const cameraNode = dynamicGroup.getObjectByName('camera-3d-CAM-01')!
      const deviceNode = dynamicGroup.getObjectByName('device-3d-DEV-01')!
      expect(craneNode.userData).toMatchObject({ equipmentId: 'CRANE-02', modelKind: 'crane' })
      expect(tipperNode.userData).toMatchObject({ equipmentId: 'TIP-02', modelKind: 'tipper' })
      expect(cameraNode.userData).toMatchObject({ equipmentId: 'CAM-01', modelKind: 'camera' })
      expect(deviceNode.userData).toMatchObject({ equipmentId: 'DEV-01', modelKind: 'device' })

      // 4. 共享 Geometry / Material / Texture 在 disposeObject3D 中零误删，并在 disposeSharedDynamicResources 中集中释放
      const sharedGeomSpies: Array<ReturnType<typeof vi.spyOn>> = []
      const sharedMatSpies: Array<ReturnType<typeof vi.spyOn>> = []
      const sharedTexSpies: Array<ReturnType<typeof vi.spyOn>> = []
      const seenG = new Set<THREE.BufferGeometry>()
      const seenM = new Set<THREE.Material>()
      const seenT = new Set<THREE.Texture>()

      dynamicGroup.traverse((child) => {
        const mesh = child as THREE.Mesh
        if (mesh.geometry?.userData?.shared && !seenG.has(mesh.geometry)) {
          seenG.add(mesh.geometry)
          sharedGeomSpies.push(vi.spyOn(mesh.geometry, 'dispose'))
        }
        const mats = Array.isArray(mesh.material) ? mesh.material : mesh.material ? [mesh.material] : []
        for (const m of mats) {
          if (m.userData?.shared && !seenM.has(m)) {
            seenM.add(m)
            sharedMatSpies.push(vi.spyOn(m, 'dispose'))
          }
          const map = (m as THREE.MeshStandardMaterial).map
          if (map?.userData?.shared && !seenT.has(map)) {
            seenT.add(map)
            sharedTexSpies.push(vi.spyOn(map, 'dispose'))
          }
        }
      })

      expect(seenG.size).toBeGreaterThanOrEqual(8)
      expect(seenM.size).toBeGreaterThanOrEqual(15)
      expect(seenT.size).toBeGreaterThanOrEqual(4)

      disposeObject3D(dynamicGroup)
      for (const spy of sharedGeomSpies) expect(spy).not.toHaveBeenCalled()
      for (const spy of sharedMatSpies) expect(spy).not.toHaveBeenCalled()
      for (const spy of sharedTexSpies) expect(spy).not.toHaveBeenCalled()

      disposeSharedDynamicResources()
      for (const spy of sharedGeomSpies) expect(spy).toHaveBeenCalledTimes(1)
      for (const spy of sharedMatSpies) expect(spy).toHaveBeenCalledTimes(1)
      for (const spy of sharedTexSpies) expect(spy).toHaveBeenCalledTimes(1)
    } finally {
      disposeSharedDynamicResources()
      ctxSpy.mockRestore()
    }
  })

  it('marks decorative meshes (Contact AO, fovSector, crane spot, rings) and lines as noPick while keeping 3D entities and person-hit-vol pickable (P2-01)', () => {
    const ctxSpy = mockCanvas2D()
    try {
      const dynamicGroup = buildDynamicEntities3DGroup({
        people: [
          { id: 'P-1', name: '安全员', team: '一班', status: '在线', battery: 90, area: 'A', risk: '正常', state: 'normal', x: 30, y: 60 },
        ],
        showPeople: true,
        equipment: [
          { id: 'CAM-1', name: '摄像头', type: 'camera', state: 'normal', x: 40, y: 60 },
          { id: 'CRANE-1', name: '门吊', type: 'crane', state: 'normal', x: 50, y: 60, hookHeight: 11.0 },
          { id: 'VEH-1', name: '厢式货车', type: 'vehicle', state: 'danger', x: 60, y: 60 },
        ],
        showEquipment: true,
        collisionPairs: [],
        showCollision: false,
        track: [],
        trackIndex: 0,
        showTrack: false,
        theme: 'light',
      })
      dynamicGroup.updateMatrixWorld(true)

      const raycaster = new THREE.Raycaster()
      const down = new THREE.Vector3(0, -1, 0)

      // 1. Camera fovSector and lines must be marked noPick and return 0 raycaster hits
      const cam = dynamicGroup.getObjectByName('camera-3d-CAM-1')!
      let camNoPickCount = 0
      cam.traverse((obj) => {
        if ((obj as THREE.Line).isLine) expect(obj.userData?.noPick).toBe(true)
        if ((obj as THREE.Mesh).isMesh && obj.userData?.noPick) camNoPickCount++
      })
      expect(camNoPickCount).toBeGreaterThanOrEqual(2) // Contact AO + fovSector
      const camPos = new THREE.Vector3()
      cam.getWorldPosition(camPos)
      raycaster.set(new THREE.Vector3(camPos.x + 0.43 + 1.5, 5, camPos.z + 0.5), down)
      expect(raycaster.intersectObject(cam, true)).toHaveLength(0)

      // 2. Crane ground spot ring and plumb line must be marked noPick and return 0 raycaster hits when aiming at ring edge
      const crane = dynamicGroup.getObjectByName('crane-3d-CRANE-1')!
      const spotMesh = crane.children.find((c) => (c as THREE.Mesh).isMesh && c.userData?.noPick)!
      expect(spotMesh).toBeTruthy()
      const spotPos = new THREE.Vector3()
      spotMesh.getWorldPosition(spotPos)
      raycaster.set(new THREE.Vector3(spotPos.x + 0.43, 0.5, spotPos.z), down)
      expect(raycaster.intersectObject(crane, true)).toHaveLength(0)

      // 3. Person Contact AO + rings are noPick, while person-hit-vol and body meshes remain pickable
      const person = dynamicGroup.getObjectByName('person-3d-P-1')!
      const personPos = new THREE.Vector3()
      person.getWorldPosition(personPos)
      raycaster.set(new THREE.Vector3(personPos.x, 2, personPos.z), down)
      const personHits = raycaster.intersectObject(person, true)
      expect(personHits.length).toBeGreaterThan(0)
      expect(personHits.every((h) => !h.object.userData?.noPick)).toBe(true)

      // 4. Vehicle halo line and Contact AO are noPick
      const veh = dynamicGroup.getObjectByName('vehicle-3d-VEH-1')!
      veh.traverse((obj) => {
        if ((obj as THREE.Line).isLine) expect(obj.userData?.noPick).toBe(true)
      })

      disposeObject3D(dynamicGroup)
    } finally {
      disposeSharedDynamicResources()
      ctxSpy.mockRestore()
    }
  })
})
