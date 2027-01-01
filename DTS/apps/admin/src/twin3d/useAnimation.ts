/**
 * useAnimation composable：驱动动作序列（复刻项目1 requestAnimationFrame + delta 插值）
 * - 按序播放 AnimStep[]，每帧用 deltaMs 计算位移，更新 ActorState
 * - 序列播完自动循环
 * - 通过 onUpdate 回调把动画状态暴露给外部（驱动 Cesium 实体）
 */
import { onUnmounted, ref } from 'vue'
import { getStepDelta, type AnimStep, type ActorState } from './animation'

export interface UseAnimationOptions {
  /** 初始 actor 状态 */
  initialState?: Partial<ActorState>
  /** 每帧更新回调（deltaMs 毫秒） */
  onUpdate?: (state: ActorState) => void
  /** 是否循环播放，默认 true */
  loop?: boolean
}

export function useAnimation(steps: AnimStep[], options: UseAnimationOptions = {}) {
  const actorState = ref<ActorState>({
    gantry: options.initialState?.gantry ?? [3800, 1700],
    trolleyOffset: options.initialState?.trolleyOffset ?? 0,
    hoistHeight: options.initialState?.hoistHeight ?? 25,
  })

  let stepIndex = 0
  let stepElapsed = 0
  let rafId: number | null = null
  let timerId: ReturnType<typeof setInterval> | null = null
  let lastTime: number | null = null
  const running = ref(false)
  const FRAME_MS = 16

  /** 应用一步：根据动作类型更新 actor */
  function applyStep(deltaMs: number) {
    const step = steps[stepIndex]
    if (!step) return
    const [dx, dy, dz] = getStepDelta(deltaMs, step)
    const s = actorState.value

    switch (step.el) {
      case 'gantry':
        s.gantry = [s.gantry[0] + dx, s.gantry[1] + dy]
        break
      case 'trolley':
        s.trolleyOffset += dx
        break
      case 'hoist':
        s.hoistHeight += dz
        break
    }
  }

  /** 推进到下一步，或循环（步末精确吸附目标值，消除浮点累积漂移） */
  function advance() {
    const finished = steps[stepIndex]
    if (finished && finished.to !== undefined) {
      const s = actorState.value
      if (finished.el === 'gantry' && Array.isArray(finished.to)) {
        s.gantry = [finished.to[0], finished.to[1]]
      } else if (finished.el === 'trolley' && Array.isArray(finished.to)) {
        s.trolleyOffset = finished.to[0]
      } else if (finished.el === 'hoist' && Array.isArray(finished.to)) {
        s.hoistHeight = finished.to[2]
      }
    }
    stepElapsed = 0
    stepIndex++
    if (stepIndex >= steps.length) {
      if (options.loop ?? true) {
        stepIndex = 0
        actorState.value = {
          gantry: options.initialState?.gantry ? [...options.initialState.gantry] : [3800, 1700],
          trolleyOffset: options.initialState?.trolleyOffset ?? 0,
          hoistHeight: options.initialState?.hoistHeight ?? 25,
        }
      } else {
        stop()
        return
      }
    }
  }

  function tick() {
    if (!running.value) return
    const now = performance.now()
    if (lastTime === null) lastTime = now
    const deltaMs = Math.min(now - lastTime, 100) // 防止跳帧过大
    lastTime = now

    stepElapsed += deltaMs
    applyStep(deltaMs)

    // 步进时间已到 → 进入下一步
    const step = steps[stepIndex]
    if (step && stepElapsed >= step.time) {
      advance()
    }

    options.onUpdate?.(actorState.value)
  }

  function frameLoop() {
    if (!running.value) return
    tick()
    if (running.value) {
      rafId = requestAnimationFrame(frameLoop)
    }
  }

  function start() {
    if (running.value) return
    running.value = true
    lastTime = null
    if (typeof requestAnimationFrame === 'function') {
      rafId = requestAnimationFrame(frameLoop)
    } else {
      timerId = setInterval(tick, FRAME_MS)
    }
  }

  function stop() {
    running.value = false
    if (rafId !== null) {
      cancelAnimationFrame(rafId)
      rafId = null
    }
    if (timerId !== null) {
      clearInterval(timerId)
      timerId = null
    }
  }

  /** 重置到初始状态 */
  function reset() {
    stop()
    stepIndex = 0
    stepElapsed = 0
    actorState.value = {
      gantry: options.initialState?.gantry ?? [3800, 1700],
      trolleyOffset: options.initialState?.trolleyOffset ?? 0,
      hoistHeight: options.initialState?.hoistHeight ?? 25,
    }
  }

  onUnmounted(stop)

  return { actorState, running, start, stop, reset }
}
