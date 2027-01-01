/**
 * DTS 三维纯动画回放 Vue Composable（60fps rAF 3D 驱动 × ~10Hz Vue UI 节流解耦）。
 *
 * 性能优化要点：
 * 1. 使用 requestAnimationFrame 驱动 Cesium 3D 位姿更新，帧步进与显示器刷新同步、避免 setInterval 抢帧；
 * 2. 通过 shouldCommitReplayUi 将 Vue 响应式 state/currentFrame 更新节流至 ~10Hz（或在步序/播放态/异常改变时即时同步），
 *    避免每 16ms 触发整页 Vue DOM 树 diff 重渲染；
 * 3. 拖动进度条 seek 零卡顿：3D 与 UI 立即响应，埋点 GET 请求 400ms 防抖发送；
 * 4. 暂停、播完、退出或卸载时彻底释放 rAF 与防抖定时器，零泄漏。
 */
import { computed, onBeforeUnmount, reactive, ref, shallowRef } from 'vue'
import {
  fetchReplayTasks,
  fetchReplayTimeline,
  sendDtsClickTelemetry,
} from '@/services/replayApi'
import {
  ReplayPlayerEngine,
  VALID_REPLAY_RATES,
  shouldCommitReplayUi,
  type ReplayEngineState,
  type ReplayRate,
  type ReplayTickOutput,
} from '@/services/replayEngine'
import {
  buildReplayPlan,
  buildReplaySelfSsoUrl,
  type ReplayExceptionPoint,
  type ReplayFrame,
  type ReplayPlan,
  type ReplayProcessKind,
  type ReplayTaskIndexItem,
} from '@/services/replayTimelineAdapter'

export interface UseReplayPlayerOptions {
  getRegionId: () => string
  onEnterReplay: () => void
  onExitReplay: () => void
  onRenderFrame: (plan: ReplayPlan, frame: ReplayFrame) => void
  onExceptionTriggered: (plan: ReplayPlan, exc: ReplayExceptionPoint, userLocated?: boolean) => void
}

const UI_THROTTLE_MS = 150

export function useReplayPlayer(opts: UseReplayPlayerOptions) {
  const engine = new ReplayPlayerEngine()

  const active = ref(false)
  const loadingTasks = ref(false)
  const loadingTimeline = ref(false)
  const unauthorized = ref(false)
  const sysReachable = ref(true)
  const sysError = ref('')
  const timelineError = ref('')

  const tasks = ref<ReplayTaskIndexItem[]>([])
  const searchKeyword = ref('')
  // 默认留空（全部项目），避免 SYS 平台级审计任务被项目过滤漏掉
  const projectFilter = ref('')
  const activeTaskId = ref('')
  const currentPlan = shallowRef<ReplayPlan | null>(null)
  const activeExceptionBanner = ref<ReplayExceptionPoint | null>(null)

  const state = reactive<ReplayEngineState>(engine.getState())
  const currentFrame = shallowRef<ReplayFrame>({
    cursorMs: 0,
    progressPct: 0,
    stepIndex: 0,
    step: null,
    stageIndex: 0,
    stageFraction: 0,
    approxRawTimeMs: 0,
  })

  let rafId: number | null = null
  let fallbackTimer: ReturnType<typeof setInterval> | null = null
  let seekTelemetryTimer: ReturnType<typeof setTimeout> | null = null
  let lastTickWallMs = 0
  let lastUiCommitWallMs = 0
  let lastCommittedState: Pick<ReplayEngineState, 'playing' | 'completed' | 'stepIndex' | 'rate' | 'cursorMs'> = {
    playing: false,
    completed: false,
    stepIndex: 0,
    rate: 1,
    cursorMs: 0,
  }

  function stopPlaybackLoop() {
    if (rafId !== null) {
      cancelAnimationFrame(rafId)
      rafId = null
    }
    if (fallbackTimer !== null) {
      clearInterval(fallbackTimer)
      fallbackTimer = null
    }
  }

  function clearSeekTelemetryTimer() {
    if (seekTelemetryTimer !== null) {
      clearTimeout(seekTelemetryTimer)
      seekTelemetryTimer = null
    }
  }

  function applyTickOutput(out: ReplayTickOutput, options?: { forceUi?: boolean; userLocated?: boolean }) {
    const plan = currentPlan.value
    const now = typeof performance !== 'undefined' ? performance.now() : Date.now()

    // 1. 高频 3D 场景直驱（不经 Vue 响应式代理）
    if (plan && plan.steps.length > 0) {
      opts.onRenderFrame(plan, out.frame)
    }

    // 2. 异常触发即时同步
    const hasExc = Boolean(out.triggeredException && plan)
    if (hasExc && plan && out.triggeredException) {
      activeExceptionBanner.value = out.triggeredException
      opts.onExceptionTriggered(plan, out.triggeredException, options?.userLocated)
    } else if (out.frame.step && !out.frame.step.isException && activeExceptionBanner.value !== null) {
      activeExceptionBanner.value = null
    }

    // 3. Vue UI 响应式状态按需节流提交（~10Hz 或关键状态跳变时立即提交）
    if (
      shouldCommitReplayUi(lastCommittedState, out.state, now - lastUiCommitWallMs, {
        force: options?.forceUi,
        hasTriggeredException: hasExc,
        uiMinIntervalMs: UI_THROTTLE_MS,
      })
    ) {
      Object.assign(state, out.state)
      currentFrame.value = out.frame
      lastUiCommitWallMs = now
      lastCommittedState = {
        playing: out.state.playing,
        completed: out.state.completed,
        stepIndex: out.state.stepIndex,
        rate: out.state.rate,
        cursorMs: out.state.cursorMs,
      }
    }

    if (!out.state.playing) {
      stopPlaybackLoop()
    }
  }

  function stepFrame(now: number) {
    const dt = Math.min(250, Math.max(0, now - lastTickWallMs))
    lastTickWallMs = now
    const out = engine.tick(dt)
    applyTickOutput(out)
    if (out.state.playing) {
      rafId = requestAnimationFrame(stepFrame)
    } else {
      rafId = null
    }
  }

  function startPlaybackLoop() {
    stopPlaybackLoop()
    lastTickWallMs = typeof performance !== 'undefined' ? performance.now() : Date.now()
    if (typeof requestAnimationFrame === 'function') {
      rafId = requestAnimationFrame(stepFrame)
    } else {
      fallbackTimer = setInterval(() => {
        const now = typeof performance !== 'undefined' ? performance.now() : Date.now()
        const dt = Math.min(250, Math.max(0, now - lastTickWallMs))
        lastTickWallMs = now
        const out = engine.tick(dt)
        applyTickOutput(out)
      }, 33)
    }
  }

  async function refreshTaskList() {
    loadingTasks.value = true
    sysError.value = ''
    const res = await fetchReplayTasks({
      projectId: projectFilter.value.trim() || undefined,
      keyword: searchKeyword.value.trim() || undefined,
      limit: 60,
    })
    loadingTasks.value = false
    unauthorized.value = Boolean(res.unauthorized)
    sysReachable.value = res.sysReachable
    sysError.value = res.sysError || ''
    tasks.value = res.tasks
  }

  async function loadTask(taskId: string, overrideProjectId?: string, focusTime?: string) {
    const tid = (taskId || '').trim()
    if (!tid) return
    stopPlaybackLoop()
    activeTaskId.value = tid
    timelineError.value = ''
    activeExceptionBanner.value = null
    loadingTimeline.value = true

    const effProj = overrideProjectId !== undefined ? overrideProjectId.trim() : projectFilter.value.trim()
    const res = await fetchReplayTimeline(tid, {
      projectId: effProj || undefined,
    })
    loadingTimeline.value = false
    unauthorized.value = Boolean(res.unauthorized)

    if (!res.ok || !res.data) {
      currentPlan.value = null
      timelineError.value = res.errorMessage || `任务 ${tid} 时间轴读取失败`
      Object.assign(state, engine.getState(), { loaded: false, loadDurationMs: res.loadDurationMs })
      return
    }

    const plan = buildReplayPlan(res.data)
    currentPlan.value = plan
    let out = engine.load(plan, res.loadDurationMs)
    if (focusTime && plan.steps.length > 0) {
      const targetMs = Date.parse(focusTime)
      if (Number.isFinite(targetMs)) {
        let bestIdx = 0
        let bestDiff = Infinity
        for (const s of plan.steps) {
          const evMs = s.eventTimeMs ?? Date.parse(s.eventTime || '')
          if (!Number.isFinite(evMs)) continue
          const diff = Math.abs(evMs - targetMs)
          if (diff < bestDiff) {
            bestDiff = diff
            bestIdx = s.stepIndex
          }
        }
        out = engine.jumpToStep(bestIdx)
      }
    }
    applyTickOutput(out, { forceUi: true })
  }

  async function enterReplay(initialTaskId?: string, initialProjectId?: string, initialFocusTime?: string) {
    const wasActive = active.value
    active.value = true
    if (!wasActive) {
      opts.onEnterReplay()
    }
    if (initialProjectId !== undefined) {
      projectFilter.value = initialProjectId.trim()
    }
    sendDtsClickTelemetry({
      action: 'open_panel',
      taskId: initialTaskId || activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: initialTaskId ? `深链进入回放 ${initialTaskId}` : '手动打开三维纯动画回放面板',
    })
    await refreshTaskList()
    if (initialTaskId && initialTaskId.trim()) {
      await loadTask(initialTaskId.trim(), projectFilter.value, initialFocusTime)
    }
  }

  function exitReplay() {
    stopPlaybackLoop()
    clearSeekTelemetryTimer()
    engine.pause()
    Object.assign(state, engine.getState())
    lastCommittedState = {
      playing: state.playing,
      completed: state.completed,
      stepIndex: state.stepIndex,
      rate: state.rate,
      cursorMs: state.cursorMs,
    }
    const tid = activeTaskId.value
    active.value = false
    activeExceptionBanner.value = null
    sendDtsClickTelemetry({
      action: 'exit_replay',
      taskId: tid,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: '退出历史回放，恢复实时只读视图',
    })
    opts.onExitReplay()
  }

  function togglePlay() {
    if (!currentPlan.value || currentPlan.value.steps.length === 0) return
    if (state.playing) {
      stopPlaybackLoop()
      const out = engine.pause()
      applyTickOutput(out, { forceUi: true })
      sendDtsClickTelemetry({
        action: 'pause',
        taskId: activeTaskId.value,
        projectId: projectFilter.value,
        regionId: opts.getRegionId(),
        detail: `暂停于 ${Math.round(state.cursorMs / 1000)}s (步 ${state.stepIndex + 1}/${state.stepCount})`,
      })
    } else {
      const out = engine.play()
      applyTickOutput(out, { forceUi: true })
      startPlaybackLoop()
      sendDtsClickTelemetry({
        action: 'play',
        taskId: activeTaskId.value,
        projectId: projectFilter.value,
        regionId: opts.getRegionId(),
        detail: `开始播放 rate=${state.rate}x`,
      })
    }
  }

  function setRate(rate: ReplayRate) {
    Object.assign(state, engine.setRate(rate))
    lastCommittedState.rate = state.rate
    sendDtsClickTelemetry({
      action: 'rate_change',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `切换倍速 ${rate}x`,
    })
  }

  function seekTo(ms: number) {
    const out = engine.seekTo(ms)
    applyTickOutput(out, { forceUi: true })
    // 拖拽滑块时防抖 400ms 再上报只读埋点，杜绝连续拖动触发数十次 HTTP 请求卡顿主线程
    clearSeekTelemetryTimer()
    const targetSec = Math.round(ms / 1000)
    const stepNo = out.frame.stepIndex + 1
    seekTelemetryTimer = setTimeout(() => {
      seekTelemetryTimer = null
      sendDtsClickTelemetry({
        action: 'seek',
        taskId: activeTaskId.value,
        projectId: projectFilter.value,
        regionId: opts.getRegionId(),
        detail: `拖动至 ${targetSec}s (步 ${stepNo})`,
      })
    }, 400)
  }

  function stepPrev() {
    const out = engine.stepPrev()
    applyTickOutput(out, { forceUi: true })
    sendDtsClickTelemetry({
      action: 'prev_step',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `上一步 -> #${out.frame.stepIndex + 1}`,
    })
  }

  function stepNext() {
    const out = engine.stepNext()
    applyTickOutput(out, { forceUi: true })
    sendDtsClickTelemetry({
      action: 'next_step',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `下一步 -> #${out.frame.stepIndex + 1}`,
    })
  }

  function jumpToStep(stepIndex: number) {
    const out = engine.jumpToStep(stepIndex)
    applyTickOutput(out, { forceUi: true })
    sendDtsClickTelemetry({
      action: 'jump_step',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `跳转工序 #${out.frame.stepIndex + 1}`,
    })
  }

  function locateException(excIdx: number) {
    stopPlaybackLoop()
    const out = engine.jumpToException(excIdx)
    applyTickOutput(out, { forceUi: true, userLocated: true })
    const exc = currentPlan.value?.exceptionPoints[excIdx]
    sendDtsClickTelemetry({
      action: 'exception_locate',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `一键定位异常 ${exc?.actionCode || excIdx}`,
    })
  }

  function retryWithoutProjectFilter() {
    projectFilter.value = ''
    void refreshTaskList()
    if (activeTaskId.value) {
      void loadTask(activeTaskId.value, '')
    }
  }

  const ssoLoginUrl = computed(() =>
    buildReplaySelfSsoUrl(
      activeTaskId.value || undefined,
      projectFilter.value || undefined,
      typeof window !== 'undefined' ? window.location.origin : 'https://dts.bpoc.internal',
    ),
  )

  const activeProcessKind = computed<ReplayProcessKind>(() => currentPlan.value?.processKind ?? 'steel')

  onBeforeUnmount(() => {
    stopPlaybackLoop()
    clearSeekTelemetryTimer()
  })

  return {
    active,
    loadingTasks,
    loadingTimeline,
    unauthorized,
    sysReachable,
    sysError,
    timelineError,
    tasks,
    searchKeyword,
    projectFilter,
    activeTaskId,
    currentPlan,
    currentFrame,
    state,
    activeExceptionBanner,
    activeProcessKind,
    ssoLoginUrl,
    rates: VALID_REPLAY_RATES,
    enterReplay,
    exitReplay,
    refreshTaskList,
    loadTask,
    togglePlay,
    setRate,
    seekTo,
    stepPrev,
    stepNext,
    jumpToStep,
    locateException,
    retryWithoutProjectFilter,
  }
}
