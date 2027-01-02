import test from 'node:test'
import assert from 'node:assert/strict'
import {
  assertReplayRequestAllowed,
  buildReplayPlan,
  buildReplaySelfSsoUrl,
  extractReplayActors,
  mapStepToStageIndex,
  resolveFrameAtVirtualMs,
} from '../src/services/replayTimelineAdapter.ts'

test('1. 契约钢材样例步骤映射为 5 阶段骨架且保留异常点与原始时间戳', () => {
  const sample = {
    ok: true,
    taskId: 'SAMPLE-STEEL-TL-GY000001',
    sourceKind: 'SAMPLE_REPLAY',
    dataSourceLabel: '标准契约样例数据（SAMPLE_REPLAY，非现场真实记录）',
    processKind: 'steel',
    t0Ms: 1798160400000,
    totalSpanMs: 960000,
    stepCount: 5,
    hasException: true,
    steps: [
      { id: 's1', index: 0, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:00:00.000Z', eventTimeMs: 1798160400000, relativeMs: 0, subsystemCode: 'PSMS', actionType: 'BIZ_STEP', actionCode: 'TASK_CREATE', stepSeq: 1, statusCode: 'SUCCESS', outcomeSummary: '任务生成', stageHint: 'task_create' },
      { id: 's2', index: 1, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:04:00.000Z', eventTimeMs: 1798160640000, relativeMs: 240000, subsystemCode: 'PSMS', actionType: 'BIZ_STEP', actionCode: 'GANTRY_LIFT', stepSeq: 2, statusCode: 'SUCCESS', outcomeSummary: '门吊高位起升越梁', stageHint: 'gantry', deviceCode: 'CR-02' },
      { id: 's3', index: 2, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:05:30.000Z', eventTimeMs: 1798160730000, relativeMs: 330000, subsystemCode: 'SCS', actionType: 'EXCEPTION', actionCode: 'ANTI_COLLISION_WARN', stepSeq: 3, statusCode: 'EXCEPTION', outcomeSummary: 'SCS防撞预警暂停', stageHint: 'gantry', deviceCode: 'CR-02' },
      { id: 's4', index: 3, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:10:00.000Z', eventTimeMs: 1798161000000, relativeMs: 600000, subsystemCode: 'WMS', actionType: 'BIZ_STEP', actionCode: 'BRIDGE_TRANSFER', stepSeq: 4, statusCode: 'SUCCESS', outcomeSummary: '桥吊入07跨', stageHint: 'bridge', deviceCode: 'BC-07' },
      { id: 's5', index: 4, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:16:00.000Z', eventTimeMs: 1798161360000, relativeMs: 960000, subsystemCode: 'PSMS', actionType: 'BIZ_STEP', actionCode: 'TASK_COMPLETE', stepSeq: 5, statusCode: 'SUCCESS', outcomeSummary: '任务完成', stageHint: 'weigh_exit' },
    ],
    exceptionPoints: [
      { eventId: 's3', stepIndex: 2, triggeredAt: '2026-12-25T01:05:30.000Z', relativeMs: 330000, deviceCode: 'CR-02', message: 'SCS防撞预警暂停', actionCode: 'ANTI_COLLISION_WARN' },
    ],
    auditEvents: [],
  }

  const plan = buildReplayPlan(sample)
  assert.equal(plan.processKind, 'steel')
  assert.equal(plan.stageCount, 5)
  assert.equal(plan.isSample, true)
  assert.equal(plan.steps.length, 5)
  assert.equal(plan.steps[0].stageIndex, 0)
  assert.equal(plan.steps[1].stageIndex, 1)
  assert.equal(plan.steps[2].stageIndex, 1)
  assert.equal(plan.steps[2].isException, true)
  assert.equal(plan.steps[3].stageIndex, 2)
  assert.equal(plan.steps[4].stageIndex, 4)
  assert.ok(plan.virtualTotalMs > 15000 && plan.virtualTotalMs <= 90000)

  const midFrame = resolveFrameAtVirtualMs(plan, plan.steps[2].virtualStartMs + 500)
  assert.equal(midFrame.stepIndex, 2)
  assert.equal(midFrame.stageIndex, 1)
  assert.ok(midFrame.stageFraction >= 0 && midFrame.stageFraction <= 1)
})

test('2. SYS 真实参数审计步骤（无 stageHint）也能安全均匀映射且 CLICK 不进入驱动序列', () => {
  const sysTimeline = {
    ok: true,
    taskId: 'SYS-CFG-20261225',
    sourceKind: 'SYS_TASK_LOG',
    dataSourceLabel: 'SYS 任务日志汇聚库',
    processKind: 'steel',
    t0Ms: 1798160400000,
    totalSpanMs: 1150000,
    stepCount: 4,
    hasException: false,
    steps: [
      { id: '1', index: 0, taskId: 'SYS-CFG-20261225', eventTime: '2026-12-25T01:00:00Z', eventTimeMs: 1798160400000, relativeMs: 0, subsystemCode: 'SYS', actionType: 'BIZ_STEP', actionCode: 'PARAM_ADD', stepSeq: 1, statusCode: 'SUCCESS', outcomeSummary: '新增参数' },
      { id: 'c', index: 1, taskId: 'SYS-CFG-20261225', eventTime: '2026-12-25T01:01:00Z', eventTimeMs: 1798160460000, relativeMs: 60000, subsystemCode: 'DTS', actionType: 'CLICK', actionCode: 'DTS_REPLAY_PLAY', stepSeq: 2, statusCode: 'SUCCESS', outcomeSummary: '点击播放' },
      { id: '2', index: 2, taskId: 'SYS-CFG-20261225', eventTime: '2026-12-25T01:10:00Z', eventTimeMs: 1798161000000, relativeMs: 600000, subsystemCode: 'SYS', actionType: 'BIZ_STEP', actionCode: 'PARAM_GROUP-SAVE', stepSeq: 3, statusCode: 'SUCCESS', outcomeSummary: '保存分组' },
      { id: '3', index: 3, taskId: 'SYS-CFG-20261225', eventTime: '2026-12-25T01:19:10Z', eventTimeMs: 1798161550000, relativeMs: 1150000, subsystemCode: 'SYS', actionType: 'BIZ_STEP', actionCode: 'PARAM_DELETE', stepSeq: 4, statusCode: 'SUCCESS', outcomeSummary: '删除演示参数' },
    ],
    exceptionPoints: [],
    auditEvents: [],
  }

  const plan = buildReplayPlan(sysTimeline)
  assert.equal(plan.isSample, false)
  // CLICK 事件必须被剔除出驱动步骤并并入 auditEvents
  assert.equal(plan.steps.length, 3)
  assert.equal(plan.auditEvents.length, 1)
  assert.ok(plan.steps[0].stageIndex <= plan.steps[1].stageIndex)
  assert.ok(plan.steps[1].stageIndex <= plan.steps[2].stageIndex)
})

test('3. 空步骤任务返回安全空计划，绝不伪造步骤；散料阶段映射到 0..5', () => {
  const emptyPlan = buildReplayPlan({
    ok: true,
    taskId: 'EMPTY-TASK',
    sourceKind: 'SYS_TASK_LOG',
    processKind: 'bulk',
    steps: [],
    exceptionPoints: [],
    auditEvents: [],
  })
  assert.equal(emptyPlan.steps.length, 0)
  assert.equal(emptyPlan.virtualTotalMs, 0)
  const frame = resolveFrameAtVirtualMs(emptyPlan, 1000)
  assert.equal(frame.step, null)
  assert.equal(frame.progressPct, 0)

  assert.equal(mapStepToStageIndex({ actionCode: 'TIP_75_DEG', stageHint: 'tipper' }, 2, 10, 'bulk'), 2)
  assert.equal(mapStepToStageIndex({ actionCode: 'TRUCK_BULK_LOAD', stageHint: 'loading' }, 8, 10, 'bulk'), 5)
})

test('4. 回放模式网络守卫拦截一切非 GET 与硬件控制路径，并正确生成免登回跳 SSO 链接', () => {
  assert.doesNotThrow(() => assertReplayRequestAllowed('GET', '/api/v1/dts/replay/tasks?projectId=PROJECT_B'))
  assert.doesNotThrow(() => assertReplayRequestAllowed('GET', '/api/v1/dts/replay/telemetry?action=play&taskId=TL-1'))
  assert.throws(() => assertReplayRequestAllowed('POST', '/api/v1/dts/replay/tasks'), /只允许 GET/)
  assert.throws(() => assertReplayRequestAllowed('PUT', '/api/v1/dts/devices'), /只允许 GET/)
  assert.throws(() => assertReplayRequestAllowed('GET', '/api/v1/plc/command?move=1'), /禁止硬件控制/)

  const ssoUrl = buildReplaySelfSsoUrl('SYS-CFG-20261225', '', 'https://dts.bpoc.internal')
  assert.ok(ssoUrl.startsWith('https://dts.bpoc.internal/sso/start?'))
  assert.ok(ssoUrl.includes('page=DTS%3Ahome'))
  assert.ok(ssoUrl.includes('replay%3D1'))
  assert.ok(ssoUrl.includes('SYS-CFG-20261225'))
})

test('5. 真实日志多设备动态绑定：识别 CR-01/BC-03/TIPPER-06/SILO-25，缺省严格回退 CR-02/BC-07/TIPPER-02/SILO-09', () => {
  // 5a. 钢材任务含 CR-01 与 BC-03 / REBAR-BAY-03
  const steelPlan = buildReplayPlan({
    ok: true,
    taskId: 'TASK-STEEL-CR01-BC03',
    sourceKind: 'SYS_TASK_LOG',
    processKind: 'steel',
    steps: [
      { id: '1', taskId: 'TASK-STEEL-CR01-BC03', eventTime: '2027-01-02T08:00:00Z', subsystemCode: 'PSMS', actionType: 'BIZ_STEP', actionCode: 'GANTRY_LIFT', deviceCode: 'CR-01', locationCode: 'REBAR-BAY-03', statusCode: 'SUCCESS' },
      { id: '2', taskId: 'TASK-STEEL-CR01-BC03', eventTime: '2027-01-02T08:05:00Z', subsystemCode: 'WMS', actionType: 'BIZ_STEP', actionCode: 'BRIDGE_INBOUND', deviceCode: 'BC-03', targetLocationCode: 'REBAR-BAY-03-A02', statusCode: 'SUCCESS' },
    ],
  })
  assert.equal(steelPlan.replayActors.detectedFromLog, true)
  assert.equal(steelPlan.replayActors.gantryId, 'CR-01')
  assert.equal(steelPlan.replayActors.bridgeId, 'BC-03')
  assert.equal(steelPlan.replayActors.bayIndex, 3)

  // 5b. 散料任务含 CR-BULK-03 / TIPPER-06 / SILO-25
  const bulkActors = extractReplayActors([
    { deviceCode: 'CR-BULK-03', locationCode: 'TIPPER-06', targetLocationCode: 'SILO-25', objectId: null },
  ])
  assert.equal(bulkActors.detectedFromLog, true)
  assert.equal(bulkActors.bulkGantryId, 'CR-BULK-03')
  assert.equal(bulkActors.tipperId, 'TIPPER-06')
  assert.equal(bulkActors.siloId, 'SILO-25')
  assert.equal(bulkActors.elevatorId, 'ELV-02')
  assert.equal(bulkActors.loaderId, 'LOADER-03')

  // 5c. 日志无具体设备号时保持 100% 向后兼容兜底
  const fallbackActors = extractReplayActors([
    { deviceCode: null, locationCode: 'GENERAL', targetLocationCode: null, objectId: 'ORD-001' },
  ])
  assert.equal(fallbackActors.detectedFromLog, false)
  assert.equal(fallbackActors.gantryId, 'CR-02')
  assert.equal(fallbackActors.bridgeId, 'BC-07')
  assert.equal(fallbackActors.bayIndex, 7)
  assert.equal(fallbackActors.tipperId, 'TIPPER-02')
  assert.equal(fallbackActors.siloId, 'SILO-09')
})
