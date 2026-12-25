import test from 'node:test'
import assert from 'node:assert/strict'
import {
  buildVideoEmbedUrl,
  calcVideoStorageEstimate,
  fetchVideoCameras,
  normalizeGridCount,
  openLiveStream,
  openVideoPlayback,
  searchVideoRecordings,
} from '../src/services/videoApi.ts'

test('1. 4 个公共调用函数严格只发 GET 并携带 systemCode/cameraCode/时间段等标准入参', async () => {
  const calls = []
  const fakeFetch = async (url, init) => {
    calls.push({ url: String(url), method: init?.method || 'GET', credentials: init?.credentials })
    if (String(url).includes('/video/cameras')) {
      return {
        ok: true,
        status: 200,
        json: async () => ({
          ok: true,
          count: 8,
          cameras: [{ cameraId: 'CAM-01', cameraCode: 'CAM-01', name: '东大门', areaCode: 'EAST_GATE', online: true, status: 'ONLINE', supportedProfiles: ['SUB', 'MAIN'], supportedProtocols: ['WEBRTC', 'HLS'], codec: 'H264', streamProtocol: 'UNBOUND', streamUrl: null, bindingStatus: 'UNBOUND', dataSource: 'FALLBACK_SIM' }],
          videoConfig: { defaultGrid: 8, defaultProfile: 'SUB', preferProtocol: 'WEBRTC', subBitrateMbps: 2, mainBitrateMbps: 4, gopSec: 2, recordMode: 'SUB_CONT_MAIN_EVENT', retentionDays: 15, preEventSec: 15, postEventSec: 30, source: 'SYS_CONFIG' },
        }),
      }
    }
    if (String(url).includes('/video/live-url')) {
      return {
        ok: true,
        status: 200,
        json: async () => ({ ok: true, cameraCode: 'CAM-01', status: 'UNBOUND', playUrl: null, protocol: 'WEBRTC', profile: 'MAIN', bitrateKbps: 4000 }),
      }
    }
    if (String(url).includes('/video/recordings')) {
      return {
        ok: true,
        status: 200,
        json: async () => ({ ok: true, cameraCode: 'CAM-01', upstreamStatus: 'UNBOUND_NVR', segments: [], retentionDays: 15, note: '未接入现场NVR' }),
      }
    }
    return {
      ok: true,
      status: 200,
      json: async () => ({ ok: true, cameraCode: 'CAM-01', status: 'UNBOUND_NVR', playUrl: null, format: 'HLS', durationSec: 3600, seekable: false }),
    }
  }

  const camRes = await fetchVideoCameras({ systemCode: 'PSMS', projectId: 'PROJECT_B', regionId: 'SHEN_TIE' }, { fetchImpl: fakeFetch })
  assert.equal(camRes.cameras.length, 1)
  assert.equal(camRes.videoConfig.defaultGrid, 8)

  const live = await openLiveStream({ systemCode: 'WMS', cameraCode: 'CAM-01', profile: 'MAIN', protocol: 'WEBRTC', taskId: 'TL-GY000001' }, { fetchImpl: fakeFetch })
  assert.equal(live.status, 'UNBOUND')
  assert.equal(live.bitrateKbps, 4000)

  const rec = await searchVideoRecordings({
    systemCode: 'SCS',
    cameraCode: 'CAM-01',
    startTime: '2026-12-25T08:00:00+08:00',
    endTime: '2026-12-25T09:00:00+08:00',
  }, { fetchImpl: fakeFetch })
  assert.equal(rec.upstreamStatus, 'UNBOUND_NVR')
  assert.deepEqual(rec.segments, [])

  const pb = await openVideoPlayback({
    systemCode: 'EHMS',
    cameraCode: 'CAM-01',
    startTime: '2026-12-25T08:00:00+08:00',
    endTime: '2026-12-25T09:00:00+08:00',
    taskId: 'TL-GY000001',
  }, { fetchImpl: fakeFetch })
  assert.equal(pb.status, 'UNBOUND_NVR')

  assert.equal(calls.length, 4)
  assert.ok(calls.every((c) => c.method === 'GET' && c.credentials === 'include'))
  assert.ok(calls[0].url.includes('systemCode=PSMS'))
  assert.ok(calls[1].url.includes('profile=MAIN') && calls[1].url.includes('taskId=TL-GY000001'))
  assert.ok(calls[2].url.includes('startTime=') && calls[2].url.includes('endTime='))
})

test('2. 401 未登录会话返回明确 unauthorized 标识，不伪造流地址', async () => {
  const fake401 = async () => ({
    ok: false,
    status: 401,
    json: async () => ({ ok: false, code: 40101, message: '未登录' }),
  })
  const res = await fetchVideoCameras({ systemCode: 'DTS' }, { fetchImpl: fake401 })
  assert.equal(res.unauthorized, true)
  assert.equal(res.cameras.length, 0)
})

test('3. 中等清晰度存储测算与 iframe 嵌入链接生成对齐契约三口径', () => {
  // 32 路 720p@2Mbps 连续录 15 天 = 2 * 86400 * 15 * 32 / 8 / 1e6 = 10.368 TB
  const est = calcVideoStorageEstimate({ cameraCount: 32, bitrateMbps: 2, days: 15, liveWallCount: 8 })
  assert.equal(Number(est.logicalTb.toFixed(2)), 10.37)
  assert.equal(Number(est.ceph3xTb.toFixed(2)), 31.10)
  assert.equal(Number(est.liveWallBandwidthMbps.toFixed(1)), 16.0)

  assert.equal(normalizeGridCount(8), 8)
  assert.equal(normalizeGridCount(6), 8)
  assert.equal(normalizeGridCount(4), 4)

  const embedUrl = buildVideoEmbedUrl({
    origin: 'https://dts.bpoc.internal',
    systemCode: 'PSMS',
    cameraCodes: ['CAM-01', 'CAM-02'],
    mode: 'playback',
    taskId: 'TL-GY000001',
    startTime: '2026-12-25T08:00:00Z',
    endTime: '2026-12-25T09:00:00Z',
  })
  assert.ok(embedUrl.startsWith('https://dts.bpoc.internal/dts/video-wall?'))
  assert.ok(embedUrl.includes('embed=1'))
  assert.ok(embedUrl.includes('systemCode=PSMS'))
  assert.ok(embedUrl.includes('cameraCodes=CAM-01%2CCAM-02'))
  assert.ok(embedUrl.includes('mode=playback'))
  assert.ok(embedUrl.includes('taskId=TL-GY000001'))
})
