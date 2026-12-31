<script setup lang="ts">
import { computed, ref } from 'vue'
import type { ReplayEngineState, ReplayRate } from '@/services/replayEngine'
import type {
  ReplayExceptionPoint,
  ReplayFrame,
  ReplayPlan,
  ReplayTaskIndexItem,
} from '@/services/replayTimelineAdapter'

const props = defineProps<{
  tasks: ReplayTaskIndexItem[]
  loadingTasks: boolean
  loadingTimeline: boolean
  unauthorized: boolean
  sysReachable: boolean
  sysError: string
  timelineError: string
  searchKeyword: string
  projectFilter: string
  activeTaskId: string
  plan: ReplayPlan | null
  frame: ReplayFrame
  state: ReplayEngineState
  activeException: ReplayExceptionPoint | null
  ssoLoginUrl: string
  rates: readonly ReplayRate[]
}>()

const emit = defineEmits<{
  'update:searchKeyword': [val: string]
  'update:projectFilter': [val: string]
  refreshTasks: []
  selectTask: [taskId: string]
  togglePlay: []
  setRate: [rate: ReplayRate]
  seek: [ms: number]
  stepPrev: []
  stepNext: []
  jumpStep: [idx: number]
  locateException: [excIdx: number]
  openVideo: [payload: { targetTime: string; taskId?: string; deviceCode?: string; areaCode?: string }]
  retryAllProjects: []
  exit: []
}>()

function toCstIso(msOrIso?: number | string | null): string {
  const d = msOrIso ? new Date(msOrIso) : new Date()
  if (!Number.isFinite(d.getTime())) return new Date().toISOString()
  // 东八区 +08:00 格式化，确保与 MP4 切片东八区规范一致
  const cst = new Date(d.getTime() + 8 * 3600 * 1000)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${cst.getUTCFullYear()}-${p(cst.getUTCMonth() + 1)}-${p(cst.getUTCDate())}T${p(cst.getUTCHours())}:${p(cst.getUTCMinutes())}:${p(cst.getUTCSeconds())}+08:00`
}

function emitOpenCurrentVideo() {
  const step = props.frame.step
  const targetTime = toCstIso(props.frame.approxRawTimeMs || step?.eventTime || Date.now())
  emit('openVideo', {
    targetTime,
    taskId: props.plan?.taskId || props.activeTaskId || undefined,
    deviceCode: step?.deviceCode || undefined,
    areaCode: step?.locationCode || undefined,
  })
}

function emitOpenExceptionVideo(exc: ReplayExceptionPoint) {
  emit('openVideo', {
    targetTime: toCstIso(exc.triggeredAt || props.frame.approxRawTimeMs || Date.now()),
    taskId: props.plan?.taskId || props.activeTaskId || undefined,
    deviceCode: exc.deviceCode || undefined,
    areaCode: exc.locationCode || undefined,
  })
}

const showAuditEvents = ref(false)
const collapsed = ref(false)

function fmtSec(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000))
  const m = Math.floor(s / 60)
  const r = s % 60
  return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
}

function fmtDateTime(msOrIso?: number | string | null): string {
  if (!msOrIso) return '—'
  const d = new Date(msOrIso)
  if (!Number.isFinite(d.getTime())) return String(msOrIso)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

const realTasks = computed(() => props.tasks.filter((t) => t.sourceKind !== 'SAMPLE_REPLAY'))
const sampleTasks = computed(() => props.tasks.filter((t) => t.sourceKind === 'SAMPLE_REPLAY'))

function onSliderInput(evt: Event) {
  const val = Number((evt.target as HTMLInputElement).value)
  if (Number.isFinite(val)) emit('seek', val)
}
</script>

<template>
  <section class="replay-panel" :class="{ collapsed }" role="region" aria-label="TaskID 三维纯动画回放播放器">
    <header class="rp-header">
      <div class="rp-title-wrap">
        <span class="rp-badge">REPLAY · 纯动画复现 · 不动库不控设备</span>
        <b>TaskID 操作日志三维时序复现播放器（保留总图自由缩放）</b>
        <span v-if="state.loadDurationMs != null" class="rp-latency" :class="{ ok: state.loadDurationMs <= 5000 }">
          定位耗时 {{ state.loadDurationMs }} ms {{ state.loadDurationMs <= 5000 ? '✓ ≤5s' : '' }}
        </span>
      </div>
      <div class="rp-head-actions">
        <button type="button" class="rp-mini-btn" @click="collapsed = !collapsed">
          {{ collapsed ? '展开控制面板 ▴' : '收起 ▾' }}
        </button>
        <button type="button" class="rp-mini-btn danger" @click="emit('exit')">退出回放</button>
      </div>
    </header>

    <div v-if="!collapsed" class="rp-body">
      <!-- 未登录 401 友好免登引导 -->
      <div v-if="unauthorized" class="rp-alert warn">
        <div>
          <b>当前尚未建立 DTS 统一登录会话（HTTP 401）</b>
          <p>回放接口严格校验统一登录 Cookie，请先完成统一门户免登，登录成功后将自动返回当前 TaskID 回放。</p>
        </div>
        <a :href="ssoLoginUrl" class="rp-sso-btn">经统一门户免登进入回放 →</a>
      </div>

      <!-- 任务检索与选择条 -->
      <div class="rp-toolbar">
        <input
          class="rp-input task-in"
          :value="searchKeyword"
          placeholder="输入 TaskID 关键词或直接回车查询（如 SYS-CFG-20261225）"
          @input="emit('update:searchKeyword', ($event.target as HTMLInputElement).value)"
          @keyup.enter="searchKeyword.trim() ? emit('selectTask', searchKeyword.trim()) : emit('refreshTasks')"
        />
        <input
          class="rp-input proj-in"
          :value="projectFilter"
          placeholder="项目过滤（留空=全部）"
          title="留空可查含平台审计在内的全部项目；支持 PROJECT_B / PROJECT_C / PROJECT_D 等动态项目"
          @input="emit('update:projectFilter', ($event.target as HTMLInputElement).value)"
          @keyup.enter="emit('refreshTasks')"
        />
        <button type="button" class="rp-btn" :disabled="loadingTasks" @click="emit('refreshTasks')">
          {{ loadingTasks ? '刷新中…' : '刷新任务列表' }}
        </button>
        <button
          v-if="searchKeyword.trim()"
          type="button"
          class="rp-btn primary"
          :disabled="loadingTimeline"
          @click="emit('selectTask', searchKeyword.trim())"
        >
          加载该 TaskID
        </button>
      </div>

      <div v-if="sysError && !unauthorized" class="rp-sys-warn">
        ⚠ SYS 任务汇聚库状态提示：{{ sysError }}（下方仍可选择明确标注的标准契约样例演示三维回放机制）
      </div>

      <!-- 主内容左右分栏：左侧任务列表，右侧播放器+时间轴 -->
      <div class="rp-grid">
        <aside class="rp-task-col">
          <div class="rp-subhead">
            <span>SYS 真实汇聚任务 ({{ realTasks.length }})</span>
            <em :class="sysReachable ? 'ok' : 'bad'">{{ sysReachable ? 'SYS 在线' : 'SYS 未连通' }}</em>
          </div>
          <div class="rp-task-list">
            <button
              v-for="t in realTasks"
              :key="t.taskId"
              type="button"
              class="rp-task-item"
              :class="{ active: activeTaskId === t.taskId, exc: t.hasException }"
              @click="emit('selectTask', t.taskId)"
            >
              <div class="ti-top">
                <b>{{ t.taskId }}</b>
                <span class="ti-src real">{{ t.sampleSubsystem }}</span>
              </div>
              <div class="ti-meta">
                <span>{{ t.stepCount }} 步</span>
                <span v-if="t.hasException" class="ti-exc-tag">含异常</span>
                <span>{{ fmtDateTime(t.lastEventAt) }}</span>
              </div>
            </button>
            <div v-if="!loadingTasks && realTasks.length === 0" class="rp-empty-mini">
              暂无匹配的真实任务
              <button v-if="projectFilter" type="button" class="rp-link-btn" @click="emit('retryAllProjects')">
                清空项目过滤重查
              </button>
            </div>
          </div>

          <div class="rp-subhead sample-head">
            <span>标准契约样例包 ({{ sampleTasks.length }})</span>
            <em class="sample">非现场真实记录</em>
          </div>
          <div class="rp-task-list">
            <button
              v-for="t in sampleTasks"
              :key="t.taskId"
              type="button"
              class="rp-task-item sample-item"
              :class="{ active: activeTaskId === t.taskId }"
              @click="emit('selectTask', t.taskId)"
            >
              <div class="ti-top">
                <b>{{ t.taskId }}</b>
                <span class="ti-src sample">SAMPLE</span>
              </div>
              <div class="ti-desc">{{ t.title || t.dataSourceLabel }}</div>
            </button>
          </div>
        </aside>

        <div class="rp-player-col">
          <div v-if="loadingTimeline" class="rp-loading">正在从 SYS 汇聚库加载 TaskID 时间轴…</div>

          <div v-else-if="timelineError" class="rp-alert err">
            <div>
              <b>无法加载任务 {{ activeTaskId }} 的时间轴</b>
              <p>{{ timelineError }}</p>
            </div>
            <div class="rp-err-acts">
              <button
                type="button"
                class="rp-btn"
                @click="emit('selectTask', 'SAMPLE-STEEL-TL-GY000001')"
              >
                改看标准契约样例（钢材含异常恢复）
              </button>
            </div>
          </div>

          <template v-else-if="plan">
            <!-- 数据源诚实标注条 -->
            <div class="rp-source-bar" :class="plan.isSample ? 'sample' : 'real'">
              <span class="src-pill">{{ plan.isSample ? 'SAMPLE_REPLAY · 标准契约样例数据（非现场真实记录）' : 'SYS_TASK_LOG · SYS 汇聚库真实记录' }}</span>
              <span class="src-meta">
                TaskID: <b>{{ plan.taskId }}</b> · 骨架: {{ plan.processKind === 'bulk' ? '散料入仓(6段)' : '钢材联吊(5段)' }} · 驱动步骤: {{ plan.steps.length }} 步
                <template v-if="plan.auditEvents.length > 0"> · 审计点击: {{ plan.auditEvents.length }} 条</template>
              </span>
            </div>

            <div class="rp-note-line">{{ plan.reconstructedNote }}</div>

            <!-- 空步骤诚实提示（绝不偷换样例） -->
            <div v-if="plan.steps.length === 0" class="rp-empty-steps">
              <p>任务 <b>{{ plan.taskId }}</b> 在当前筛选条件下暂无可驱动三维动画的业务步骤（0 步）。系统严禁伪造步骤冒充真实历史。</p>
              <div class="rp-empty-acts">
                <button v-if="projectFilter" type="button" class="rp-btn primary" @click="emit('retryAllProjects')">
                  不限项目重新查询该 TaskID
                </button>
                <button type="button" class="rp-btn" @click="emit('selectTask', 'SAMPLE-STEEL-TL-GY000001')">
                  加载钢材标准样例包体验回放
                </button>
              </div>
            </div>

            <template v-else>
              <!-- 异常高亮提醒 -->
              <div v-if="activeException" class="rp-exc-banner">
                <span>
                  🚨 异常节点高亮（{{ activeException.actionCode }}）· 设备 {{ activeException.deviceCode || '—' }}
                  <template v-if="activeException.fenceCode"> · 围栏 {{ activeException.fenceCode }}</template>：{{ activeException.message }}
                </span>
                <button
                  type="button"
                  class="rp-video-btn mini"
                  data-testid="replay-exc-video-btn"
                  @click="emitOpenExceptionVideo(activeException)"
                >
                  📹 提取异常时刻视频
                </button>
              </div>

              <!-- 播放器主控条：播放/暂停、进度条拖动、倍速、步进、视频查看 -->
              <div class="rp-controls">
                <button type="button" class="rp-ctrl-btn play" data-testid="replay-play-btn" @click="emit('togglePlay')">
                  {{ state.playing ? '⏸ 暂停' : state.completed ? '↻ 重播' : '▶ 播放' }}
                </button>
                <button type="button" class="rp-ctrl-btn" :disabled="state.stepIndex <= 0" @click="emit('stepPrev')">◀ 上一步</button>
                <button type="button" class="rp-ctrl-btn" :disabled="state.stepIndex >= state.stepCount - 1" @click="emit('stepNext')">下一步 ▶</button>

                <div class="rp-rate-group" role="group" aria-label="回放倍速">
                  <button
                    v-for="r in rates"
                    :key="r"
                    type="button"
                    class="rp-rate-btn"
                    :class="{ active: state.rate === r }"
                    @click="emit('setRate', r)"
                  >
                    {{ r }}x
                  </button>
                </div>

                <button
                  type="button"
                  class="rp-video-btn"
                  data-testid="replay-open-video-btn"
                  title="自动带入当前回放时刻与关联设备，提取硬盘 MP4 监控切片按 startOffsetSec 起播"
                  @click="emitOpenCurrentVideo"
                >
                  📹 视频查看 / 提取视频
                </button>

                <div class="rp-time-readout">
                  <b>{{ fmtSec(state.cursorMs) }} / {{ fmtSec(state.virtualTotalMs) }}</b>
                  <small>记录时间 {{ fmtDateTime(frame.approxRawTimeMs) }}</small>
                </div>
              </div>

              <!-- 可拖动进度条（带异常红点标记） -->
              <div class="rp-scrub-wrap">
                <input
                  type="range"
                  class="rp-slider"
                  :min="0"
                  :max="Math.max(1, state.virtualTotalMs)"
                  :value="state.cursorMs"
                  aria-label="回放时间轴进度条"
                  @input="onSliderInput"
                />
                <div class="rp-exc-markers">
                  <button
                    v-for="(exc, eIdx) in plan.exceptionPoints"
                    :key="exc.eventId"
                    type="button"
                    class="rp-exc-dot"
                    :style="{
                      left: `${plan.virtualTotalMs > 0 && plan.steps[exc.stepIndex] ? (plan.steps[exc.stepIndex].virtualStartMs / plan.virtualTotalMs) * 100 : 0}%`,
                    }"
                    :title="`一键定位异常：${exc.message}`"
                    @click="emit('locateException', eIdx)"
                  >
                    !
                  </button>
                </div>
              </div>

              <!-- 异常列表一键定位条（含一键提取视频） -->
              <div v-if="plan.exceptionPoints.length > 0" class="rp-exc-list">
                <span class="exc-lbl">异常节点一键定位：</span>
                <span v-for="(exc, eIdx) in plan.exceptionPoints" :key="exc.eventId" class="rp-exc-chip-group">
                  <button
                    type="button"
                    class="rp-exc-chip"
                    @click="emit('locateException', eIdx)"
                  >
                    🚨 #{{ exc.stepIndex + 1 }} {{ exc.actionCode || '异常' }} · {{ (exc.message || '').slice(0, 26) }}
                  </button>
                  <button
                    type="button"
                    class="rp-exc-vid-mini"
                    title="提取该异常时刻的 MP4 监控切片"
                    @click="emitOpenExceptionVideo(exc)"
                  >
                    📹
                  </button>
                </span>
              </div>

              <!-- 当前步骤叙述 + 全部步骤可点击时间轴 -->
              <div v-if="frame.step" class="rp-current-step">
                <span class="cs-idx">步 {{ frame.step.stepIndex + 1 }}/{{ plan.steps.length }}</span>
                <span class="cs-sub">{{ frame.step.subsystemCode }}</span>
                <span class="cs-stage">{{ frame.step.stageTitle }}</span>
                <b class="cs-msg">{{ frame.step.outcomeSummary || frame.step.actionCode }}</b>
                <small class="cs-ts">{{ fmtDateTime(frame.step.eventTime) }}</small>
              </div>

              <div class="rp-step-strip">
                <button
                  v-for="st in plan.steps"
                  :key="st.id"
                  type="button"
                  class="rp-step-pill"
                  :class="{
                    active: frame.stepIndex === st.stepIndex,
                    done: st.stepIndex < frame.stepIndex,
                    exception: st.isException,
                  }"
                  :title="`${st.subsystemCode} · ${st.outcomeSummary || st.actionCode} (${fmtDateTime(st.eventTime)})`"
                  @click="emit('jumpStep', st.stepIndex)"
                >
                  <em>#{{ st.stepIndex + 1 }}</em>
                  <span>{{ st.subsystemCode }}·{{ st.actionCode }}</span>
                </button>
              </div>

              <!-- 折叠区：CLICK/AUTH 审计事件（证明点击已入库但绝不污染三维工序） -->
              <div v-if="plan.auditEvents.length > 0" class="rp-audit-box">
                <button type="button" class="rp-link-btn" @click="showAuditEvents = !showAuditEvents">
                  {{ showAuditEvents ? '▾ 收起' : '▸ 查看' }} 关联交互点击/认证审计事件（{{ plan.auditEvents.length }} 条，不驱动三维工序防套娃）
                </button>
                <div v-if="showAuditEvents" class="rp-audit-list">
                  <div v-for="ae in plan.auditEvents.slice(-12)" :key="ae.id" class="rp-audit-row">
                    <span>{{ fmtDateTime(ae.eventTime) }}</span>
                    <b>[{{ ae.subsystemCode }}/{{ ae.actionType }}]</b>
                    <span>{{ ae.actionCode }}</span>
                    <em>{{ ae.outcomeSummary }}</em>
                  </div>
                </div>
              </div>
            </template>
          </template>

          <div v-else class="rp-placeholder">
            请从左侧选择一条 SYS 汇聚真实任务或标准契约样例，或输入 TaskID 开始三维纯动画回放。
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
.replay-panel {
  position: absolute;
  left: 14px;
  right: 14px;
  bottom: 10px;
  z-index: 16;
  background: rgba(7, 18, 40, 0.95);
  backdrop-filter: blur(10px);
  border: 1px solid rgba(0, 229, 255, 0.58);
  border-radius: 10px;
  color: #e0f2fe;
  box-shadow: 0 12px 34px rgba(0, 0, 0, 0.62);
  overflow: hidden;

  &.collapsed {
    left: auto;
    width: min(560px, calc(100vw - 28px));
  }
}

.rp-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  background: linear-gradient(90deg, rgba(6, 90, 130, 0.58), rgba(7, 26, 56, 0.9));
  border-bottom: 1px solid rgba(0, 229, 255, 0.28);
}

.rp-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  b { font-size: 13px; color: #f0f9ff; }
}

.rp-badge {
  padding: 2px 8px;
  border-radius: 99px;
  font-size: 10px;
  font-weight: 700;
  background: rgba(245, 158, 11, 0.22);
  border: 1px solid #f59e0b;
  color: #fde68a;
}

.rp-latency {
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 99px;
  background: rgba(15, 42, 70, 0.8);
  color: #93c5fd;
  &.ok { color: #6ee7b7; border: 1px solid rgba(52, 211, 153, 0.45); }
}

.rp-head-actions { display: flex; align-items: center; gap: 6px; }
.rp-mini-btn {
  padding: 3px 9px; border-radius: 5px; font-size: 11px; cursor: pointer;
  background: rgba(11, 36, 62, 0.9); border: 1px solid rgba(56, 189, 248, 0.45); color: #bae6fd;
  &:hover { background: rgba(6, 90, 130, 0.85); color: #fff; }
  &.danger { border-color: rgba(248, 113, 113, 0.65); color: #fecaca; background: rgba(127, 29, 29, 0.45); }
}

.rp-body { padding: 8px 12px 10px; display: flex; flex-direction: column; gap: 8px; }

.rp-toolbar {
  display: flex; align-items: center; gap: 6px; flex-wrap: wrap;
}
.rp-input {
  padding: 4px 8px; border-radius: 5px; font-size: 11.5px;
  background: rgba(5, 16, 34, 0.9); border: 1px solid rgba(56, 189, 248, 0.38); color: #e0f2fe;
  &.task-in { flex: 1.8; min-width: 220px; }
  &.proj-in { width: 155px; }
}
.rp-btn {
  padding: 4px 10px; border-radius: 5px; font-size: 11.5px; cursor: pointer;
  background: rgba(10, 38, 66, 0.9); border: 1px solid rgba(56, 189, 248, 0.48); color: #e0f2fe;
  &:disabled { opacity: 0.5; cursor: wait; }
  &.primary { background: #065a82; border-color: #00e5ff; color: #fff; font-weight: 600; }
}

.rp-alert {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 8px 10px; border-radius: 6px; font-size: 12px;
  p { margin: 2px 0 0; font-size: 11px; opacity: 0.9; }
  &.warn { background: rgba(180, 83, 9, 0.22); border: 1px solid rgba(245, 158, 11, 0.6); color: #fef3c7; }
  &.err { background: rgba(127, 29, 29, 0.34); border: 1px solid rgba(248, 113, 113, 0.65); color: #fee2e2; }
}
.rp-sso-btn {
  padding: 5px 12px; border-radius: 6px; text-decoration: none; font-size: 12px; font-weight: 600;
  background: #0284c7; border: 1px solid #38bdf8; color: #fff; white-space: nowrap;
}
.rp-sys-warn { font-size: 11px; color: #fde68a; background: rgba(180, 83, 9, 0.16); padding: 4px 8px; border-radius: 5px; }

.rp-grid {
  display: grid;
  grid-template-columns: 280px minmax(0, 1fr);
  gap: 10px;
  max-height: 285px;
}

.rp-task-col {
  display: flex; flex-direction: column; gap: 5px; overflow-y: auto; padding-right: 4px;
  border-right: 1px solid rgba(56, 189, 248, 0.22);
}
.rp-subhead {
  display: flex; justify-content: space-between; align-items: center; font-size: 11px; color: #7dd3fc; font-weight: 600;
  em { font-style: normal; font-size: 10px; &.ok { color: #34d399; } &.bad { color: #fca5a5; } &.sample { color: #fde68a; } }
  &.sample-head { margin-top: 4px; color: #fde68a; }
}
.rp-task-list { display: flex; flex-direction: column; gap: 4px; }
.rp-task-item {
  width: 100%; text-align: left; padding: 5px 7px; border-radius: 5px; cursor: pointer;
  background: rgba(10, 28, 52, 0.85); border: 1px solid rgba(56, 189, 248, 0.25); color: #dbeafe;
  &:hover { border-color: #00e5ff; }
  &.active { border-color: #00e5ff; background: rgba(6, 90, 130, 0.52); }
  &.exc { border-left: 3px solid #ef4444; }
  &.sample-item { border-style: dashed; border-color: rgba(245, 158, 11, 0.45); }
  .ti-top { display: flex; justify-content: space-between; align-items: center; gap: 4px; b { font-size: 11px; word-break: break-all; } }
  .ti-src {
    font-size: 9.5px; padding: 1px 5px; border-radius: 3px; flex: none;
    &.real { background: rgba(16, 185, 129, 0.22); color: #6ee7b7; }
    &.sample { background: rgba(245, 158, 11, 0.22); color: #fde68a; }
  }
  .ti-meta { display: flex; gap: 6px; font-size: 10px; color: #94a3b8; margin-top: 2px; flex-wrap: wrap; }
  .ti-exc-tag { color: #fca5a5; font-weight: 600; }
  .ti-desc { font-size: 10px; color: #cbd5e1; margin-top: 2px; line-height: 1.3; }
}
.rp-empty-mini { font-size: 11px; color: #94a3b8; padding: 4px; }

.rp-player-col { display: flex; flex-direction: column; gap: 7px; overflow-y: auto; min-width: 0; }
.rp-loading, .rp-placeholder { font-size: 12px; color: #93c5fd; padding: 18px 8px; text-align: center; }

.rp-source-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;
  padding: 5px 8px; border-radius: 5px; font-size: 11px;
  &.real { background: rgba(16, 185, 129, 0.14); border: 1px solid rgba(52, 211, 153, 0.48); .src-pill { color: #6ee7b7; font-weight: 700; } }
  &.sample { background: rgba(245, 158, 11, 0.16); border: 1px solid rgba(245, 158, 11, 0.6); .src-pill { color: #fde68a; font-weight: 700; } }
  .src-meta { color: #cbd5e1; b { color: #fff; } }
}
.rp-note-line { font-size: 10.5px; color: #94a3b8; }

.rp-empty-steps {
  padding: 10px; border-radius: 6px; background: rgba(15, 36, 62, 0.75); border: 1px dashed rgba(56, 189, 248, 0.35);
  font-size: 12px;
  p { margin: 0 0 8px; }
  .rp-empty-acts { display: flex; gap: 8px; flex-wrap: wrap; }
}

.rp-exc-banner {
  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;
  padding: 5px 9px; border-radius: 5px; font-size: 11.5px; font-weight: 600;
  background: rgba(185, 28, 28, 0.38); border: 1px solid #ef4444; color: #fecaca;
}
.rp-video-btn {
  padding: 4px 10px; border-radius: 5px; font-size: 11.5px; cursor: pointer; font-weight: 700;
  background: linear-gradient(90deg, #0369a1, #0284c7); border: 1px solid #38bdf8; color: #fff;
  &:hover { background: #0284c7; box-shadow: 0 0 10px rgba(56, 189, 248, 0.45); }
  &.mini { padding: 2px 8px; font-size: 11px; }
}
.rp-exc-chip-group { display: inline-flex; align-items: center; gap: 2px; }
.rp-exc-vid-mini {
  padding: 2px 6px; border-radius: 99px; font-size: 10.5px; cursor: pointer;
  background: rgba(2, 132, 199, 0.35); border: 1px solid #38bdf8; color: #e0f2fe;
  &:hover { background: #0284c7; color: #fff; }
}

.rp-controls {
  display: flex; align-items: center; gap: 6px; flex-wrap: wrap;
}
.rp-ctrl-btn {
  padding: 4px 10px; border-radius: 5px; font-size: 11.5px; cursor: pointer;
  background: rgba(12, 42, 72, 0.9); border: 1px solid rgba(56, 189, 248, 0.45); color: #e0f2fe;
  &:disabled { opacity: 0.4; cursor: not-allowed; }
  &.play { background: rgba(6, 90, 130, 0.95); border-color: #00e5ff; color: #fff; font-weight: 700; min-width: 72px; }
}
.rp-rate-group { display: inline-flex; border: 1px solid rgba(56, 189, 248, 0.4); border-radius: 5px; overflow: hidden; }
.rp-rate-btn {
  padding: 4px 8px; border: 0; background: rgba(8, 28, 52, 0.9); color: #93c5fd; font-size: 11px; cursor: pointer;
  &.active { background: #00b4d8; color: #041222; font-weight: 700; }
}
.rp-time-readout {
  margin-left: auto; text-align: right;
  b { display: block; font-size: 12px; color: #00e5ff; }
  small { font-size: 10px; color: #94a3b8; }
}

.rp-scrub-wrap { position: relative; padding: 6px 0 2px; }
.rp-slider { width: 100%; accent-color: #00e5ff; cursor: pointer; }
.rp-exc-markers { position: absolute; left: 6px; right: 6px; top: 0; height: 14px; pointer-events: none; }
.rp-exc-dot {
  position: absolute; transform: translateX(-50%); pointer-events: auto;
  width: 15px; height: 15px; border-radius: 50%; border: 1px solid #fecaca;
  background: #ef4444; color: #fff; font-size: 10px; font-weight: 800; line-height: 13px; padding: 0; cursor: pointer;
}

.rp-exc-list { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; .exc-lbl { font-size: 11px; color: #fca5a5; } }
.rp-exc-chip {
  padding: 2px 8px; border-radius: 99px; font-size: 10.5px; cursor: pointer;
  background: rgba(185, 28, 28, 0.3); border: 1px solid rgba(248, 113, 113, 0.65); color: #fecaca;
  &:hover { background: rgba(220, 38, 38, 0.55); color: #fff; }
}

.rp-current-step {
  display: flex; align-items: center; gap: 6px; flex-wrap: wrap;
  padding: 6px 8px; border-radius: 5px; background: rgba(10, 34, 62, 0.85); border: 1px solid rgba(0, 229, 255, 0.3);
  font-size: 11.5px;
  .cs-idx { color: #00e5ff; font-weight: 700; }
  .cs-sub { padding: 1px 5px; border-radius: 3px; background: rgba(56, 189, 248, 0.2); color: #7dd3fc; font-size: 10px; font-weight: 700; }
  .cs-stage { color: #6ee7b7; font-size: 11px; }
  .cs-msg { flex: 1; color: #f8fafc; }
  .cs-ts { color: #94a3b8; font-size: 10px; }
}

.rp-step-strip { display: flex; gap: 4px; overflow-x: auto; padding-bottom: 2px; }
.rp-step-pill {
  flex: none; display: inline-flex; align-items: center; gap: 4px;
  padding: 3px 7px; border-radius: 4px; font-size: 10px; cursor: pointer;
  background: rgba(10, 28, 50, 0.9); border: 1px solid rgba(56, 189, 248, 0.28); color: #94a3b8;
  em { font-style: normal; color: #7dd3fc; font-weight: 700; }
  &.done { color: #6ee7b7; border-color: rgba(52, 211, 153, 0.45); }
  &.active { background: #065a82; border-color: #00e5ff; color: #fff; font-weight: 600; }
  &.exception { border-color: #ef4444; color: #fecaca; background: rgba(127, 29, 29, 0.4); }
}

.rp-audit-box { font-size: 10.5px; }
.rp-link-btn {
  background: transparent; border: 0; color: #38bdf8; cursor: pointer; padding: 0; font-size: 11px; text-decoration: underline;
}
.rp-audit-list {
  margin-top: 4px; max-height: 76px; overflow-y: auto;
  background: rgba(4, 14, 30, 0.8); border: 1px solid rgba(56, 189, 248, 0.2); border-radius: 4px; padding: 4px 6px;
}
.rp-audit-row {
  display: flex; gap: 6px; font-size: 10px; color: #94a3b8; padding: 1px 0;
  b { color: #7dd3fc; }
  em { font-style: normal; color: #cbd5e1; }
}
</style>
