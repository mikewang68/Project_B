import { mount } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'

const { renderSpy, disposeSpy, controlsUpdateSpy } = vi.hoisted(() => ({
  renderSpy: vi.fn(),
  disposeSpy: vi.fn(),
  controlsUpdateSpy: vi.fn(() => false),
}))

vi.mock('three', async (importOriginal) => {
  const actual = await importOriginal<typeof import('three')>()
  class MockWebGLRenderer {
    shadowMap = { enabled: false, type: 0 }
    toneMapping = 0
    toneMappingExposure = 1
    setPixelRatio = vi.fn()
    setSize = vi.fn()
    render = renderSpy
    dispose = disposeSpy
  }
  return {
    ...actual,
    WebGLRenderer: MockWebGLRenderer,
  }
})

vi.mock('three/examples/jsm/controls/OrbitControls.js', async () => {
  const THREE = await import('three')
  class MockOrbitControls {
    private cam: InstanceType<typeof THREE.PerspectiveCamera>
    target = new THREE.Vector3()
    enableDamping = false
    dampingFactor = 0
    screenSpacePanning = false
    mouseButtons = {}
    minDistance = 6
    maxDistance = 170
    minPolarAngle = 0
    maxPolarAngle = Math.PI / 2
    rotateSpeed = 1
    panSpeed = 1
    addEventListener = vi.fn()
    dispose = vi.fn()

    constructor(camera: InstanceType<typeof THREE.PerspectiveCamera>) {
      this.cam = camera
    }

    update = () => {
      this.cam.lookAt(this.target)
      return controlsUpdateSpy()
    }
  }
  return { OrbitControls: MockOrbitControls }
})

import * as THREE from 'three'
import SafetyMap3DLayer from './SafetyMap3DLayer.vue'
import { disposeSharedDynamicResources } from './map3d/fence3dBuilder'
import type { FenceRecord } from '@/types/fence'

const people: PersonnelPoint[] = [
  { id: 'P-1001', name: '张明远', team: '装卸一班', status: '在线', battery: 92, area: '钢筋库', risk: '正常', state: 'normal', x: 35.2, y: 54.5 },
  { id: 'P-1002', name: '李建华', team: '装卸二班', status: '在线', battery: 86, area: '翻箱区', risk: '正常', state: 'normal', x: 37.0, y: 56.8 },
  { id: 'P-1003', name: '王志强', team: '巡检班', status: '在线', battery: 78, area: '筒仓区', risk: '正常', state: 'normal', x: 40.5, y: 60.2 },
]

const equipment: EquipmentPoint[] = [
  { id: 'CRANE-01', name: '龙门吊 01', type: 'crane', state: 'normal', x: 32.9, y: 57.6 },
  { id: 'VEH-07', name: '转运车辆 07', type: 'vehicle', state: 'warning', x: 38.4, y: 56.0 },
  { id: 'TIP-02', name: '翻箱机 02', type: 'tipper', state: 'normal', x: 41.7, y: 64.5 },
]

const collisionPairs: MapCollisionPair[] = [
  {
    id: 'CRANE-01:VEH-07',
    fromId: 'CRANE-01',
    toId: 'VEH-07',
    distance: 12.6,
    risk: '安全',
    state: 'normal',
    radarDown: false,
    live: true,
  },
  {
    id: 'VEH-07:TIP-02',
    fromId: 'VEH-07',
    toId: 'TIP-02',
    distance: 14.0,
    risk: '预警',
    state: 'warning',
    radarDown: false,
    live: true,
  },
]

describe('SafetyMap3DLayer', () => {
  let rafCallback: FrameRequestCallback | null = null
  let ctxSpy: { mockRestore: () => void } | null = null

  beforeEach(() => {
    renderSpy.mockClear()
    disposeSpy.mockClear()
    controlsUpdateSpy.mockClear()
    rafCallback = null

    vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
      rafCallback = cb
      return 1
    })
    vi.spyOn(window, 'cancelAnimationFrame').mockImplementation(() => {})
    vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(960)
    vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockReturnValue(540)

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
    ctxSpy = vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(ctx as unknown as CanvasRenderingContext2D)
  })

  afterEach(() => {
    disposeSharedDynamicResources()
    ctxSpy?.mockRestore()
    vi.restoreAllMocks()
  })

  async function flushRaf() {
    if (rafCallback) {
      const cb = rafCallback
      rafCallback = null
      cb(performance.now())
    }
    await nextTick()
  }

  function snapshotCoords(wrapper: VueWrapper, selector: string) {
    return wrapper.findAll(selector).map((el) => {
      const htmlEl = el.element as HTMLElement
      return {
        text: el.text().trim(),
        left: htmlEl.style.left,
        top: htmlEl.style.top,
      }
    })
  }

  it('keeps distance capsules, equipment badges, site labels, and pins at 100% identical coordinates when hovering different people', async () => {
    const wrapper = mount(SafetyMap3DLayer, {
      props: {
        people,
        equipment,
        collisionPairs,
        fences: [],
        track: [],
        trackIndex: 0,
      },
      global: { stubs: { ElIcon: true } },
    })

    await flushRaf()

    const initialPairs = snapshotCoords(wrapper, '.map3d-pair-pill')
    const initialEquip = snapshotCoords(wrapper, '.map3d-equip-pin')
    const initialLabels = snapshotCoords(wrapper, '.map3d-site-label')
    const initialPeople = wrapper.findAll('.map3d-person-pin').map((el) => ({
      aria: el.attributes('aria-label'),
      left: (el.element as HTMLElement).style.left,
      top: (el.element as HTMLElement).style.top,
    }))

    expect(initialPairs.length).toBe(2)
    expect(initialEquip.length).toBe(3)
    expect(initialPeople.length).toBe(3)
    // At default far camera distance, normal people do not show persistent nameplates
    expect(wrapper.findAll('.map3d-pin-name')).toHaveLength(0)

    const pins = wrapper.findAll('.map3d-person-pin')

    // Hover person 1 -> hover overlay nameplate appears, zero layout shift even after RAF tick
    await pins[0]!.trigger('mouseenter')
    await flushRaf()
    expect(pins[0]!.classes()).toContain('is-hovered')
    expect(pins[0]!.get('.map3d-pin-name').text()).toBe('张明远')
    expect(pins[0]!.get('.map3d-pin-name').classes()).toContain('is-hover-overlay')
    expect(snapshotCoords(wrapper, '.map3d-pair-pill')).toEqual(initialPairs)
    expect(snapshotCoords(wrapper, '.map3d-equip-pin')).toEqual(initialEquip)
    expect(snapshotCoords(wrapper, '.map3d-site-label')).toEqual(initialLabels)

    // Even if a projection pass is forced while hovered, layout box of hovered person stays invariant (0 px shift)
    await wrapper.setProps({ showOverlay: true })
    await flushRaf()
    expect(snapshotCoords(wrapper, '.map3d-pair-pill')).toEqual(initialPairs)
    expect(snapshotCoords(wrapper, '.map3d-equip-pin')).toEqual(initialEquip)
    expect(snapshotCoords(wrapper, '.map3d-site-label')).toEqual(initialLabels)

    // Move hover from person 1 to person 2 -> zero shift across all markers
    await pins[0]!.trigger('mouseleave')
    await pins[1]!.trigger('mouseenter')
    await flushRaf()
    expect(wrapper.findAll('.map3d-pin-name')).toHaveLength(1)
    expect(pins[1]!.get('.map3d-pin-name').text()).toBe('李建华')
    expect(snapshotCoords(wrapper, '.map3d-pair-pill')).toEqual(initialPairs)
    expect(snapshotCoords(wrapper, '.map3d-equip-pin')).toEqual(initialEquip)
    expect(snapshotCoords(wrapper, '.map3d-site-label')).toEqual(initialLabels)

    // Leave person 2 -> hover nameplate disappears, coordinates remain 100% identical
    await pins[1]!.trigger('mouseleave')
    await flushRaf()
    expect(wrapper.findAll('.map3d-pin-name')).toHaveLength(0)
    expect(snapshotCoords(wrapper, '.map3d-pair-pill')).toEqual(initialPairs)
    expect(snapshotCoords(wrapper, '.map3d-equip-pin')).toEqual(initialEquip)
    expect(snapshotCoords(wrapper, '.map3d-site-label')).toEqual(initialLabels)
    const finalPeople = wrapper.findAll('.map3d-person-pin').map((el) => ({
      aria: el.attributes('aria-label'),
      left: (el.element as HTMLElement).style.left,
      top: (el.element as HTMLElement).style.top,
    }))
    expect(finalPeople).toEqual(initialPeople)

    wrapper.unmount()
  })

  it('adds translate="no" and notranslate to 2.5D overlay and capsules and renders single m unit without 米 duplication', async () => {
    const wrapper = mount(SafetyMap3DLayer, {
      props: {
        people,
        equipment,
        collisionPairs,
        fences: [],
        track: [],
        trackIndex: 0,
      },
      global: { stubs: { ElIcon: true } },
    })

    await flushRaf()

    const overlay = wrapper.get('.map3d-overlay')
    expect(overlay.attributes('translate')).toBe('no')
    expect(overlay.classes()).toContain('notranslate')

    const pairPills = wrapper.findAll('.map3d-pair-pill')
    expect(pairPills).toHaveLength(2)
    for (const pill of pairPills) {
      expect(pill.attributes('translate')).toBe('no')
      expect(pill.classes()).toContain('notranslate')
      const text = pill.text().trim()
      expect(text).toMatch(/^\d+\.\dm$/)
      expect(text).not.toContain('米')
    }
    expect(pairPills.map((p) => p.text().trim()).sort()).toEqual(['12.6m', '14.0m'])

    for (const equip of wrapper.findAll('.map3d-equip-pin')) {
      expect(equip.attributes('translate')).toBe('no')
      expect(equip.classes()).toContain('notranslate')
    }
    for (const person of wrapper.findAll('.map3d-person-pin')) {
      expect(person.attributes('translate')).toBe('no')
      expect(person.classes()).toContain('notranslate')
    }

    wrapper.unmount()
  })

  it('picks 3D person and equipment meshes directly via raycaster before falling back to fences or clearSelection', async () => {
    const testFence: FenceRecord = {
      id: 'FENCE-TIP-02',
      name: '2# 翻箱协同电子围栏',
      kind: '设备区域',
      tone: 'danger',
      dynamicActive: true,
      area: '翻箱区',
      version: 'v1',
      status: '已生效',
      effectiveAt: '',
      expiresAt: '',
      teams: '',
      approver: '',
      edgeSynced: 1,
      edgeTotal: 1,
      polygon: [{ x: 40, y: 63 }, { x: 43, y: 63 }, { x: 43, y: 66 }, { x: 40, y: 66 }],
      nodes: [],
    }
    const wrapper = mount(SafetyMap3DLayer, {
      props: {
        people,
        equipment: [
          ...equipment,
          { id: 'CAM-01', name: '云台摄像头 01', type: 'camera', state: 'normal', x: 45, y: 62 },
          { id: 'DEV-01', name: '工业控制柜 01', type: 'device', state: 'warning', x: 46, y: 64 },
        ],
        collisionPairs,
        fences: [testFence],
        track: [],
        trackIndex: 0,
      },
      global: { stubs: { ElIcon: true } },
    })

    await flushRaf()

    const canvas = wrapper.get('.map3d-canvas')
    vi.spyOn(canvas.element, 'getBoundingClientRect').mockReturnValue({
      left: 0, top: 0, width: 960, height: 540, right: 960, bottom: 540, x: 0, y: 0, toJSON: () => ({}),
    } as DOMRect)

    const clickCanvas = async () => {
      await canvas.trigger('pointerdown', { clientX: 480, clientY: 270, button: 0 })
      await canvas.trigger('pointerup', { clientX: 480, clientY: 270, button: 0 })
    }

    // 1. 命中 3D 人员子网格（需向上递归到 personGroup.userData.personId，跳过 noPick 装饰网格）-> 优先触发 selectPerson
    const intersectSpy = vi.spyOn(THREE.Raycaster.prototype, 'intersectObjects').mockImplementation((objects, recursive) => {
      if (recursive) {
        const personGroup = objects.find((o) => o.userData?.personId === 'P-1002')
        const childMesh = personGroup?.children.find((c) => (c as THREE.Mesh).isMesh && !c.userData?.noPick)
        return childMesh ? [{ distance: 5, point: new THREE.Vector3(), object: childMesh }] : []
      }
      return []
    })
    await clickCanvas()
    expect(wrapper.emitted('selectPerson')?.[0]?.[0]).toMatchObject({ id: 'P-1002', name: '李建华' })

    // 2. 命中 3D 设备子网格（camera / device / vehicle 向上递归到 userData.equipmentId）-> 触发 selectEquipment
    intersectSpy.mockImplementation((objects, recursive) => {
      if (recursive) {
        const eqGroup = objects.find((o) => o.userData?.equipmentId === 'DEV-01')
        const childMesh = eqGroup?.children.find((c) => (c as THREE.Mesh).isMesh && !c.userData?.noPick)
        return childMesh ? [{ distance: 6, point: new THREE.Vector3(), object: childMesh }] : []
      }
      return []
    })
    await clickCanvas()
    expect(wrapper.emitted('selectEquipment')?.[0]?.[0]).toMatchObject({ id: 'DEV-01', type: 'device' })

    // 2b. 命中列表中线条与 noPick 装饰网格排在前面时，必须跳过它们继续命中后方真实实体（P2-01）
    intersectSpy.mockImplementation((objects, recursive) => {
      if (recursive) {
        const camGroup = objects.find((o) => o.userData?.equipmentId === 'CAM-01')
        const camLine = camGroup?.children.find((c) => (c as THREE.Line).isLine)
        const camNoPick = camGroup?.children.find((c) => (c as THREE.Mesh).isMesh && c.userData?.noPick)
        const personGroup = objects.find((o) => o.userData?.personId === 'P-1001')
        const personMesh = personGroup?.children.find((c) => (c as THREE.Mesh).isMesh && !c.userData?.noPick)
        const hits: THREE.Intersection[] = []
        if (camLine) hits.push({ distance: 2, point: new THREE.Vector3(), object: camLine })
        if (camNoPick) hits.push({ distance: 3, point: new THREE.Vector3(), object: camNoPick })
        if (personMesh) hits.push({ distance: 6, point: new THREE.Vector3(), object: personMesh })
        return hits
      }
      return []
    })
    await clickCanvas()
    expect(wrapper.emitted('selectPerson')?.[1]?.[0]).toMatchObject({ id: 'P-1001', name: '张明远' })

    // 3. 未命中动态实体时回退拾取电子围栏 -> 触发 selectFence
    intersectSpy.mockImplementation((objects, recursive) => {
      if (recursive) return []
      const fenceMesh = objects.find((o) => o.userData?.fenceId === 'FENCE-TIP-02')
      return fenceMesh ? [{ distance: 12, point: new THREE.Vector3(), object: fenceMesh }] : []
    })
    await clickCanvas()
    expect(wrapper.emitted('selectFence')?.[0]?.[0]).toMatchObject({ id: 'FENCE-TIP-02' })

    // 4. 空白地面单击 -> 触发 clearSelection
    intersectSpy.mockReturnValue([])
    await clickCanvas()
    expect(wrapper.emitted('clearSelection')).toHaveLength(1)

    wrapper.unmount()
  })

  it('ignores camera fovSector, crane ground spot, Contact AO, and Line hits via real THREE.Raycaster so people and fences behind them remain pickable (P2-01)', async () => {
    const coverFence: FenceRecord = {
      id: 'FENCE-COVER-FOV',
      name: '摄像头视场下覆盖围栏',
      kind: '危险区域',
      tone: 'danger',
      dynamicActive: false,
      area: '装卸区',
      version: 'v1',
      status: '已生效',
      effectiveAt: '',
      expiresAt: '',
      teams: '',
      approver: '',
      edgeSynced: 4,
      edgeTotal: 4,
      polygon: [{ x: 38, y: 50 }, { x: 52, y: 50 }, { x: 52, y: 66 }, { x: 38, y: 66 }],
      nodes: [],
    }
    const camEq: EquipmentPoint = { id: 'CAM-FOV', name: '视场摄像头', type: 'camera', state: 'normal', x: 42.0, y: 56.0 }
    const craneEq: EquipmentPoint = { id: 'CRANE-SPOT', name: '光斑门吊', type: 'crane', state: 'normal', x: 48.0, y: 58.0, hookHeight: 11.5 }
    const personInFov: PersonnelPoint = {
      id: 'P-FOV', name: '视场内人员', team: '巡检班', status: '在线', battery: 88, area: '装卸区', risk: '正常', state: 'normal',
      // 站在 CAM-FOV 的扇形视场内部（camera 向 +X/+Z 展开 2.15 世界单位）
      x: 43.3, y: 56.6,
    }

    const wrapper = mount(SafetyMap3DLayer, {
      props: {
        people: [personInFov],
        equipment: [camEq, craneEq],
        collisionPairs: [],
        fences: [coverFence],
        track: [],
        trackIndex: 0,
      },
      global: { stubs: { ElIcon: true } },
    })

    await flushRaf()
    const [realScene, realCamera] = renderSpy.mock.calls.at(-1) as [THREE.Scene, THREE.PerspectiveCamera]
    realScene.updateMatrixWorld(true)
    realCamera.updateMatrixWorld(true)

    const canvas = wrapper.get('.map3d-canvas')
    vi.spyOn(canvas.element, 'getBoundingClientRect').mockReturnValue({
      left: 0, top: 0, width: 960, height: 540, right: 960, bottom: 540, x: 0, y: 0, toJSON: () => ({}),
    } as DOMRect)

    const clickWorldPoint = async (worldPos: THREE.Vector3) => {
      const projected = worldPos.clone().project(realCamera)
      const clientX = (projected.x * 0.5 + 0.5) * 960
      const clientY = (-projected.y * 0.5 + 0.5) * 540
      await canvas.trigger('pointerdown', { clientX, clientY, button: 0 })
      await canvas.trigger('pointerup', { clientX, clientY, button: 0 })
    }

    // 1. 点击站在摄像头 fovSector 内的 3D 安全员躯干 -> 真实 Raycaster 跳过 fovSector，准确命中人员
    const personGroup = realScene.getObjectByName('person-3d-P-FOV')!
    const personWorld = new THREE.Vector3()
    personGroup.getWorldPosition(personWorld)
    await clickWorldPoint(new THREE.Vector3(personWorld.x, 0.36, personWorld.z))
    expect(wrapper.emitted('selectPerson')?.[0]?.[0]).toMatchObject({ id: 'P-FOV' })
    expect(wrapper.emitted('selectEquipment')).toBeUndefined()

    // 2. 点击摄像头 fovSector 扇区远端空地（其下为电子围栏）-> 真实 Raycaster 忽略 fovSector 与视野线，准确回落拾取围栏
    const camGroup = realScene.getObjectByName('camera-3d-CAM-FOV')!
    const camWorld = new THREE.Vector3()
    camGroup.getWorldPosition(camWorld)
    // fovSector 中心位于 headX=+0.43，沿 yaw=+0.35 展开半径 2.15；取半径 1.85 处远离立杆与人员
    const fovSample = new THREE.Vector3(
      camWorld.x + 0.43 + Math.cos(0.35) * 1.85,
      0.072,
      camWorld.z + Math.sin(0.35) * 1.85,
    )
    await clickWorldPoint(fovSample)
    expect(wrapper.emitted('selectFence')?.[0]?.[0]).toMatchObject({ id: 'FENCE-COVER-FOV' })
    expect(wrapper.emitted('selectEquipment')).toBeUndefined()

    // 3. 点击龙门吊地面光斑 spotGeom（其下为围栏，吊具在高空）-> 真实 Raycaster 忽略光斑与垂准虚线，准确拾取围栏
    const craneGroup = realScene.getObjectByName('crane-3d-CRANE-SPOT')!
    const spotMesh = craneGroup.children.find((c) => (c as THREE.Mesh).isMesh && c.userData?.noPick)!
    const spotWorld = new THREE.Vector3()
    spotMesh.getWorldPosition(spotWorld)
    await clickWorldPoint(new THREE.Vector3(spotWorld.x + 0.42, 0.088, spotWorld.z))
    expect(wrapper.emitted('selectFence')).toHaveLength(2)
    expect(wrapper.emitted('selectEquipment')).toBeUndefined()

    wrapper.unmount()
  })
})
