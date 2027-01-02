/**
 * DTS 三维纯动画回放状态机引擎（零 Vue / 零 Cesium 依赖，纯逻辑可单测）。
 *
 * 能力覆盖：播放/暂停、进度条拖动 seekTo、0.5x/1x/2x/4x 倍速、上一步/下一步/跳步、
 * 异常点一键定位、异常首次跨越单次触发（防止拖动回退刷爆告警列表）、首屏加载耗时记录。
 */
import {
  resolveFrameAtVirtualMs,
  type ReplayExceptionPoint,
  type ReplayFrame,
  type ReplayPlan,
} from './replayTimelineAdapter.ts'

export const VALID_REPLAY_RATES = [0.5, 1, 2, 4] as const
export type ReplayRate = (typeof VALID_REPLAY_RATES)[number]

export interface ReplayEngineState {
  loaded: boolean
  taskId: string
  playing: boolean
  completed: boolean
  rate: ReplayRate
  cursorMs: number
  virtualTotalMs: number
  progressPct: number
  stepIndex: number
  stepCount: number
  loadDurationMs: number | null
}

export interface ReplayTickOutput {
  frame: ReplayFrame
  state: ReplayEngineState
  triggeredException: ReplayExceptionPoint | null
}

/**
 * Vue UI 响应状态节流判断（纯函数可单测）：
 * 将 60fps 三维场景推进与 Vue UI 重渲染解耦——仅在播放态/步序/异常/强制同步变化，
 * 或距上次提交超过 uiMinIntervalMs（默认 100ms，即 ~10Hz）时才提交 Vue 响应式状态。
 */
export function shouldCommitReplayUi(
  prev: Pick<ReplayEngineState, 'playing' | 'completed' | 'stepIndex' | 'rate' | 'cursorMs'>,
  next: Pick<ReplayEngineState, 'playing' | 'completed' | 'stepIndex' | 'rate' | 'cursorMs'>,
  elapsedSinceLastCommitMs: number,
  options?: { force?: boolean; hasTriggeredException?: boolean; uiMinIntervalMs?: number },
): boolean {
  if (options?.force || options?.hasTriggeredException) return true
  if (
    prev.playing !== next.playing ||
    prev.completed !== next.completed ||
    prev.stepIndex !== next.stepIndex ||
    prev.rate !== next.rate
  ) {
    return true
  }
  const minInterval = options?.uiMinIntervalMs ?? 100
  if (elapsedSinceLastCommitMs < minInterval) return false
  return Math.abs(next.cursorMs - prev.cursorMs) >= 80
}

const EMPTY_PLAN: ReplayPlan = {
  taskId: '',
  processKind: 'steel',
  stageCount: 5,
  sourceKind: 'SYS_TASK_LOG',
  isSample: false,
  dataSourceLabel: '',
  reconstructedNote: '',
  projectFilterUsed: '',
  t0Ms: 0,
  rawSpanMs: 0,
  virtualTotalMs: 0,
  steps: [],
  exceptionPoints: [],
  auditEvents: [],
  replayControlCount: 0,
  replayActors: {
    gantryId: 'CR-02',
    bulkGantryId: 'CR-BULK-02',
    bridgeId: 'BC-07',
    bayIndex: 7,
    tipperId: 'TIPPER-02',
    siloId: 'SILO-09',
    elevatorId: 'ELV-02',
    loaderId: 'LOADER-02',
    detectedFromLog: false,
    detectedDeviceCodes: [],
  },
}

export class ReplayPlayerEngine {
  private plan: ReplayPlan = EMPTY_PLAN
  private playing = false
  private completed = false
  private rate: ReplayRate = 1
  private cursorMs = 0
  private loadDurationMs: number | null = null
  private firedExceptionIds = new Set<string>()

  load(plan: ReplayPlan, loadDurationMs?: number): ReplayTickOutput {
    this.plan = plan
    this.playing = false
    this.completed = false
    this.cursorMs = 0
    this.loadDurationMs = typeof loadDurationMs === 'number' && Number.isFinite(loadDurationMs) ? Math.round(loadDurationMs) : null
    this.firedExceptionIds.clear()
    return this.snapshot(null)
  }

  getPlan(): ReplayPlan {
    return this.plan
  }

  getState(): ReplayEngineState {
    const frame = resolveFrameAtVirtualMs(this.plan, this.cursorMs)
    return {
      loaded: Boolean(this.plan.taskId),
      taskId: this.plan.taskId,
      playing: this.playing,
      completed: this.completed,
      rate: this.rate,
      cursorMs: Math.round(this.cursorMs),
      virtualTotalMs: this.plan.virtualTotalMs,
      progressPct: frame.progressPct,
      stepIndex: frame.stepIndex,
      stepCount: this.plan.steps.length,
      loadDurationMs: this.loadDurationMs,
    }
  }

  play(): ReplayTickOutput {
    if (this.plan.steps.length === 0 || this.plan.virtualTotalMs <= 0) {
      this.playing = false
      return this.snapshot(null)
    }
    if (this.completed || this.cursorMs >= this.plan.virtualTotalMs) {
      this.cursorMs = 0
      this.completed = false
    }
    this.playing = true
    return this.snapshot(null)
  }

  pause(): ReplayTickOutput {
    this.playing = false
    return this.snapshot(null)
  }

  reset(): ReplayTickOutput {
    this.playing = false
    this.completed = false
    this.cursorMs = 0
    this.firedExceptionIds.clear()
    return this.snapshot(null)
  }

  setRate(rate: number): ReplayEngineState {
    if ((VALID_REPLAY_RATES as readonly number[]).includes(rate)) {
      this.rate = rate as ReplayRate
    }
    return this.getState()
  }

  seekTo(ms: number): ReplayTickOutput {
    const clamped = Math.max(0, Math.min(this.plan.virtualTotalMs, Number.isFinite(ms) ? ms : 0))
    this.cursorMs = clamped
    this.completed = this.plan.virtualTotalMs > 0 && clamped >= this.plan.virtualTotalMs
    if (this.completed) this.playing = false
    return this.snapshot(null)
  }

  jumpToStep(stepIndex: number): ReplayTickOutput {
    if (this.plan.steps.length === 0) return this.snapshot(null)
    const idx = Math.max(0, Math.min(this.plan.steps.length - 1, Math.floor(stepIndex)))
    const step = this.plan.steps[idx]
    this.cursorMs = step.virtualStartMs
    this.completed = false
    return this.snapshot(null)
  }

  stepPrev(): ReplayTickOutput {
    const cur = resolveFrameAtVirtualMs(this.plan, this.cursorMs).stepIndex
    return this.jumpToStep(Math.max(0, cur - 1))
  }

  stepNext(): ReplayTickOutput {
    const cur = resolveFrameAtVirtualMs(this.plan, this.cursorMs).stepIndex
    return this.jumpToStep(Math.min(Math.max(0, this.plan.steps.length - 1), cur + 1))
  }

  jumpToException(exceptionIdx: number): ReplayTickOutput {
    const exc = this.plan.exceptionPoints[exceptionIdx]
    if (!exc) return this.snapshot(null)
    const step = this.plan.steps[exc.stepIndex]
    if (!step) return this.snapshot(null)
    this.playing = false
    this.completed = false
    this.cursorMs = step.virtualStartMs
    this.firedExceptionIds.add(exc.eventId)
    return this.snapshot(exc)
  }

  tick(deltaWallMs: number): ReplayTickOutput {
    if (!this.playing || this.plan.steps.length === 0 || this.plan.virtualTotalMs <= 0) {
      return this.snapshot(null)
    }
    const dt = Math.max(0, Math.min(deltaWallMs, 100000))
    const prevMs = this.cursorMs
    const nextMs = Math.min(this.plan.virtualTotalMs, prevMs + dt * this.rate)
    this.cursorMs = nextMs

    let triggered: ReplayExceptionPoint | null = null
    for (const exc of this.plan.exceptionPoints) {
      if (this.firedExceptionIds.has(exc.eventId)) continue
      const st = this.plan.steps[exc.stepIndex]
      if (!st) continue
      if (prevMs <= st.virtualStartMs && nextMs >= st.virtualStartMs) {
        this.firedExceptionIds.add(exc.eventId)
        triggered = exc
        break
      }
    }

    if (nextMs >= this.plan.virtualTotalMs) {
      this.completed = true
      this.playing = false
    }
    return this.snapshot(triggered)
  }

  private snapshot(triggeredException: ReplayExceptionPoint | null): ReplayTickOutput {
    const frame = resolveFrameAtVirtualMs(this.plan, this.cursorMs)
    return {
      frame,
      state: this.getState(),
      triggeredException,
    }
  }
}
