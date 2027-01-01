import { computeSiteVehicleElevation } from './sceneGeometryGuard'
import type { VehicleRoute } from './vehicleRoutes'

export interface VehiclePose {
  cadX: number
  cadY: number
  headingDeg: number
}

interface RouteRuntime {
  route: VehicleRoute
  segmentIndex: number
  distanceOnSegment: number
  dwellRemainingMs: number
  lastHeadingDeg: number
}

function distance(a: [number, number], b: [number, number]) {
  return Math.hypot(b[0] - a[0], b[1] - a[1])
}

function poseFor(a: [number, number], b: [number, number], progress: number, fallbackHeading: number): VehiclePose {
  const dx = b[0] - a[0]
  const dy = b[1] - a[1]
  const headingDeg = Math.hypot(dx, dy) > 0.05 ? (Math.atan2(-dy, dx) * 180) / Math.PI : fallbackHeading
  return {
    cadX: a[0] + dx * progress,
    cadY: a[1] + dy * progress,
    headingDeg,
  }
}

/**
 * 场内单向环线车流驱动器：
 * - 使用 requestAnimationFrame 与显示刷新同步（替代固定 setInterval 抢帧），页面后台自动降载休眠；
 * - 实时按 CAD 沥青/引坡/汽车衡/库内道路/筒仓底座计算精确 Z 高程，彻底杜绝车轮悬空或穿秤台。
 */
export class VehicleRouteAnimator {
  private readonly runtimes: RouteRuntime[]
  private readonly onPose: (vehicleId: string, pose: VehiclePose, height: number) => void
  private readonly onFrame: () => void
  private rafId: number | null = null
  private running = false
  private lastTime = 0
  private lastEmitMs = 0
  /** 常态背景车流目标更新间隔（~30fps 足够顺滑且极大降低集显空闲负载） */
  private readonly minFrameIntervalMs = 33

  constructor(
    routes: VehicleRoute[],
    onPose: (vehicleId: string, pose: VehiclePose, height: number) => void,
    onFrame: () => void,
  ) {
    this.onPose = onPose
    this.onFrame = onFrame
    this.runtimes = routes.map((route) => ({
      route,
      segmentIndex: 0,
      distanceOnSegment: 0,
      dwellRemainingMs: 0,
      lastHeadingDeg: 180,
    }))
    for (const runtime of this.runtimes) this.emitPose(runtime)
  }

  start() {
    if (this.running) return
    this.running = true
    this.lastTime = performance.now()
    this.lastEmitMs = 0
    this.scheduleNext()
  }

  stop() {
    this.running = false
    if (this.rafId !== null) {
      cancelAnimationFrame(this.rafId)
      this.rafId = null
    }
  }

  private scheduleNext() {
    if (!this.running) return
    this.rafId = requestAnimationFrame((now) => this.tick(now))
  }

  private tick(now: number) {
    if (!this.running) return
    this.rafId = null
    if (typeof document !== 'undefined' && document.hidden) {
      this.lastTime = now
      this.scheduleNext()
      return
    }
    if (this.lastEmitMs > 0 && now - this.lastEmitMs < this.minFrameIntervalMs) {
      this.scheduleNext()
      return
    }
    const deltaMs = Math.min(Math.max(0, now - this.lastTime), 180)
    this.lastTime = now
    this.lastEmitMs = now

    let moved = false
    for (const runtime of this.runtimes) {
      if (this.advance(runtime, deltaMs)) moved = true
    }
    if (moved) this.onFrame()
    this.scheduleNext()
  }

  private advance(runtime: RouteRuntime, initialDeltaMs: number): boolean {
    let deltaMs = initialDeltaMs
    const { route } = runtime
    if (route.points.length < 2) return false
    let changed = false

    while (deltaMs > 0) {
      if (runtime.dwellRemainingMs > 0) {
        const consumed = Math.min(deltaMs, runtime.dwellRemainingMs)
        runtime.dwellRemainingMs -= consumed
        deltaMs -= consumed
        if (runtime.dwellRemainingMs > 0) break
      }

      const from = route.points[runtime.segmentIndex]
      const to = route.points[(runtime.segmentIndex + 1) % route.points.length]
      const length = distance(from, to)
      if (length < 0.01) {
        runtime.segmentIndex = (runtime.segmentIndex + 1) % route.points.length
        continue
      }
      const remaining = length - runtime.distanceOnSegment
      const travel = (route.speedMps * deltaMs) / 1000
      if (travel < remaining) {
        runtime.distanceOnSegment += travel
        this.emitPose(runtime)
        changed = true
        break
      }

      const consumedMs = (remaining / route.speedMps) * 1000
      deltaMs -= consumedMs
      runtime.segmentIndex = (runtime.segmentIndex + 1) % route.points.length
      runtime.distanceOnSegment = 0
      // 仅在停靠点或折返点驻停，不在平滑圆角小段上顿挫
      runtime.dwellRemainingMs = length >= 14 ? route.dwellMs * 0.25 : 0
      this.emitPose(runtime)
      changed = true
    }
    return changed
  }

  private emitPose(runtime: RouteRuntime) {
    const { route } = runtime
    const from = route.points[runtime.segmentIndex]
    const to = route.points[(runtime.segmentIndex + 1) % route.points.length]
    const length = distance(from, to)
    const pose = poseFor(from, to, length ? runtime.distanceOnSegment / length : 0, runtime.lastHeadingDeg)
    runtime.lastHeadingDeg = pose.headingDeg
    const height = computeSiteVehicleElevation(pose.cadX, pose.cadY, route.vehicleKind)
    this.onPose(route.vehicleId, pose, height)
  }
}
