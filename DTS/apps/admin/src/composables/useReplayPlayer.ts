/**
 * DTS 三维纯动画回放 Vue Composable（桥接 ReplayPlayerEngine、纯 GET API 与 HomeView 三维舞台）。
 */
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import {
  fetchReplayTasks,
  fetchReplayTimeline,
  sendDtsClickTelemetry,
} from '@/services/replayApi'
import {
  ReplayPlayerEngine,
  VALID_REPLAY_RATES,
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
  onExceptionTriggered: (plan: ReplayPlan, exc: ReplayExceptionPoint) => void
}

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
  // 默认留空（全部项目），避免 SYS 平台级审计任务（project_id=NULL，如 SYS-CFG-20261225）被项目过滤漏掉
  const projectFilter = ref('')
  const activeTaskId = ref('')
  const currentPlan = ref<ReplayPlan | null>(null)
  const activeExceptionBanner = ref<ReplayExceptionPoint | null>(null)

  const state = reactive<ReplayEngineState>(engine.getState())
  const currentFrame = ref<ReplayFrame>({
    cursorMs: 0,
    progressPct: 0,
    stepIndex: 0,
    step: null,
    stageIndex: 0,
    stageFraction: 0,
    approxRawTimeMs: 0,
  })

  let tickTimer: ReturnType<typeof setInterval> | null = null
  let lastTickWallMs = 0

  function stopTickTimer() {
    if (tickTimer !== null) {
      clearInterval(tickTimer)
      tickTimer = null
    }
  }

  function applyTickOutput(out: ReplayTickOutput) {
    Object.assign(state, out.state)
    currentFrame.value = out.frame
    const plan = currentPlan.value
    if (plan && plan.steps.length > 0) {
      opts.onRenderFrame(plan, out.frame)
    }
    if (out.triggeredException && plan) {
      activeExceptionBanner.value = out.triggeredException
      opts.onExceptionTriggered(plan, out.triggeredException)
    } else if (out.frame.step && !out.frame.step.isException) {
      activeExceptionBanner.value = null
    }
    if (!out.state.playing) {
      stopTickTimer()
    }
  }

  function startTickTimer() {
    stopTickTimer()
    lastTickWallMs = performance.now()
    tickTimer = setInterval(() => {
      const now = performance.now()
      const dt = Math.min(250, Math.max(0, now - lastTickWallMs))
      lastTickWallMs = now
      const out = engine.tick(dt)
      applyTickOutput(out)
    }, 50)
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
    stopTickTimer()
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
    applyTickOutput(out)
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
    stopTickTimer()
    engine.pause()
    Object.assign(state, engine.getState())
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
      stopTickTimer()
      const out = engine.pause()
      applyTickOutput(out)
      sendDtsClickTelemetry({
        action: 'pause',
        taskId: activeTaskId.value,
        projectId: projectFilter.value,
        regionId: opts.getRegionId(),
        detail: `暂停于 ${Math.round(state.cursorMs / 1000)}s (步 ${state.stepIndex + 1}/${state.stepCount})`,
      })
    } else {
      const out = engine.play()
      applyTickOutput(out)
      startTickTimer()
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
    applyTickOutput(out)
    sendDtsClickTelemetry({
      action: 'seek',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `拖动至 ${Math.round(ms / 1000)}s (步 ${out.frame.stepIndex + 1})`,
    })
  }

  function stepPrev() {
    const out = engine.stepPrev()
    applyTickOutput(out)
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
    applyTickOutput(out)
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
    applyTickOutput(out)
    sendDtsClickTelemetry({
      action: 'jump_step',
      taskId: activeTaskId.value,
      projectId: projectFilter.value,
      regionId: opts.getRegionId(),
      detail: `跳转工序 #${out.frame.stepIndex + 1}`,
    })
  }

  function locateException(excIdx: number) {
    stopTickTimer()
    const out = engine.jumpToException(excIdx)
    applyTickOutput(out)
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
    stopTickTimer()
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
