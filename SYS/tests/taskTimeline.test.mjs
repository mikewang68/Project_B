/**
 * TaskID 任务追溯与三维回放跳转契约单测（TDD）
 * 运行：node --test tests/taskTimeline.test.mjs
 */
import assert from 'node:assert/strict'
import test from 'node:test'

import {
  groupTimelineByStage,
  hasExceptionStep,
  computeTotalDurationMs,
  buildDtsReplaySsoUrl,
  buildDtsVideoClipSsoUrl,
  summarizeStepTagType,
  isValidTaskIdInput,
} from '../src/sys/taskTimeline.ts'

test('isValidTaskIdInput 校验任务编号格式', () => {
  assert.equal(isValidTaskIdInput('TL-GY000001'), true)
  assert.equal(isValidTaskIdInput('  TL-GY000002  '), true)
  assert.equal(isValidTaskIdInput(''), false)
  assert.equal(isValidTaskIdInput('bad id with space'), false)
})

test('buildDtsReplaySsoUrl 统一走 DTS /sso/start 免登入口并携带 page=DTS:home 与安全 next 深链', () => {
  const url = buildDtsReplaySsoUrl('TL-GY000001', 'PROJECT_B', 'https://dts.bpoc.internal')
  const u = new URL(url)
  assert.equal(u.origin, 'https://dts.bpoc.internal')
  assert.equal(u.pathname, '/sso/start')
  assert.equal(u.searchParams.get('page'), 'DTS:home')
  const next = u.searchParams.get('next')
  assert.ok(next)
  const np = new URLSearchParams(next.split('?')[1] || '')
  assert.ok(next.startsWith('/dts/'))
  assert.equal(np.get('taskId'), 'TL-GY000001')
  assert.equal(np.get('replay'), '1')
  assert.equal(np.get('projectId'), 'PROJECT_B')
  assert.ok(!url.includes('token='))
  assert.ok(!url.includes('ticket='))
})

test('groupTimelineByStage 按子系统与阶段分组并保持原时序顺序', () => {
  const steps = [
    { taskId: 'T1', subsystemCode: 'PSMS', actionType: 'BIZ_STEP', eventTime: '2026-12-25T10:00:00Z', statusCode: 'SUCCESS', actionCode: 'S1', stepSeq: 1 },
    { taskId: 'T1', subsystemCode: 'WMS', actionType: 'BIZ_STEP', eventTime: '2026-12-25T10:01:00Z', statusCode: 'SUCCESS', actionCode: 'S2', stepSeq: 2 },
    { taskId: 'T1', subsystemCode: 'SCS', actionType: 'EXCEPTION', eventTime: '2026-12-25T10:02:00Z', statusCode: 'EXCEPTION', actionCode: 'ALM', stepSeq: 3 },
  ]
  const groups = groupTimelineByStage(steps)
  assert.ok(groups.length >= 1)
  const flat = groups.flatMap((g) => g.items)
  assert.equal(flat.length, 3)
  assert.equal(flat[2].actionCode, 'ALM')
})

test('hasExceptionStep 识别异常步骤，summarizeStepTagType 返回对应视觉标签颜色', () => {
  const ok = { statusCode: 'SUCCESS', actionType: 'BIZ_STEP' }
  const bad = { statusCode: 'EXCEPTION', actionType: 'EXCEPTION' }
  assert.equal(hasExceptionStep([ok]), false)
  assert.equal(hasExceptionStep([ok, bad]), true)
  assert.equal(summarizeStepTagType(bad), 'danger')
  assert.equal(summarizeStepTagType({ actionType: 'CLICK' }), 'info')
  assert.equal(summarizeStepTagType(ok), 'success')
})

test('computeTotalDurationMs 计算首尾时间差并处理空列表', () => {
  assert.equal(computeTotalDurationMs([]), 0)
  const ms = computeTotalDurationMs([
    { eventTime: '2026-12-25T10:00:00Z' },
    { eventTime: '2026-12-25T10:02:30Z' },
  ])
  assert.equal(ms, 150000)
})

test('buildDtsReplaySsoUrl 携带安全 returnUrl 且 buildDtsVideoClipSsoUrl 构造单窗视频提取深链', () => {
  const replayUrl = buildDtsReplaySsoUrl(
    'TASK-SCS-1',
    'PROJECT_B',
    'https://dts.bproject.de5.net',
    'https://sys.bproject.de5.net/maintain/logs',
  )
  const ru = new URL(replayUrl)
  const rNext = new URLSearchParams((ru.searchParams.get('next') || '').split('?')[1] || '')
  assert.equal(rNext.get('returnUrl'), 'https://sys.bproject.de5.net/maintain/logs')
  assert.equal(rNext.get('systemCode'), 'SYS')

  const vidUrl = buildDtsVideoClipSsoUrl({
    targetTime: '2027-01-02T09:01:30+08:00',
    taskId: 'TASK-SCS-1',
    deviceCode: 'CR-01',
    projectId: 'PROJECT_B',
    dtsOrigin: 'https://dts.bproject.de5.net',
    returnUrl: 'https://sys.bproject.de5.net/maintain/logs',
  })
  const vu = new URL(vidUrl)
  assert.equal(vu.pathname, '/sso/start')
  const vNext = vu.searchParams.get('next') || ''
  assert.ok(vNext.startsWith('/dts/video-wall?'))
  const vp = new URLSearchParams(vNext.split('?')[1] || '')
  assert.equal(vp.get('mode'), 'playback')
  assert.equal(vp.get('deviceCode'), 'CR-01')
  assert.equal(vp.get('targetTime'), '2027-01-02T09:01:30+08:00')
  assert.equal(vp.get('returnUrl'), 'https://sys.bproject.de5.net/maintain/logs')
})
