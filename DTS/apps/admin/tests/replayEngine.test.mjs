import test from 'node:test'
import assert from 'node:assert/strict'
import { buildReplayPlan } from '../src/services/replayTimelineAdapter.ts'
import { ReplayPlayerEngine, shouldCommitReplayUi } from '../src/services/replayEngine.ts'

function makeTestPlan() {
  return buildReplayPlan({
    ok: true,
    taskId: 'SAMPLE-STEEL-TL-GY000001',
    sourceKind: 'SAMPLE_REPLAY',
    dataSourceLabel: '标准契约样例数据',
    processKind: 'steel',
    t0Ms: 1798160400000,
    totalSpanMs: 600000,
    steps: [
      { id: 'e1', index: 0, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:00:00Z', eventTimeMs: 1798160400000, relativeMs: 0, subsystemCode: 'PSMS', actionType: 'BIZ_STEP', actionCode: 'TASK_CREATE', stepSeq: 1, statusCode: 'SUCCESS', outcomeSummary: '任务下发', stageHint: 'task_create' },
      { id: 'e2', index: 1, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:03:00Z', eventTimeMs: 1798160580000, relativeMs: 180000, subsystemCode: 'SCS', actionType: 'EXCEPTION', actionCode: 'ANTI_COLLISION_WARN', stepSeq: 2, statusCode: 'EXCEPTION', outcomeSummary: '防撞联锁暂停', stageHint: 'gantry', deviceCode: 'CR-02' },
      { id: 'e3', index: 2, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:06:00Z', eventTimeMs: 1798160760000, relativeMs: 360000, subsystemCode: 'SCS', actionType: 'BIZ_STEP', actionCode: 'MANUAL_CONFIRM_RECOVER', stepSeq: 3, statusCode: 'SUCCESS', outcomeSummary: '人工确认恢复', stageHint: 'gantry', deviceCode: 'CR-02' },
      { id: 'e4', index: 3, taskId: 'SAMPLE-STEEL-TL-GY000001', eventTime: '2026-12-25T01:10:00Z', eventTimeMs: 1798161000000, relativeMs: 600000, subsystemCode: 'PSMS', actionType: 'BIZ_STEP', actionCode: 'TASK_COMPLETE', stepSeq: 4, statusCode: 'SUCCESS', outcomeSummary: '入库完成', stageHint: 'weigh_exit' },
    ],
    exceptionPoints: [
      { eventId: 'e2', stepIndex: 1, triggeredAt: '2026-12-25T01:03:00Z', relativeMs: 180000, deviceCode: 'CR-02', message: '防撞联锁暂停', actionCode: 'ANTI_COLLISION_WARN' },
    ],
    auditEvents: [],
  })
}

test('1. 播放/暂停/倍速切换与自然播完自动暂停', () => {
  const plan = makeTestPlan()
  const eng = new ReplayPlayerEngine()
  eng.load(plan, 215)
  assert.equal(eng.getState().loadDurationMs, 215)
  assert.equal(eng.getState().playing, false)
  assert.equal(eng.getState().cursorMs, 0)

  eng.play()
  assert.equal(eng.getState().playing, true)

  const t1 = eng.tick(1000)
  assert.equal(t1.state.cursorMs, 1000)

  eng.setRate(4)
  assert.equal(eng.getState().rate, 4)
  const t2 = eng.tick(1000)
  assert.equal(t2.state.cursorMs, 5000)

  eng.pause()
  const t3 = eng.tick(2000)
  assert.equal(t3.state.cursorMs, 5000, 'paused engine must not advance')

  // 非法倍速保持原倍速不崩溃
  eng.setRate(99)
  assert.equal(eng.getState().rate, 4)

  // 播放直到末尾自动完成并暂停
  eng.play()
  const endOut = eng.tick(100000)
  assert.equal(endOut.state.completed, true)
  assert.equal(endOut.state.playing, false)
  assert.equal(endOut.state.cursorMs, plan.virtualTotalMs)
})

test('2. 异常点仅正向首次跨越触发一次，拖动回退不重复刷爆告警；支持一键异常定位与步进跳转', () => {
  const plan = makeTestPlan()
  const eng = new ReplayPlayerEngine()
  eng.load(plan, 120)
  eng.play()

  // 正向推进跨过第 1 步进入第 2 步异常
  const step1End = plan.steps[0].virtualEndMs
  const cross1 = eng.tick(step1End + 300)
  assert.ok(cross1.triggeredException, 'first forward crossing must emit exception alert')
  assert.equal(cross1.triggeredException.eventId, 'e2')

  // 继续在异常步内推进不应重复触发
  const cross2 = eng.tick(500)
  assert.equal(cross2.triggeredException, null)

  // 拖动回到 0 再重新正向走过，同一会话内不刷屏（除非 reset）
  eng.seekTo(0)
  const cross3 = eng.tick(step1End + 300)
  assert.equal(cross3.triggeredException, null)

  // 一键定位异常点
  const jumped = eng.jumpToException(0)
  assert.equal(jumped.frame.stepIndex, 1)
  assert.equal(jumped.state.cursorMs, plan.steps[1].virtualStartMs)

  // 上一步 / 下一步
  const nextOut = eng.stepNext()
  assert.equal(nextOut.frame.stepIndex, 2)
  const prevOut = eng.stepPrev()
  assert.equal(prevOut.frame.stepIndex, 1)

  // seek 越界自动 clamp
  eng.seekTo(-500)
  assert.equal(eng.getState().cursorMs, 0)
  eng.seekTo(plan.virtualTotalMs + 99999)
  assert.equal(eng.getState().cursorMs, plan.virtualTotalMs)
})

test('3. Vue UI 节流解耦判断：高频 60fps 推进节流至 ~10Hz，步序/播放态/异常变化立即提交', () => {
  const base = { playing: true, completed: false, stepIndex: 1, rate: 1, cursorMs: 1000 }
  // 16ms 帧间隔（60fps）内无关键跳变 -> 抑制 Vue 响应式重渲染
  assert.equal(shouldCommitReplayUi(base, { ...base, cursorMs: 1016 }, 16), false)
  assert.equal(shouldCommitReplayUi(base, { ...base, cursorMs: 1064 }, 64), false)
  // 满 100ms 且位移 >= 80ms -> 允许提交 UI 更新
  assert.equal(shouldCommitReplayUi(base, { ...base, cursorMs: 1110 }, 105), true)
  // 步序切换 / 暂停 / 倍速变化 / 触发异常 -> 即使仅过 16ms 也必须立即提交
  assert.equal(shouldCommitReplayUi(base, { ...base, stepIndex: 2, cursorMs: 1016 }, 16), true)
  assert.equal(shouldCommitReplayUi(base, { ...base, playing: false, cursorMs: 1016 }, 16), true)
  assert.equal(shouldCommitReplayUi(base, { ...base, rate: 2, cursorMs: 1016 }, 16), true)
  assert.equal(shouldCommitReplayUi(base, { ...base, cursorMs: 1016 }, 16, { hasTriggeredException: true }), true)
  assert.equal(shouldCommitReplayUi(base, { ...base, cursorMs: 1016 }, 16, { force: true }), true)
})
