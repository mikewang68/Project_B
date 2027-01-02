<script setup lang="ts">
import { computed, getCurrentInstance, onBeforeUnmount, onMounted, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import { getActivePinia } from 'pinia'
import { alertApi } from '@/api/alerts'
import { mapAlertPage } from '@/adapters/alert'
import { taskReviewApi, type TaskTimelineItem, type TaskTimelineResult } from '@/api/taskReview'
import { ApiError } from '@/api/http'
import { createLatestGuard } from '@/composables/useLatestGuard'
import { useAuthStore } from '@/stores/auth'
import AiAdvisoryPanel from '@/components/shared/AiAdvisoryPanel.vue'
import { closeBpocModal, openTaskReplay, openVideoClipByTime } from '@/utils/bpocReplayVideoSdk'

interface RecentTaskItem {
  taskId: string
  area: string
  title: string
  risk: string
}

const auth = getActivePinia() ? useAuthStore() : null
const canVisit = (path: string): boolean => !auth || !auth.user || auth.canPage(path)
const hasRouter = Boolean(getCurrentInstance()?.appContext.config.globalProperties.$router)
const route = hasRouter ? useRoute() : null

const taskId = shallowRef('')
const loading = shallowRef(false)
const error = shallowRef('')
const result = shallowRef<TaskTimelineResult>()
const recentTasks = shallowRef<RecentTaskItem[]>([])
const recentLoading = shallowRef(false)
/** 回放游标：当前展示到第几个事件（纯前端状态，绝不触发任何控制写请求）。 */
const cursor = shallowRef(0)
const playing = shallowRef(false)
const speed = shallowRef(1)
const SPEEDS = [0.5, 1, 2, 4]
const TICK_MS = 1000
const TASK_ID_MAX_LEN = 128
const TASK_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/
const searchGuard = createLatestGuard()
const recentGuard = createLatestGuard()
let timer: number | undefined

function validateTaskId(id: string): string {
  if (!id) return '请输入工单号（TaskID）'
  if (id.length > TASK_ID_MAX_LEN) {
    return `工单号长度不能超过 ${TASK_ID_MAX_LEN} 个字符`
  }
  if (!TASK_ID_PATTERN.test(id)) {
    return '工单号格式不正确，仅支持以字母或数字开头，包含字母、数字及 _ . : -'
  }
  return ''
}

const timeline = computed<TaskTimelineItem[]>(() => result.value?.timeline ?? [])
const visibleEvents = computed<TaskTimelineItem[]>(() => timeline.value.slice(0, cursor.value))
const cursorEvent = computed<TaskTimelineItem | undefined>(() =>
  cursor.value <= 0 ? undefined : timeline.value[cursor.value - 1],
)
const maxIndex = computed(() => timeline.value.length)
/** 进度百分比，用于回放条轨道填充。 */
const progressPct = computed(() => maxIndex.value === 0 ? 0 : Math.round((cursor.value / maxIndex.value) * 100))
/** 查询过但没有任何事件：与「尚未输入工单号」的初始空态区分。 */
const hasQueried = computed(() => result.value !== undefined)
const videoOpening = shallowRef(false)

/** 联动 DTS 复现/视频提取所需上下文（优先取当前游标节点，其次首条告警，最后回落任务起止时间）。 */
const activeCursorAlert = computed(() => {
  const alerts = result.value?.alerts ?? []
  if (cursorEvent.value?.refId) {
    const matched = alerts.find((a) => a.alertId === cursorEvent.value?.refId)
    if (matched) return matched
  }
  return alerts[0]
})

const activeFocusTime = computed<string>(() =>
  cursorEvent.value?.at
  || activeCursorAlert.value?.occurredAt
  || result.value?.summary.startAt
  || result.value?.summary.endAt
  || result.value?.generatedAt
  || '',
)

const activeDeviceCode = computed<string | undefined>(() => {
  const fromAlert = activeCursorAlert.value?.deviceCode?.trim()
  if (fromAlert) return fromAlert
  const detail = cursorEvent.value?.detail ?? ''
  const matched = /\b((?:CRANE|CR|BC|TIPPER|TIP|VEH|SILO|LOADER|WB|ELV|RTG|EQ|LOCO)[A-Za-z0-9_-]*)\b/i.exec(detail)
  return matched?.[1]?.toUpperCase()
})

const activeAreaCode = computed<string | undefined>(() =>
  activeCursorAlert.value?.area?.trim() || undefined,
)

function handleOpenDtsReplay(): void {
  const currentTaskId = result.value?.taskId?.trim()
  if (!currentTaskId) return
  openTaskReplay({
    taskId: currentTaskId,
    systemCode: 'SCS',
    projectId: auth?.activeProjectId ?? undefined,
    regionId: auth?.activeRegionId ?? undefined,
    focusTime: activeFocusTime.value || undefined,
    mode: 'same-tab',
  })
}

async function handleOpenVideoClip(): Promise<void> {
  const currentTaskId = result.value?.taskId?.trim()
  const targetTime = activeFocusTime.value
  if (!currentTaskId || !targetTime || videoOpening.value) return
  videoOpening.value = true
  try {
    await openVideoClipByTime({
      systemCode: 'SCS',
      taskId: currentTaskId,
      targetTime,
      deviceCode: activeDeviceCode.value,
      areaCode: activeAreaCode.value,
      projectId: auth?.activeProjectId ?? undefined,
      regionId: auth?.activeRegionId ?? undefined,
      scsOrigin: typeof window !== 'undefined' ? window.location.origin : undefined,
      mode: 'modal-iframe',
    })
  } finally {
    videoOpening.value = false
  }
}

function stopTimer(): void {
  if (timer !== undefined) {
    window.clearInterval(timer)
    timer = undefined
  }
  playing.value = false
}

function startTimer(): void {
  stopTimer()
  if (timeline.value.length === 0) return
  if (cursor.value >= timeline.value.length) cursor.value = 0
  playing.value = true
  timer = window.setInterval(() => {
    if (cursor.value >= timeline.value.length) {
      stopTimer()
      return
    }
    cursor.value = cursor.value + 1
  }, Math.max(100, Math.round(TICK_MS / speed.value)))
}

async function search(): Promise<void> {
  const id = taskId.value.trim()
  const validationError = validateTaskId(id)
  if (validationError) {
    searchGuard.next()
    stopTimer()
    loading.value = false
    error.value = validationError
    result.value = undefined
    return
  }
  const token = searchGuard.next()
  loading.value = true
  error.value = ''
  stopTimer()
  try {
    const data = await taskReviewApi.timeline(id)
    if (!searchGuard.isLatest(token)) return
    result.value = data
    cursor.value = data.timeline.length
  } catch (cause) {
    if (!searchGuard.isLatest(token)) return
    error.value = cause instanceof ApiError ? cause.message : '任务复盘加载失败'
    result.value = undefined
  } finally {
    if (searchGuard.isLatest(token)) loading.value = false
  }
}

function togglePlay(): void {
  if (playing.value) {
    stopTimer()
    return
  }
  startTimer()
}

function resetCursor(): void {
  stopTimer()
  cursor.value = 0
}

function onSliderInput(value: number): void {
  stopTimer()
  cursor.value = Math.min(Math.max(0, Math.round(value)), maxIndex.value)
}

function changeSpeed(next: number): void {
  speed.value = next
  if (playing.value) startTimer()
}

function categoryLabel(category: string): string {
  switch (category) {
    case 'TASK': return '任务'
    case 'PERMIT': return '许可'
    case 'ALERT': return '告警'
    case 'OPERATION': return '操作'
    case 'AUDIT': return '审计'
    case 'EXTERNAL': return '外部工序'
    default: return category
  }
}

function formatTime(iso: string | null | undefined): string {
  if (!iso) return '—'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString('zh-CN', { hour12: false })
}

/** 只显示时分秒，用于回放条当前读数。 */
function formatClock(iso: string | null | undefined): string {
  if (!iso) return '--:--:--'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleTimeString('zh-CN', { hour12: false })
}

async function loadRecentTasks(): Promise<void> {
  const token = recentGuard.next()
  if (!auth?.user || !auth.canPage('/alarms')) {
    recentTasks.value = []
    recentLoading.value = false
    return
  }
  recentLoading.value = true
  try {
    const page = mapAlertPage(await alertApi.getAlerts({ page: 1, pageSize: 20 }))
    if (!recentGuard.isLatest(token)) return
    const seen = new Set<string>()
    const list: RecentTaskItem[] = []
    for (const item of page.list) {
      const tid = item.taskId?.trim()
      if (!tid || !TASK_ID_PATTERN.test(tid) || seen.has(tid)) continue
      seen.add(tid)
      list.push({
        taskId: tid,
        area: item.area?.trim() || '',
        title: item.title?.trim() || '',
        risk: item.risk || '',
      })
      if (list.length >= 8) break
    }
    recentTasks.value = list
  } catch {
    if (!recentGuard.isLatest(token)) return
    // 静默降级：无权限或接口不可用时不弹错，保留手动输入
    recentTasks.value = []
  } finally {
    if (recentGuard.isLatest(token)) recentLoading.value = false
  }
}

function selectRecentTask(id: string): void {
  const normalized = id.trim()
  if (!normalized || loading.value) return
  taskId.value = normalized
  void search()
}

function applyRouteTaskId(raw: unknown): void {
  const q = typeof raw === 'string' ? raw.trim() : ''
  if (!q) return
  const validationError = validateTaskId(q)
  if (validationError) {
    searchGuard.next()
    stopTimer()
    loading.value = false
    taskId.value = q
    error.value = validationError
    result.value = undefined
    return
  }
  if (q === result.value?.taskId && !loading.value && !error.value) return
  taskId.value = q
  void search()
}

onMounted(() => {
  void loadRecentTasks()
  if (route) applyRouteTaskId(route.query.taskId)
})

if (route) {
  watch(() => route.query.taskId, (next) => {
    applyRouteTaskId(next)
  })
}

onBeforeUnmount(() => {
  searchGuard.next()
  recentGuard.next()
  stopTimer()
  closeBpocModal()
})
</script>

<template>
  <section class="page-content task-review-page">
    <!-- 页头：一眼看出这是只读回放 -->
    <div class="dashboard-card tr-header">
      <div class="tr-header__main">
        <strong>任务主线复盘（工单号 / TaskID）</strong>
        <p>串起任务下发、工序执行、状态变化、告警与操作日志</p>
      </div>
      <div class="tr-header__side">
        <span class="tr-readonly-badge">只读回放 · 不下发任何控制指令</span>
        <RouterLink v-if="canVisit('/operations')" to="/operations">返回运维监控 ↗</RouterLink>
        <RouterLink v-else-if="canVisit('/alarms')" to="/alarms">返回告警中心 ↗</RouterLink>
      </div>
    </div>

    <div class="dashboard-card tr-search-card">
      <form class="tr-search" @submit.prevent="search">
        <label>工单号（TaskID）
          <input v-model="taskId" maxlength="128" placeholder="如 TL-GY000101" :disabled="loading" />
        </label>
        <button type="submit" :disabled="loading">{{ loading ? '查询中…' : '查询复盘' }}</button>
      </form>

      <div class="tr-recent" data-testid="recent-tasks-section">
        <div class="tr-recent__head">
          <span class="tr-recent__label">最近关联工单（点击即查）</span>
          <small v-if="recentTasks.length" class="tr-recent__count">已从近期告警提取 {{ recentTasks.length }} 笔真实工单</small>
        </div>
        <div v-if="recentTasks.length" class="tr-recent__chips" role="group" aria-label="最近关联工单快捷选择">
          <button
            v-for="item in recentTasks"
            :key="item.taskId"
            type="button"
            class="tr-task-chip"
            :class="{ 'is-active': taskId.trim() === item.taskId }"
            :disabled="loading"
            :title="`${item.taskId}${item.area ? ` · ${item.area}` : ''}${item.title ? ` · ${item.title}` : ''}`"
            data-testid="recent-task-chip"
            @click="selectRecentTask(item.taskId)"
          >
            <span class="tr-task-chip__id">{{ item.taskId }}</span>
            <small v-if="item.area || item.title" class="tr-task-chip__meta">
              {{ item.area || item.title }}
            </small>
          </button>
        </div>
        <p v-else-if="!recentLoading" class="tr-recent__hint" data-testid="recent-tasks-hint">
          当前暂无可自动提取的近期关联工单；请在上方输入工单号查询（常见格式如 <code>TASK-SCS-JOINT-20261229A</code>、<code>TL-GY000101</code>）。
        </p>
      </div>
    </div>

    <!-- 状态一：接口失败（带重试） -->
    <div v-if="error" class="dashboard-card tr-state tr-state--error" role="alert">
      <p>{{ error }}</p>
      <button type="button" :disabled="loading" @click="search">重试</button>
    </div>

    <!-- 状态二：加载中 -->
    <div v-else-if="loading" class="dashboard-card tr-state">
      <p>正在加载该工单的复盘数据…</p>
    </div>

    <!-- 状态三：尚未输入工单号 -->
    <div v-else-if="!hasQueried" class="dashboard-card tr-state tr-state--empty">
      <p>请输入工单号（TaskID）后点击「查询复盘」，即可查看该工单的只读时间轴与关联告警。</p>
    </div>

    <template v-else-if="result">
      <!-- ① 汇总卡片 -->
      <div class="dashboard-card tr-summary">
        <div class="tr-stat"><span>事件总数</span><strong>{{ result.summary.eventCount }}</strong></div>
        <div class="tr-stat"><span>关联告警</span><strong>{{ result.summary.alertCount }}</strong></div>
        <div class="tr-stat"><span>操作留痕</span><strong>{{ result.summary.operationCount }}</strong></div>
        <div class="tr-stat tr-stat--wide"><span>起始时间</span><strong>{{ formatTime(result.summary.startAt) }}</strong></div>
        <div class="tr-stat tr-stat--wide"><span>结束时间</span><strong>{{ formatTime(result.summary.endAt) }}</strong></div>
        <div class="tr-stat tr-stat--readonly"><span>边界</span><strong>只读回放</strong></div>
      </div>

      <!-- 跨系统只读联动（零 _blank 新开窗，只读角色可用） -->
      <div class="dashboard-card tr-cross-actions">
        <div class="tr-cross-actions__info">
          <strong>DTS 三维复现与视频取证</strong>
          <span>仅只读展示，不动业务库、不控真实设备</span>
        </div>
        <div class="tr-cross-actions__buttons">
          <button type="button" class="tr-btn tr-btn--primary" @click="handleOpenDtsReplay">
            三维纯动画复现（DTS）
          </button>
          <button
            type="button"
            class="tr-btn"
            :disabled="!activeFocusTime || videoOpening"
            @click="handleOpenVideoClip"
          >
            {{ videoOpening ? '加载视频中…' : '提取视频' }}
          </button>
        </div>
      </div>

      <AiAdvisoryPanel
        target-type="task"
        :target-id="result.taskId"
        title="AI 复盘智能摘要"
        button-label="生成 AI 摘要"
      />

      <ul v-if="result.warnings.length" class="dashboard-card tr-warnings">
        <li v-for="(w, i) in result.warnings" :key="i">{{ w }}</li>
      </ul>

      <!-- 状态四：无数据 -->
      <div v-if="result.timeline.length === 0" class="dashboard-card tr-state tr-state--empty">
        <p>该工单暂无时间轴事件（可能未关联告警/审计/工艺工序，或均已降级）。</p>
      </div>

      <template v-else>
        <!-- ② 回放条 -->
        <div class="dashboard-card tr-player">
          <div class="tr-player__head">
            <span class="tr-player__title">只读回放</span>
            <span class="tr-player__readout">
              游标 <b>{{ cursor }}</b> / {{ maxIndex }}
              <em v-if="cursorEvent">{{ formatClock(cursorEvent.at) }}</em>
            </span>
          </div>

          <div class="tr-player__controls">
            <button type="button" class="tr-btn tr-btn--primary" @click="togglePlay">
              {{ playing ? '暂停' : '播放' }}
            </button>
            <button type="button" class="tr-btn" @click="resetCursor">重置</button>
            <span class="tr-speed" role="group" aria-label="回放倍速">
              <button
                v-for="s in SPEEDS" :key="s" type="button"
                :class="['tr-speed__btn', { 'is-active': speed === s }]"
                :aria-pressed="speed === s"
                @click="changeSpeed(s)"
              >{{ s }}x</button>
            </span>
          </div>

          <div class="tr-track">
            <div class="tr-track__fill" :style="{ width: progressPct + '%' }" />
            <input
              class="tr-slider" type="range" min="0" :max="maxIndex" :value="cursor"
              aria-label="只读时间轴回放游标"
              @input="onSliderInput(Number(($event.target as HTMLInputElement).value))"
            />
          </div>

          <p v-if="cursorEvent" class="tr-cursor-event">
            <span class="tr-cat" :data-cat="cursorEvent.category">{{ categoryLabel(cursorEvent.category) }}</span>
            {{ cursorEvent.title }} · {{ formatTime(cursorEvent.at) }}
          </p>
        </div>

        <!-- ③ 关联告警 -->
        <div class="dashboard-card tr-alerts">
          <h3>关联告警（{{ result.alerts.length }}）</h3>
          <p v-if="result.alerts.length === 0" class="tr-empty-inline">该工单暂无关联告警。</p>
          <div v-else class="tr-table-scroll">
            <table>
              <thead>
                <tr><th>告警号</th><th>标题</th><th>等级</th><th>状态</th><th>设备</th><th>区域</th><th>发生时间</th></tr>
              </thead>
              <tbody>
                <tr v-for="a in result.alerts" :key="a.alertId">
                  <td class="tr-mono">{{ a.alertId }}</td>
                  <td class="tr-wrap">{{ a.title }}</td>
                  <td>{{ a.risk }}</td>
                  <td>{{ a.status }}</td>
                  <td class="tr-mono">{{ a.deviceCode ?? '—' }}</td>
                  <td>{{ a.area ?? '—' }}</td>
                  <td class="tr-nowrap">{{ formatTime(a.occurredAt) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- ④ 事件明细 -->
        <div class="dashboard-card tr-events">
          <h3>事件明细（游标之前 {{ visibleEvents.length }} / {{ timeline.length }}）</h3>
          <p v-if="visibleEvents.length === 0" class="tr-empty-inline">
            游标位于起点，拖动滑块或点击「播放」查看事件。
          </p>
          <div v-else class="tr-table-scroll">
            <table>
              <thead>
                <tr><th>时间</th><th>分类</th><th>类型</th><th>标题</th><th>明细</th><th>来源</th></tr>
              </thead>
              <tbody>
                <tr
                  v-for="item in visibleEvents" :key="`${item.seq}-${item.refId}`"
                  :class="{ 'is-cursor': cursorEvent && item.seq === cursorEvent.seq }"
                >
                  <td class="tr-nowrap">{{ formatTime(item.at) }}</td>
                  <td><span class="tr-cat" :data-cat="item.category">{{ categoryLabel(item.category) }}</span></td>
                  <td class="tr-mono">{{ item.type }}</td>
                  <td class="tr-wrap">{{ item.title }}</td>
                  <td class="tr-wrap">{{ item.detail }}</td>
                  <td class="tr-mono">{{ item.source }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </template>
    </template>
  </section>
</template>

<style scoped>
.task-review-page { display: flex; flex-direction: column; gap: 14px; }

/* ---- 页头 ---- */
.tr-header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; padding: 14px 18px; }
.tr-header__main strong { font-size: 15px; }
.tr-header__main p { margin: 5px 0 0; font-size: 12.5px; color: var(--color-text-secondary); }
.tr-header__side { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.tr-header__side a { color: var(--color-primary); text-decoration: none; font-size: 12.5px; white-space: nowrap; }
.tr-header__side a:hover { color: var(--color-primary-hover); }
.tr-readonly-badge { font-size: 12px; padding: 3px 10px; border-radius: 999px; background: var(--color-primary-soft); color: var(--color-primary); white-space: nowrap; }

/* ---- 查询栏与最近工单快捷胶囊 ---- */
.tr-search-card { padding: 14px 16px; display: flex; flex-direction: column; gap: 12px; }
.tr-search { display: flex; align-items: flex-end; gap: 12px; font-size: 12.5px; flex-wrap: wrap; }
.tr-search label { display: flex; flex-direction: column; gap: 5px; color: var(--color-text-secondary); min-width: 260px; flex: 1 1 260px; }
.tr-search input { height: 34px; border: 1px solid var(--color-border); border-radius: var(--radius-button); padding: 0 9px; font-size: 12.5px; background: #fff; color: var(--color-text); transition: border-color var(--app-transition); }
.tr-search input:focus-visible { outline: none; border-color: var(--color-primary); box-shadow: var(--app-focus-shadow); }
.tr-search input:disabled { background: var(--app-surface-secondary); color: var(--app-text-disabled); }
.tr-search button { height: 34px; padding: 0 16px; border-radius: var(--radius-button); border: 1px solid var(--color-primary); background: var(--color-primary); color: #fff; font-size: 12.5px; font-weight: 500; cursor: pointer; white-space: nowrap; transition: background var(--app-transition); }
.tr-search button:hover:not(:disabled) { background: var(--color-primary-hover); }
.tr-search button:disabled { opacity: .45; cursor: not-allowed; }

.tr-recent { padding-top: 10px; border-top: 1px solid var(--color-divider); display: flex; flex-direction: column; gap: 8px; }
.tr-recent__head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.tr-recent__label { font-size: 12px; font-weight: 650; color: var(--color-text-secondary); }
.tr-recent__count { font-size: 11.5px; color: var(--color-text-tertiary); }
.tr-recent__chips { display: flex; flex-wrap: wrap; gap: 8px; }
.tr-task-chip { display: inline-flex; align-items: center; gap: 7px; max-width: 100%; min-height: 30px; padding: 4px 11px; border: 1px solid var(--color-border); border-radius: 999px; background: var(--app-surface-secondary); color: var(--color-text); font-size: 12px; cursor: pointer; transition: border-color var(--app-transition), background-color var(--app-transition), color var(--app-transition), transform var(--app-transition); }
.tr-task-chip:hover:not(:disabled) { border-color: var(--app-clickable-hover-border); background: var(--color-primary-soft); color: var(--color-primary); transform: translateY(-1px); }
.tr-task-chip:focus-visible { outline: 2px solid var(--color-primary); outline-offset: 2px; }
.tr-task-chip.is-active { border-color: var(--color-primary); background: var(--color-primary-soft); color: var(--color-primary); }
.tr-task-chip:disabled { opacity: .5; cursor: not-allowed; }
.tr-task-chip__id { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-weight: 650; font-size: 12px; }
.tr-task-chip__meta { max-width: 140px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--color-text-tertiary); font-size: 11.5px; }
.tr-task-chip.is-active .tr-task-chip__meta,
.tr-task-chip:hover:not(:disabled) .tr-task-chip__meta { color: var(--color-primary); opacity: .85; }
.tr-recent__hint { margin: 0; font-size: 12px; color: var(--color-text-tertiary); line-height: 1.5; }
.tr-recent__hint code { padding: 1px 5px; border-radius: 4px; background: var(--app-surface-secondary); border: 1px solid var(--color-border); font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 11.5px; color: var(--color-text-secondary); }

/* ---- 四种状态 ---- */
.tr-state { padding: 26px 18px; text-align: center; color: var(--color-text-secondary); font-size: 13px; display: flex; flex-direction: column; align-items: center; gap: 10px; }
.tr-state p { margin: 0; }
.tr-state--empty { color: var(--color-text-tertiary); }
.tr-state--error { background: var(--color-danger-soft); color: var(--color-danger); }
.tr-state--error button { height: 30px; padding: 0 14px; border-radius: var(--radius-button); border: 1px solid var(--color-danger); background: #fff; color: var(--color-danger); font-size: 12.5px; cursor: pointer; }
.tr-state--error button:hover:not(:disabled) { background: var(--color-danger); color: #fff; }
.tr-state--error button:disabled { opacity: .45; cursor: not-allowed; }

/* ---- 汇总卡片 ---- */
.tr-summary { display: grid; grid-template-columns: repeat(auto-fit, minmax(132px, 1fr)); gap: 12px; padding: 14px 16px; }
.tr-stat { display: flex; flex-direction: column; gap: 4px; min-width: 0; font-size: 12.5px; color: var(--color-text-secondary); }
.tr-stat strong { font-size: 16px; color: var(--color-text); font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.tr-stat--wide strong { font-size: 13px; }
.tr-stat--readonly strong { color: var(--color-primary); font-size: 14px; }

/* ---- 跨系统只读联动栏 ---- */
.tr-cross-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; padding: 12px 16px; }
.tr-cross-actions__info { display: flex; flex-direction: column; gap: 3px; }
.tr-cross-actions__info strong { font-size: 13px; color: var(--color-text); }
.tr-cross-actions__info span { font-size: 12px; color: var(--color-text-secondary); }
.tr-cross-actions__buttons { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.tr-warnings { margin: 0; padding: 12px 18px 12px 32px; font-size: 12.5px; color: var(--app-color-warning); background: var(--app-color-warning-light); border-radius: var(--radius-card); }

/* ---- 回放条 ---- */
.tr-player { padding: 14px 16px; display: flex; flex-direction: column; gap: 10px; }
.tr-player__head { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.tr-player__title { font-size: 13px; font-weight: 650; color: var(--color-text); }
.tr-player__readout { font-size: 12.5px; color: var(--color-text-secondary); font-variant-numeric: tabular-nums; }
.tr-player__readout b { color: var(--color-text); }
.tr-player__readout em { margin-left: 8px; font-style: normal; color: var(--color-primary); }
.tr-player__controls { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tr-btn { height: 30px; padding: 0 12px; border-radius: var(--radius-button); border: 1px solid var(--color-border); background: #fff; cursor: pointer; font-size: 12.5px; white-space: nowrap; transition: border-color var(--app-transition), color var(--app-transition); }
.tr-btn:hover { border-color: var(--app-clickable-hover-border); color: var(--color-primary); }
.tr-btn--primary { border-color: var(--color-primary); background: var(--color-primary); color: #fff; }
.tr-btn--primary:hover { background: var(--color-primary-hover); border-color: var(--color-primary-hover); color: #fff; }
.tr-speed { display: inline-flex; align-items: center; gap: 4px; margin-left: auto; color: var(--color-text-secondary); font-size: 12.5px; }
.tr-speed__btn { height: 28px; min-width: 40px; padding: 0 8px; border-radius: var(--radius-button); border: 1px solid var(--color-border); background: #fff; cursor: pointer; font-size: 12.5px; font-variant-numeric: tabular-nums; white-space: nowrap; transition: border-color var(--app-transition), color var(--app-transition); }
.tr-speed__btn:hover { border-color: var(--app-clickable-hover-border); color: var(--color-primary); }
.tr-speed__btn.is-active { border-color: var(--color-primary); background: var(--color-primary-soft); color: var(--color-primary); }

.tr-track { position: relative; height: 22px; display: flex; align-items: center; }
.tr-track__fill { position: absolute; left: 0; top: 50%; height: 4px; transform: translateY(-50%); background: var(--color-primary); border-radius: 999px; pointer-events: none; }
.tr-slider { position: relative; width: 100%; margin: 0; background: transparent; accent-color: var(--color-primary); cursor: pointer; }
.tr-cursor-event { margin: 0; font-size: 12.5px; color: var(--color-text-secondary); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; overflow-wrap: anywhere; }

/* ---- 分类标签（复用现有语义色） ---- */
.tr-cat { display: inline-flex; align-items: center; height: 20px; padding: 0 8px; border-radius: 999px; font-size: 11.5px; white-space: nowrap; background: var(--app-color-info-light); color: var(--color-info); }
.tr-cat[data-cat='TASK'] { background: var(--color-primary-soft); color: var(--color-primary); }
.tr-cat[data-cat='PERMIT'] { background: var(--app-color-success-light); color: var(--color-success); }
.tr-cat[data-cat='ALERT'] { background: var(--color-danger-soft); color: var(--color-danger); }
.tr-cat[data-cat='OPERATION'] { background: var(--app-color-warning-light); color: var(--app-color-warning); }
.tr-cat[data-cat='AUDIT'] { background: var(--app-color-info-light); color: var(--color-info); }
.tr-cat[data-cat='EXTERNAL'] { background: var(--app-surface-secondary); color: var(--color-text-secondary); border: 1px solid var(--color-border); }

/* ---- 表格 ---- */
.tr-alerts, .tr-events { padding: 12px 16px; min-width: 0; }
.tr-alerts h3, .tr-events h3 { margin: 0 0 10px; font-size: 14px; }
.tr-empty-inline { color: var(--color-text-tertiary); font-size: 12.5px; margin: 6px 0 0; }
.tr-table-scroll { overflow-x: auto; }
.tr-table-scroll table { width: 100%; border-collapse: collapse; font-size: 12.5px; }
.tr-table-scroll th, .tr-table-scroll td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--color-divider); vertical-align: top; }
.tr-table-scroll th { background: var(--app-surface-secondary); color: var(--color-text-secondary); font-weight: 600; white-space: nowrap; }
.tr-table-scroll tbody tr.is-cursor { background: var(--app-selected-bg); }
.tr-nowrap { white-space: nowrap; }
.tr-wrap { overflow-wrap: anywhere; min-width: 160px; }
.tr-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }

@media (max-width: 640px) {
  .tr-search label { min-width: 100%; }
  .tr-speed { margin-left: 0; }
}
</style>
