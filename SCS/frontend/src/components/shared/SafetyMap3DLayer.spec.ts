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

import SafetyMap3DLayer from './SafetyMap3DLayer.vue'
import { disposeSharedDynamicTextures } from './map3d/textures3d'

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
    disposeSharedDynamicTextures()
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
})
