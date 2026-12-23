import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { routerKey } from 'vue-router'
import PersonnelLocationView from './PersonnelLocationView.vue'
import { personnelApi } from '@/api/personnel'
import type { TrackPoint, UwbStationHealth } from '@/types/personnel'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import { fenceApi } from '@/api/fences'
import { mapFence } from '@/adapters/fence'
import TrackPlayback from '@/components/personnel/TrackPlayback.vue'
import PersonnelDetailDrawer from '@/components/personnel/PersonnelDetailDrawer.vue'
const live = vi.hoisted(() => ({ receive: undefined as undefined | ((value: Record<string, unknown>) => void) }))

vi.mock('@/api/personnel', () => ({
  personnelApi: { list: vi.fn(), track: vi.fn(), getConfig: vi.fn(), uwbStations: vi.fn() },
}))
vi.mock('@/api/fences', () => ({ fenceApi: { list: vi.fn().mockResolvedValue([]) } }))
vi.mock('@/api/live', () => ({
  isDomainLiveEvent: () => true,
  sharedLiveSocket: { connect: vi.fn(), onMessage: (callback: (value: Record<string, unknown>) => void) => { live.receive = callback; return () => { live.receive = undefined } } },
}))

function renderPage() {
  return shallowMount(PersonnelLocationView, {
    global: {
      provide: { [routerKey as symbol]: { push: vi.fn() } },
      stubs: { ElIcon: true, ElInput: true, ElSelect: true, ElOption: true, ElSwitch: true },
    },
  })
}

function health(): UwbStationHealth {
  return {
    summary: { total: 3, online: 2, minSnrDb: 18, allClockSynced: false },
    stations: [
      { stationId: 'BASE-OK', online: true, clockSynced: true, powerOk: true, snrDb: 30, tagCount: 2, lastSeen: '2026-11-02T12:00:00Z' },
      { stationId: 'BASE-WARN', online: true, clockSynced: false, powerOk: true, snrDb: 18, tagCount: 1, lastSeen: '2026-11-02T12:00:00Z' },
      { stationId: 'BASE-OFF', online: false, clockSynced: true, powerOk: true, snrDb: 20, tagCount: 0, lastSeen: '2026-11-02T11:00:00Z' },
    ],
  }
}

describe('personnel UWB health from the running station API', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.mocked(personnelApi.list).mockResolvedValue({ list: [], stats: { online: 0, abnormal: 0, bandOffline: 0, lowBattery: 0 } })
    vi.mocked(personnelApi.getConfig).mockRejectedValue(new Error('not configured'))
    vi.mocked(personnelApi.uwbStations).mockResolvedValue(health())
  })
  afterEach(() => { vi.useRealTimers(); vi.clearAllMocks() })

  it('synchronizes fullscreen selection and ignores late playback responses for the previous person', async () => {
    const wrapper = renderPage()
    await flushPromises()
    const map = wrapper.getComponent(SafetyMapCanvas)
    const drawer = wrapper.getComponent(PersonnelDetailDrawer)
    const first = { id: 'P-1', name: '巡检员1', team: '一班', area: '钢筋库', x: 30, y: 50,
      battery: 90, status: '在线', state: 'normal', risk: '正常' } as const
    const second = { ...first, id: 'P-2', name: '巡检员2' }
    let finish!: (points: TrackPoint[]) => void
    vi.mocked(personnelApi.track).mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    map.vm.$emit('selectPerson', first)
    await flushPromises()
    expect(drawer.props('modelValue')).toBe(true)
    drawer.vm.$emit('playback', 30)
    expect(personnelApi.track).toHaveBeenCalledWith(first.id, 30)
    map.vm.$emit('selectPerson', second, true)
    const track = [{ x: 40, y: 60, time: '10:00' }]
    finish(track)
    await flushPromises()
    expect(map.props('selectedPersonId')).toBe(second.id)
    expect(drawer.props('modelValue')).toBe(false)
    expect(map.props('track')).toEqual([])
    vi.mocked(personnelApi.track).mockResolvedValueOnce(track)
    map.vm.$emit('selectPerson', second)
    drawer.vm.$emit('playback', 30)
    await flushPromises()
    expect(map.props('track')).toEqual(track)
    map.vm.$emit('selectPerson', first, true)
    await flushPromises()
    expect(map.props('track')).toEqual([])
    wrapper.unmount()
  })

  it('aligns the event and map, stops at the end and re-aligns after a fence refresh', async () => {
    const polygon = [{ x: 40, y: 40 }, { x: 60, y: 40 }, { x: 60, y: 60 }, { x: 40, y: 60 }]
    vi.mocked(fenceApi.list).mockResolvedValueOnce([mapFence({ id: 'F1', name: '围栏', polygon, status: '已生效' })])
    vi.mocked(personnelApi.track).mockResolvedValueOnce([{ x: 20, y: 50, time: '10:10' }, { x: 80, y: 50, time: '10:20' }])
    const wrapper = renderPage()
    await flushPromises()
    const map = wrapper.getComponent(SafetyMapCanvas)
    map.vm.$emit('selectPerson', { id: 'P-4' })
    wrapper.getComponent(PersonnelDetailDrawer).vm.$emit('playback', 30)
    await flushPromises()
    const player = wrapper.getComponent(TrackPlayback)
    expect(player.props('review').events.map(e => e.frame)).toEqual([1, 2])
    player.vm.$emit('speed', 2)
    await flushPromises()
    await vi.advanceTimersByTimeAsync(425)
    expect(map.props('trackIndex')).toBe(1)
    expect(map.props('track')?.[1]).toMatchObject({ x: 40, time: '10:10 → 10:20' })
    await vi.advanceTimersByTimeAsync(850)
    expect(player.props('playing')).toBe(false)
    expect(map.props('trackIndex')).toBe(3)
    player.vm.$emit('play')
    await flushPromises()
    expect(map.props('trackIndex')).toBe(0)
    player.vm.$emit('seek', 2)
    await flushPromises()
    expect(player.props('playing')).toBe(false)
    live.receive?.({ type: 'fence.changed' })
    await flushPromises()
    expect(map.props('track')).toHaveLength(2)
    expect(map.props('trackIndex')).toBe(0)
    player.vm.$emit('exit')
    await flushPromises()
    expect(wrapper.findComponent(TrackPlayback).exists()).toBe(false)
    wrapper.unmount()
  })

  it('reloads authoritative configuration for a scoped refresh-only notification', async () => {
    const wrapper = renderPage()
    await flushPromises()
    expect(personnelApi.getConfig).toHaveBeenCalledTimes(1)
    live.receive?.({ type: 'person.config.changed', data: { refresh: true } })
    await flushPromises()
    expect(personnelApi.getConfig).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('shows real summary and distinguishes offline, clock and power failures', async () => {
    const wrapper = renderPage()
    await flushPromises()
    expect(wrapper.find('.module-stats').text()).toContain('2/3')
    const stations = wrapper.findAll('.uwb-station-chip')
    expect(stations[0]!.text()).toContain('30 dB')
    expect(stations[0]!.classes()).not.toContain('is-warn')
    expect(stations[1]!.classes()).toContain('is-warn')
    expect(stations[2]!.classes()).toContain('is-offline')
    expect(stations[2]!.text()).toContain('离线')
    expect(wrapper.find('.uwb-station-summary').text()).toContain('时钟异常')
    expect(wrapper.find('.uwb-station-summary').text()).toContain('18 dB')
    const recovered = health()
    recovered.stations[1]!.clockSynced = true
    recovered.stations[1]!.powerOk = false
    vi.mocked(personnelApi.uwbStations).mockImplementation(async () => structuredClone(recovered))
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(wrapper.findAll('.uwb-station-chip')[1]!.classes()).toContain('is-warn')
    recovered.stations[1]!.powerOk = true
    recovered.summary.allClockSynced = true
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(wrapper.findAll('.uwb-station-chip')[1]!.classes()).not.toContain('is-warn')
    expect(wrapper.find('.uwb-station-summary').text()).toContain('时钟同步')
    wrapper.unmount()
  })

  it('polls every five seconds, clears unavailable health, and stops on unmount', async () => {
    const wrapper = renderPage()
    await flushPromises()
    expect(personnelApi.uwbStations).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(4999)
    expect(personnelApi.uwbStations).toHaveBeenCalledTimes(1)
    vi.mocked(personnelApi.uwbStations).mockRejectedValueOnce(new Error('offline'))
    await vi.advanceTimersByTimeAsync(1)
    await flushPromises()
    expect(wrapper.find('.uwb-station-bar').exists()).toBe(false)
    expect(wrapper.find('.module-stats').text()).toContain('—')
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(wrapper.find('.uwb-station-bar').exists()).toBe(true)
    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(10000)
    expect(personnelApi.uwbStations).toHaveBeenCalledTimes(3)
  })

  it('renders no synthetic station or minimum signal when the service reports none', async () => {
    vi.mocked(personnelApi.uwbStations).mockResolvedValue({
      summary: { total: 0, online: 0, minSnrDb: null, allClockSynced: true }, stations: [],
    })
    const wrapper = renderPage()
    await flushPromises()
    expect(wrapper.find('.module-stats').text()).toContain('0/0')
    expect(wrapper.find('.uwb-station-bar').exists()).toBe(false)
    wrapper.unmount()
  })
})
