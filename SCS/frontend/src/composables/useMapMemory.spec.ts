import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import { computed, nextTick, reactive, shallowRef } from 'vue'
import { routeLocationKey } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mapAreas } from '@/adapters/mapSearch'
import { sitePlan } from '@/generated/sitePlan'
import { useAuthStore } from '@/stores/auth'
import type { CurrentUser } from '@/types/auth'
import type { MapLocation } from '@/types/mapLocation'
import { useMapMemory } from './useMapMemory'
import { useMapTools } from './useMapTools'
import { useMapViewport } from './useMapViewport'

const user: CurrentUser = {
  id: 'account-private', name: '保密姓名', team: '班组', shift: 'day', role: 'operator', online: true,
  permissions: ['safety:home:map:view', 'safety:person:map:view'], authorizationVersion: 'v1', csrfToken: 'secret-token',
}
const overview = { zoom: 1, x: 0.5, y: 0.5 }
const manual = { zoom: 4, x: 0.35, y: 0.75 }
const area = mapAreas[0]!.id
const alert: MapLocation = { key: 'private-alert', label: '告警信息', points: [{ x: 80, y: 40 }] }
const unmounts = new Set<() => void>()
let pinia: Pinia

function render(options: { standalone?: boolean; noPinia?: boolean; location?: MapLocation } = {}) {
  const route = reactive({ name: 'overview', path: '/overview', query: { search: '敏感搜索词' } })
  const areaCode = shallowRef('')
  const location = shallowRef(options.location)
  let viewport!: ReturnType<typeof useMapViewport>
  let tools!: ReturnType<typeof useMapTools>
  const wrapper = mount({
    setup() {
      viewport = useMapViewport(shallowRef(null))
      tools = useMapTools(viewport, computed(() => undefined), () => location.value)
      useMapMemory(viewport, tools.layers, areaCode, () => !!tools.highlight.value || tools.following.value || tools.measuring.value)
      return () => null
    },
  }, { global: {
    plugins: options.noPinia ? [] : [pinia],
    provide: options.standalone ? {} : { [routeLocationKey]: route },
  } })
  viewport.size.value = { width: 1330, height: 420 }
  function unmount() {
    wrapper.unmount()
    unmounts.delete(unmount)
  }
  unmounts.add(unmount)
  return { viewport, tools, areaCode, location, route, unmount }
}

function saveManual() {
  const map = render()
  map.viewport.restore(manual)
  map.tools.toggleLayer('labels')
  map.areaCode.value = area
  map.unmount()
  const key = window.localStorage.key(0)!
  return { key, raw: window.localStorage.getItem(key)! }
}

beforeEach(() => {
  vi.useFakeTimers()
  pinia = createPinia()
  useAuthStore(pinia).user = { ...user }
})
afterEach(() => {
  for (const unmount of unmounts) unmount()
  vi.restoreAllMocks()
  vi.useRealTimers()
  window.localStorage.clear()
  setActivePinia(undefined)
})

describe('useMapMemory', () => {
  it('debounces dragging, flushes on pagehide and unmount, and restores only approved fields', () => {
    const writes = vi.spyOn(Storage.prototype, 'setItem')
    const map = render()
    map.viewport.step(4)
    for (let x = 30; x <= 35; x++) {
      map.viewport.center({ x, y: 75 })
      vi.advanceTimersByTime(100)
    }
    expect(writes).not.toHaveBeenCalled()
    vi.advanceTimersByTime(300)
    expect(writes).toHaveBeenCalledTimes(1)
    map.tools.toggleLayer('labels')
    window.dispatchEvent(new Event('pagehide'))
    expect(writes).toHaveBeenCalledTimes(2)
    map.areaCode.value = area
    map.areaCode.value = 'private-person'
    map.unmount()
    vi.runAllTimers()
    expect(writes).toHaveBeenCalledTimes(3)
    const [key, raw] = writes.mock.calls[2]!
    expect(key + raw).not.toMatch(/account-private|保密姓名|secret-token|敏感搜索词|private-person|safety:home/)
    expect(JSON.parse(raw)).toEqual({ ...manual, coordinateVersion: sitePlan.coordinateVersion, scope: expect.any(String),
      layers: { people: true, equipment: true, collision: true, fences: true, railTracks: false, risks: true, labels: false, track: true, minimap: true }, areaCode: area })
    const restored = render()
    expect(restored.viewport.view.value).toEqual(manual)
    expect(restored.tools.layers.labels).toBe(false)
    expect(restored.areaCode.value).toBe(area)
    restored.areaCode.value = ''
    restored.unmount()
    expect(render().areaCode.value).toBe('')
  })

  it('keeps a six-layer view and persists subsequent changes to the CAD risk layer', () => {
    const first = render()
    first.viewport.restore(manual)
    first.tools.toggleLayer('labels')
    first.unmount()
    const key = localStorage.key(0)!
    const old = JSON.parse(localStorage.getItem(key)!)
    delete old.layers.risks
    localStorage.setItem(key, JSON.stringify(old))
    const restored = render()
    expect(restored.viewport.view.value).toEqual(manual)
    expect(restored.tools.layers).toMatchObject({ risks: true, labels: false })
    restored.tools.toggleLayer('risks')
    restored.unmount()
    expect(render().tools.layers.risks).toBe(false)
  })

  it('isolates account and route during pending writes and ignores same-scope token refresh', () => {
    const auth = useAuthStore(pinia)
    const map = render()
    map.viewport.restore(manual)
    map.tools.toggleLayer('track')
    map.areaCode.value = area
    auth.user = { ...user, csrfToken: 'rotated', permissions: [...user.permissions!].reverse() }
    expect(window.localStorage.length).toBe(0)
    expect(map.viewport.view.value).toEqual(manual)
    auth.user = { ...user, id: 'other' }
    expect(map.viewport.view.value).toEqual(overview)
    expect(map.tools.layers.track).toBe(true)
    expect(map.areaCode.value).toBe('')
    map.viewport.step(2)
    auth.user = { ...user }
    expect(map.viewport.view.value).toEqual(manual)
    map.route.path = '/people'
    map.route.name = 'people'
    expect(map.viewport.view.value).toEqual(overview)
    map.viewport.step(3)
    map.route.name = 'overview'
    map.route.path = '/overview'
    expect(map.viewport.view.value).toEqual(manual)
    auth.user = { ...user, id: 'other' }
    expect(map.viewport.zoom.value).toBe(2)
    expect(window.localStorage.length).toBe(3)
  })

  it('drops stale permission scopes, resets on logout and never writes anonymous map state', () => {
    saveManual()
    const auth = useAuthStore(pinia)
    const map = render()
    auth.user = { ...user, authorizationVersion: 'v2' }
    expect(map.viewport.view.value).toEqual(overview)
    expect(window.localStorage.length).toBe(0)
    map.viewport.step(3)
    auth.user = { ...user, permissions: [] }
    expect(map.viewport.view.value).toEqual(overview)
    map.viewport.step(8)
    auth.user = null
    map.viewport.step(6)
    map.unmount()
    expect(window.localStorage.length).toBe(1)
    expect(JSON.parse(window.localStorage.getItem(window.localStorage.key(0)!)!).zoom).toBe(3)
    auth.user = { ...user, authorizationVersion: 'v2' }
    expect(render().viewport.zoom.value).toBe(3)
  })

  it('works without router, with no login and without borrowing another app’s Pinia', () => {
    const standalone = render({ standalone: true })
    standalone.viewport.step(4)
    standalone.unmount()
    const isolated = render({ standalone: true, noPinia: true })
    expect(isolated.viewport.zoom.value).toBe(1)
    isolated.viewport.step(2)
    isolated.unmount()
    expect(render({ standalone: true }).viewport.zoom.value).toBe(4)
    useAuthStore(pinia).user = null
    const guest = render({ standalone: true })
    guest.viewport.step(2)
    guest.unmount()
    expect(window.localStorage.length).toBe(1)
  })

  it('gives an incoming alert priority without replacing the manual view on dismissal or later layer changes', async () => {
    saveManual()
    const map = render({ location: alert })
    await nextTick()
    expect(map.viewport.view.value).toEqual({ zoom: 4, x: 0.8, y: 0.4 })
    map.tools.dismissLocation()
    map.tools.toggleLayer('minimap')
    map.unmount()
    const restored = render()
    expect(restored.viewport.view.value).toEqual(manual)
    expect(restored.tools.layers.minimap).toBe(false)
    expect(window.localStorage.getItem(window.localStorage.key(0)!)).not.toMatch(/private-alert|告警信息/)
  })

  it('keeps a pending manual snapshot through measuring and following until another manual move', () => {
    const map = render()
    map.viewport.restore(manual)
    map.tools.toggleMeasure()
    map.viewport.step(2)
    map.tools.toggleMeasure()
    map.tools.following.value = true
    map.viewport.center({ x: 70, y: 60 })
    map.unmount()
    const restored = render()
    expect(restored.viewport.view.value).toEqual(manual)
    restored.viewport.reset()
    restored.unmount()
    expect(render().viewport.view.value).toEqual(overview)
  })

  it.each([
    { coordinateVersion: 'obsolete' }, { scope: 'wrong' }, { zoom: 17 }, { x: -1 }, { y: '0.5' },
    { layers: { people: 'false' } }, { areaCode: 'unknown-area' }, { search: 'injected' },
  ])('rejects an invalid or obsolete record %j', patch => {
    const { key, raw } = saveManual()
    window.localStorage.setItem(key, JSON.stringify({ ...JSON.parse(raw), ...patch }))
    const map = render()
    expect(map.viewport.view.value).toEqual(overview)
    expect(map.areaCode.value).toBe('')
    expect(map.tools.layers.labels).toBe(true)
    expect(window.localStorage.getItem(key)).toBeNull()
  })

  it('does not delete good data on a read failure or accept a record copied to another account', () => {
    const { key, raw } = saveManual()
    vi.spyOn(Storage.prototype, 'getItem').mockImplementationOnce(() => { throw new DOMException('blocked') })
    const unreadable = render()
    expect(unreadable.viewport.view.value).toEqual(overview)
    unreadable.unmount()
    expect(window.localStorage.getItem(key)).toBe(raw)
    useAuthStore(pinia).user = { ...user, id: 'another-account' }
    const other = render()
    other.viewport.step(2)
    other.unmount()
    const otherKey = Object.keys(window.localStorage).find(candidate => candidate !== key)!
    window.localStorage.setItem(otherKey, raw)
    expect(render().viewport.view.value).toEqual(overview)
    expect(window.localStorage.getItem(otherKey)).toBeNull()
    expect(window.localStorage.getItem(key)).toBe(raw)
  })

  it('survives broken JSON, disabled storage and quota failures', () => {
    const { key } = saveManual()
    window.localStorage.setItem(key, '{')
    expect(render().viewport.view.value).toEqual(overview)
    expect(window.localStorage.getItem(key)).toBeNull()
    const blocked = vi.spyOn(window, 'localStorage', 'get').mockImplementation(() => { throw new DOMException('blocked') })
    const map = render()
    map.viewport.step(4)
    expect(map.viewport.zoom.value).toBe(4)
    map.unmount()
    blocked.mockRestore()
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new DOMException('quota') })
    const full = render()
    full.viewport.step(5)
    full.unmount()
    expect(window.localStorage.length).toBe(0)
  })

  it('persists and restores 2.5D view preference across mounts', () => {
    const route = reactive({ name: 'overview', path: '/overview', query: {} })
    const mountWith25d = () => {
      const areaCode = shallowRef('')
      const view25d = shallowRef(false)
      let viewport!: ReturnType<typeof useMapViewport>
      let tools!: ReturnType<typeof useMapTools>
      const wrapper = mount({
        setup() {
          viewport = useMapViewport(shallowRef(null))
          tools = useMapTools(viewport, computed(() => undefined), () => undefined)
          useMapMemory(viewport, tools.layers, areaCode, () => false, undefined, view25d)
          return () => null
        },
      }, { global: { plugins: [pinia], provide: { [routeLocationKey]: route } } })
      viewport.size.value = { width: 1330, height: 420 }
      const unmount = () => { wrapper.unmount(); unmounts.delete(unmount) }
      unmounts.add(unmount)
      return { view25d, unmount }
    }
    const first = mountWith25d()
    expect(first.view25d.value).toBe(false)
    first.view25d.value = true
    first.unmount()
    const restored = mountWith25d()
    expect(restored.view25d.value).toBe(true)
    restored.view25d.value = false
    restored.unmount()
    expect(mountWith25d().view25d.value).toBe(false)
  })
})
