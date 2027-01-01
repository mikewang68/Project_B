import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  buildTaskReplayUrl,
  buildVideoClipUrl,
  closeBpocModal,
  isSafeEmbedUrl,
  openTaskReplay,
  openVideoClipByTime,
  resolveCameraCodeByDeviceOrArea,
  resolveDefaultDtsOrigin,
  sanitizeSafeReturnUrl,
  sanitizeTrustedBpocOrigin,
} from './bpocReplayVideoSdk'

describe('bpocReplayVideoSdk', () => {
  const originalLocation = window.location

  beforeEach(() => {
    closeBpocModal()
    vi.restoreAllMocks()
  })

  afterEach(() => {
    closeBpocModal()
    Object.defineProperty(window, 'location', {
      configurable: true,
      value: originalLocation,
    })
  })

  function stubLocation(href: string) {
    const u = new URL(href)
    const assign = vi.fn()
    Object.defineProperty(window, 'location', {
      configurable: true,
      value: {
        href: u.href,
        origin: u.origin,
        hostname: u.hostname,
        assign,
      },
    })
    return { assign }
  }

  it('公网域名自动解析为 https://dts.bproject.de5.net，内网/本地默认解析为 https://dts.bpoc.internal', () => {
    stubLocation('https://scs.bproject.de5.net/operations/task-review')
    expect(resolveDefaultDtsOrigin()).toBe('https://dts.bproject.de5.net')

    stubLocation('https://scs.bpoc.internal/alarms')
    expect(resolveDefaultDtsOrigin()).toBe('https://dts.bpoc.internal')

    stubLocation('http://localhost:5173/alarms')
    expect(resolveDefaultDtsOrigin()).toBe('https://dts.bpoc.internal')
  })

  it('buildTaskReplayUrl 生成单窗 SSO 桥接地址并严格校验 taskId 与 returnUrl', () => {
    expect(() => buildTaskReplayUrl({ taskId: '   ', systemCode: 'SCS' })).toThrow('taskId')

    const url = buildTaskReplayUrl({
      taskId: 'TASK-SCS-JOINT-20261229A',
      systemCode: 'SCS',
      projectId: 'PROJECT_B',
      regionId: 'SHEN_TIE',
      focusTime: '2026-12-25T09:05:30+08:00',
      returnUrl: 'https://scs.bproject.de5.net/operations/task-review',
      dtsOrigin: 'https://dts.bproject.de5.net',
    })
    const parsed = new URL(url)
    expect(parsed.origin).toBe('https://dts.bproject.de5.net')
    expect(parsed.pathname).toBe('/sso/start')
    expect(parsed.searchParams.get('page')).toBe('DTS:home')
    const next = parsed.searchParams.get('next') ?? ''
    expect(next.startsWith('/dts/?')).toBe(true)
    const nextParams = new URLSearchParams(next.slice('/dts/?'.length))
    expect(nextParams.get('replay')).toBe('1')
    expect(nextParams.get('taskId')).toBe('TASK-SCS-JOINT-20261229A')
    expect(nextParams.get('systemCode')).toBe('SCS')
    expect(nextParams.get('focusTime')).toBe('2026-12-25T09:05:30+08:00')
    expect(nextParams.get('returnUrl')).toBe('https://scs.bproject.de5.net/operations/task-review')
    expect(nextParams.get('embed')).toBeNull()

    // 剥离危险 javascript: returnUrl
    const safeUrl = buildTaskReplayUrl({
      taskId: 'T-1',
      systemCode: 'SCS',
      returnUrl: 'javascript:alert(1)',
      dtsOrigin: 'https://dts.bpoc.internal',
    })
    expect(safeUrl).not.toContain('javascript:')
  })

  it('openTaskReplay(same-tab) 仅调用 location.assign，绝不调用 window.open', () => {
    const { assign } = stubLocation('https://scs.bproject.de5.net/operations/task-review')
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)

    const url = openTaskReplay({
      taskId: 'TL-GY000101',
      systemCode: 'SCS',
      mode: 'same-tab',
    })

    expect(url).toContain('https://dts.bproject.de5.net/sso/start')
    expect(assign).toHaveBeenCalledTimes(1)
    expect(assign).toHaveBeenCalledWith(url)
    expect(openSpy).not.toHaveBeenCalled()
  })

  it('openVideoClipByTime 按 deviceCode 反查就近摄像头并在 modal-iframe 中打开，支持 ESC 与关闭按钮安全清理且零 window.open', async () => {
    stubLocation('https://scs.bproject.de5.net/alarms')
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    const calls: string[] = []
    const fakeFetch = vi.fn(async (input: RequestInfo | URL) => {
      calls.push(String(input))
      return {
        ok: true,
        json: async () => ({ ok: true, cameras: [{ cameraCode: 'CAM-04', nameZh: '钢筋库 07 跨' }] }),
      } as Response
    }) as unknown as typeof fetch

    const resolvedCam = await resolveCameraCodeByDeviceOrArea({
      systemCode: 'SCS',
      deviceCode: 'BC-07',
      dtsOrigin: 'https://dts.bproject.de5.net',
      fetchImpl: fakeFetch,
    })
    expect(resolvedCam).toBe('CAM-04')
    expect(calls[0]).toContain('deviceCode=BC-07')

    const url = await openVideoClipByTime({
      systemCode: 'SCS',
      deviceCode: 'BC-07',
      taskId: 'SAMPLE-STEEL-TL-GY000001',
      targetTime: '2026-12-25T09:05:30+08:00',
      mode: 'modal-iframe',
      fetchImpl: fakeFetch,
    })

    expect(openSpy).not.toHaveBeenCalled()
    const parsed = new URL(url)
    const next = parsed.searchParams.get('next') ?? ''
    expect(next.startsWith('/dts/video-wall?')).toBe(true)
    const nq = new URLSearchParams(next.slice('/dts/video-wall?'.length))
    expect(nq.get('mode')).toBe('playback')
    expect(nq.get('cameraCodes')).toBe('CAM-04')
    expect(nq.get('targetTime')).toBe('2026-12-25T09:05:30+08:00')
    expect(nq.get('embed')).toBe('1')

    const dialog = document.getElementById('__bpoc_replay_video_modal__')
    expect(dialog).not.toBeNull()
    expect(dialog?.getAttribute('role')).toBe('dialog')
    const iframe = dialog?.querySelector('iframe')
    expect(iframe?.src).toBe(url)

    // ESC 键关闭并清理 DOM
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    expect(document.getElementById('__bpoc_replay_video_modal__')).toBeNull()

    // 再次打开后点击关闭按钮关闭
    openTaskReplay({ taskId: 'TL-GY000101', systemCode: 'SCS', mode: 'modal-iframe' })
    const secondDialog = document.getElementById('__bpoc_replay_video_modal__')
    expect(secondDialog).not.toBeNull()
    secondDialog?.querySelector('button')?.click()
    expect(document.getElementById('__bpoc_replay_video_modal__')).toBeNull()
  })

  it('buildVideoClipUrl 拒绝空 targetTime，resolveCameraCodeByDeviceOrArea 支持回落 SCS 点位口', async () => {
    expect(() => buildVideoClipUrl({ systemCode: 'SCS', targetTime: '' })).toThrow('targetTime')

    const calls: string[] = []
    const fallbackFetch = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      calls.push(url)
      if (url.includes('/api/v1/dts/video/cameras')) {
        return { ok: false, status: 502 } as Response
      }
      return {
        ok: true,
        json: async () => ({ cameras: [{ cameraCode: 'CAM-04' }] }),
      } as Response
    }) as unknown as typeof fetch

    const cam = await resolveCameraCodeByDeviceOrArea({
      systemCode: 'SCS',
      deviceCode: 'BC-07',
      dtsOrigin: 'https://dts.bproject.de5.net',
      scsOrigin: 'https://scs.bproject.de5.net',
      fetchImpl: fallbackFetch,
    })
    expect(cam).toBe('CAM-04')
    expect(calls).toHaveLength(2)
    expect(calls[1]).toContain('https://scs.bproject.de5.net/api/v1/video/cameras?')
  })

  it('P1-4：受信来源白名单拦截 javascript:/外部域/明文 HTTP，防止 same-tab 跳转、open redirect 与跨域带凭据 fetch', async () => {
    const { assign } = stubLocation('https://scs.bproject.de5.net/alarms')

    // 1) sanitizeTrustedBpocOrigin 正反向校验
    expect(sanitizeTrustedBpocOrigin('https://dts.bproject.de5.net/extra', 'https://dts.bpoc.internal'))
      .toBe('https://dts.bproject.de5.net')
    expect(sanitizeTrustedBpocOrigin('https://dts.bpoc.internal', 'https://dts.bproject.de5.net'))
      .toBe('https://dts.bpoc.internal')
    expect(sanitizeTrustedBpocOrigin('http://localhost:20989', 'https://dts.bpoc.internal'))
      .toBe('http://localhost:20989')
    expect(sanitizeTrustedBpocOrigin('http://127.0.0.1:20989', 'https://dts.bpoc.internal'))
      .toBe('http://127.0.0.1:20989')

    for (const badOrigin of [
      'javascript:alert(1)',
      'https://evil.example.com',
      'https://dts.bproject.de5.net.evil.com',
      'http://dts.bproject.de5.net',
      'https://user:pass@dts.bproject.de5.net',
      'https://dts.bproject.de5.net.',
      'data:text/html,<h1>x</h1>',
    ]) {
      expect(sanitizeTrustedBpocOrigin(badOrigin, 'https://dts.bproject.de5.net'))
        .toBe('https://dts.bproject.de5.net')
      expect(isSafeEmbedUrl(badOrigin)).toBe(false)
    }

    // 2) sanitizeSafeReturnUrl 仅放行安全相对路径或受信域，封死开放重定向与控制字符
    expect(sanitizeSafeReturnUrl('/alarms?tab=1')).toBe('/alarms?tab=1')
    expect(sanitizeSafeReturnUrl('https://scs.bproject.de5.net/alarms')).toBe('https://scs.bproject.de5.net/alarms')
    for (const badReturn of [
      'https://evil.example.com/phish',
      '//evil.example.com/phish',
      '/\\evil.example.com',
      'javascript:alert(1)',
      '/alarms\r\nSet-Cookie: a=1',
      'http://scs.bproject.de5.net/alarms',
    ]) {
      expect(sanitizeSafeReturnUrl(badReturn)).toBe('')
    }

    // 3) 传入恶意 dtsOrigin / returnUrl 时，same-tab 仍安全回落受信 DTS 域且彻底剥离恶意 returnUrl
    const safeReplayUrl = openTaskReplay({
      taskId: 'T-SAFE-1',
      systemCode: 'SCS',
      dtsOrigin: 'javascript:alert(1)',
      returnUrl: 'https://evil.example.com/phish',
      mode: 'same-tab',
    })
    expect(safeReplayUrl.startsWith('https://dts.bproject.de5.net/sso/start?')).toBe(true)
    expect(safeReplayUrl).not.toContain('javascript:')
    expect(safeReplayUrl).not.toContain('evil.example.com')
    expect(assign).toHaveBeenCalledWith(safeReplayUrl)

    // 4) resolveCameraCodeByDeviceOrArea 严禁向外部不可信 dtsOrigin / scsOrigin 发起 credentials:include 请求
    const fetchedUrls: string[] = []
    const spyFetch = vi.fn(async (input: RequestInfo | URL) => {
      fetchedUrls.push(String(input))
      return { ok: false, status: 404 } as Response
    }) as unknown as typeof fetch

    await resolveCameraCodeByDeviceOrArea({
      systemCode: 'SCS',
      deviceCode: 'BC-07',
      dtsOrigin: 'https://evil-dts.example.com',
      scsOrigin: 'https://evil-scs.example.com',
      fetchImpl: spyFetch,
    })
    expect(fetchedUrls).toHaveLength(1)
    expect(fetchedUrls[0]).toContain('https://dts.bproject.de5.net/api/v1/dts/video/cameras?')
    expect(fetchedUrls.join(' ')).not.toContain('evil-dts.example.com')
    expect(fetchedUrls.join(' ')).not.toContain('evil-scs.example.com')
  })

  it('P2-3：浏览器返回（popstate）自动关闭 modal-iframe 并移除事件监听', () => {
    stubLocation('https://scs.bproject.de5.net/alarms')
    const removeSpy = vi.spyOn(window, 'removeEventListener')

    openTaskReplay({
      taskId: 'TL-POPSTATE-1',
      systemCode: 'SCS',
      mode: 'modal-iframe',
    })
    expect(document.getElementById('__bpoc_replay_video_modal__')).not.toBeNull()

    window.dispatchEvent(new PopStateEvent('popstate'))
    expect(document.getElementById('__bpoc_replay_video_modal__')).toBeNull()
    expect(removeSpy).toHaveBeenCalledWith('popstate', expect.any(Function))
    expect(removeSpy).toHaveBeenCalledWith('keydown', expect.any(Function))
  })
})
