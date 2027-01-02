import assert from 'node:assert/strict'
import test from 'node:test'
import {
  buildTaskReplayUrl,
  buildVideoClipUrl,
  openTaskReplay,
  openVideoClipByTime,
  resolveCameraCodeByDeviceOrArea,
} from '../src/sdk/bpocReplayVideoSdk.js'

test('buildTaskReplayUrl generates single-tab SSO bridge URL with focusTime and returnUrl', () => {
  const url = buildTaskReplayUrl({
    taskId: 'TASK-SCS-JOINT-20261229A',
    systemCode: 'PSMS',
    projectId: 'PROJECT_B',
    regionId: 'SHEN_TIE',
    focusTime: '2026-12-25T09:05:30+08:00',
    returnUrl: 'https://psms.bproject.de5.net/plans',
    dtsOrigin: 'https://dts.bproject.de5.net',
  })
  assert.ok(url.startsWith('https://dts.bproject.de5.net/sso/start?'))
  const u = new URL(url)
  assert.equal(u.searchParams.get('page'), 'DTS:home')
  const next = u.searchParams.get('next') || ''
  assert.ok(next.startsWith('/dts/?'))
  const nq = new URLSearchParams(next.slice('/dts/?'.length))
  assert.equal(nq.get('replay'), '1')
  assert.equal(nq.get('taskId'), 'TASK-SCS-JOINT-20261229A')
  assert.equal(nq.get('systemCode'), 'PSMS')
  assert.equal(nq.get('focusTime'), '2026-12-25T09:05:30+08:00')
  assert.equal(nq.get('returnUrl'), 'https://psms.bproject.de5.net/plans')
  assert.equal(nq.get('embed'), null)
})

test('modal-iframe mode sets embed=1 and never calls window.open', async () => {
  const url = buildTaskReplayUrl({
    taskId: 'TL-GY000001',
    systemCode: 'SCS',
    mode: 'modal-iframe',
    dtsOrigin: 'https://dts.bpoc.internal',
  })
  const u = new URL(url)
  const next = u.searchParams.get('next') || ''
  assert.ok(next.includes('embed=1'))

  // openTaskReplay in Node (no window) returns URL cleanly without throwing
  const returned = openTaskReplay({
    taskId: 'TL-GY000001',
    systemCode: 'PSMS',
    dtsOrigin: 'https://dts.bpoc.internal',
  })
  assert.ok(returned.includes('TL-GY000001'))
})

test('openVideoClipByTime resolves nearest cameraCode via deviceCode and builds playback URL', async () => {
  const calls = []
  const fakeFetch = async (url) => {
    calls.push(url)
    return {
      ok: true,
      async json() {
        return { ok: true, cameras: [{ cameraCode: 'CAM-04', nameZh: '钢筋库07跨' }] }
      },
    }
  }
  const cam = await resolveCameraCodeByDeviceOrArea({
    systemCode: 'PSMS',
    deviceCode: 'CR-02',
    dtsOrigin: 'https://dts.bproject.de5.net',
    fetchImpl: fakeFetch,
  })
  assert.equal(cam, 'CAM-04')
  assert.equal(calls.length, 1)
  assert.ok(calls[0].includes('deviceCode=CR-02'))

  const url = await openVideoClipByTime({
    systemCode: 'PSMS',
    deviceCode: 'CR-02',
    taskId: 'TL-GY000001',
    targetTime: '2026-12-25T09:05:30+08:00',
    preSec: 15,
    postSec: 30,
    mode: 'modal-iframe',
    dtsOrigin: 'https://dts.bproject.de5.net',
    fetchImpl: fakeFetch,
  })
  const u = new URL(url)
  const next = u.searchParams.get('next') || ''
  assert.ok(next.startsWith('/dts/video-wall?'))
  const nq = new URLSearchParams(next.slice('/dts/video-wall?'.length))
  assert.equal(nq.get('mode'), 'playback')
  assert.equal(nq.get('cameraCodes'), 'CAM-04')
  assert.equal(nq.get('targetTime'), '2026-12-25T09:05:30+08:00')
  assert.equal(nq.get('embed'), '1')
})

test('buildVideoClipUrl rejects missing targetTime and strips unsafe javascript: returnUrl', () => {
  assert.throws(() => buildVideoClipUrl({ systemCode: 'PSMS', targetTime: '' }))
  const u = buildVideoClipUrl({
    systemCode: 'WMS',
    cameraCode: 'CAM-01',
    targetTime: '2027-01-01T00:01:00+08:00',
    returnUrl: 'javascript:alert(1)',
    dtsOrigin: 'https://dts.bpoc.internal',
  })
  assert.ok(!u.includes('javascript:'))
})

test('cross-origin incognito openVideoClipByTime degrades modal-iframe to same-tab with returnUrl when DTS_SESSION absent', async () => {
  const prevWindow = globalThis.window
  const assigned = []
  globalThis.window = {
    location: {
      origin: 'https://scs.bproject.de5.net',
      hostname: 'scs.bproject.de5.net',
      href: 'https://scs.bproject.de5.net/task-review',
      assign: (url) => assigned.push(url),
    },
  }
  try {
    const fakeFetch = async (url) => {
      if (String(url).includes('/api/v1/auth/me')) {
        return { ok: false, status: 401, async json() { return { code: 40101 } } }
      }
      return { ok: false, status: 401, async json() { return {} } }
    }
    const finalUrl = await openVideoClipByTime({
      systemCode: 'SCS',
      cameraCode: 'CAM-04',
      targetTime: '2027-01-02T09:01:30+08:00',
      mode: 'modal-iframe',
      dtsOrigin: 'https://dts.bproject.de5.net',
      fetchImpl: fakeFetch,
    })
    assert.equal(assigned.length, 1)
    assert.equal(assigned[0], finalUrl)
    const u = new URL(finalUrl)
    assert.equal(u.pathname, '/sso/start')
    const next = u.searchParams.get('next') || ''
    assert.ok(next.includes('returnUrl='))
    assert.ok(!next.includes('embed=1'))
  } finally {
    if (prevWindow === undefined) delete globalThis.window
    else globalThis.window = prevWindow
  }
})
