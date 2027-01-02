<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox, ElPagination } from 'element-plus/es'
import 'element-plus/es/components/pagination/style/css'
import AlertOverview from '@/components/alerts/AlertOverview.vue'
import AlertFilters, { type AlertFilterState } from '@/components/alerts/AlertFilters.vue'
import AlertTable from '@/components/alerts/AlertTable.vue'
import AlertDetailDrawer from '@/components/alerts/AlertDetailDrawer.vue'
import AlertAssignDialog from '@/components/alerts/AlertAssignDialog.vue'
import TreatmentDialog from '@/components/alerts/TreatmentDialog.vue'
import AlertReviewDialog from '@/components/alerts/AlertReviewDialog.vue'
import { alertApi, type AssignPayload, type TreatmentPayload } from '@/api/alerts'
import { ApiError } from '@/api/http'
import { downloadFile } from '@/api/download'
import { isAlertEvent } from '@/api/live'
import { createLatestGuard } from '@/composables/useLatestGuard'
import { mapAlertMetricsDto, mapAlertPage, mapAlertEvent, nextRiskLevel } from '@/adapters/alert'
import { useLiveStore } from '@/stores/live'
import {
  ALERT_RISKS,
  ALERT_SOURCES,
  ALERT_STATUSES,
  ALERT_STATUS_GROUPS,
  type AlertEvent,
  type AlertMetricKey,
  type AlertMetrics,
} from '@/types/alert'

const router = useRouter()
const route = useRoute()
const liveStore = useLiveStore()

// 告警数据只从业务服务恢复；请求失败时保留错误状态，不生成替代告警。

const EMPTY_METRICS: AlertMetrics = { total: 0, pending: 0, active: 0, severe: 0, urgent: 0, closed: 0 }

const DEFAULT_FILTERS: Readonly<AlertFilterState> = {
  keyword: '', timeRange: '全部', area: '全部', eventType: '全部',
  risk: '全部', status: '全部', assignee: '全部', source: '全部',
  deviceCode: '', from: '', to: '',
}
/** 顶部指标卡片对应的筛选条件，保证点开后的条数与卡片数字一致 */
const METRIC_FILTERS: Record<AlertMetricKey, Partial<AlertFilterState>> = {
  total: {},
  pending: { status: '待确认' },
  active: { status: '已确认未关闭' },
  severe: { risk: '严重', status: '未关闭' },
  urgent: { risk: '紧急', status: '未关闭' },
  closed: { status: '已关闭' },
}
const filters = reactive<AlertFilterState>({ ...DEFAULT_FILTERS })
const highRiskPreset = shallowRef(false)
const presetLabel = computed(() => {
  if (!highRiskPreset.value) return ''
  return filters.status === '全部'
    ? '高风险事件（紧急 + 严重）'
    : `高风险事件（紧急 + 严重 · ${filters.status}）`
})

const VALID_STATUS_VALUES = new Set<string>([...ALERT_STATUS_GROUPS, ...ALERT_STATUSES])
const VALID_RISK_VALUES = new Set<string>(ALERT_RISKS)
const VALID_SOURCE_VALUES = new Set<string>(ALERT_SOURCES)
const VALID_TIME_RANGES = new Set<string>(['近2小时', '近4小时'])
const FILTER_QUERY_KEYS = [
  'preset', 'keyword', 'risk', 'status', 'area', 'eventType',
  'assignee', 'source', 'timeRange', 'deviceCode', 'from', 'to',
] as const

function queryParam(name: string): string {
  const raw = route.query[name]
  return typeof raw === 'string' ? raw.trim() : ''
}

function isValidDateInput(value: string): boolean {
  return Boolean(value) && !Number.isNaN(Date.parse(value))
}

function toIsoOrUndefined(value: string): string | undefined {
  const trimmed = value.trim()
  if (!trimmed) return undefined
  const ms = Date.parse(trimmed)
  return Number.isNaN(ms) ? undefined : new Date(ms).toISOString()
}

function compareTimeDesc(aTime: string, bTime: string): number {
  const aMs = Date.parse(aTime)
  const bMs = Date.parse(bTime)
  if (!Number.isNaN(aMs) && !Number.isNaN(bMs) && aMs !== bMs) {
    return bMs - aMs
  }
  return bTime.localeCompare(aTime)
}

interface CsvRecord {
  raw: string
  cells: string[]
}

/** 按 RFC 4180 解析 CSV 记录，正确保留含逗号、双引号转义或换行的引号字段。 */
function parseCsvRecords(csvText: string): CsvRecord[] {
  const text = csvText.replace(/^\uFEFF/, '')
  const records: CsvRecord[] = []
  let inQuotes = false
  let recordStart = 0
  let cellStart = 0
  let cells: string[] = []
  let currentCell = ''
  let hasCell = false

  const flushRecord = (endIdx: number) => {
    const raw = text.slice(recordStart, endIdx)
    if (!raw && !hasCell) return
    cells.push(currentCell)
    records.push({ raw, cells })
    cells = []
    currentCell = ''
    hasCell = false
  }

  for (let i = 0; i < text.length; i++) {
    const ch = text[i]!
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          currentCell += '"'
          i++
        } else {
          inQuotes = false
        }
      } else {
        currentCell += ch
      }
      continue
    }

    if (ch === '"' && i === cellStart) {
      inQuotes = true
      hasCell = true
    } else if (ch === ',') {
      cells.push(currentCell)
      currentCell = ''
      hasCell = true
      cellStart = i + 1
    } else if (ch === '\r' || ch === '\n') {
      flushRecord(i)
      if (ch === '\r' && text[i + 1] === '\n') i++
      recordStart = i + 1
      cellStart = i + 1
    } else {
      currentCell += ch
      hasCell = true
    }
  }

  if (recordStart < text.length || hasCell) {
    flushRecord(text.length)
  }

  return records
}

async function readBlobText(blob: Blob): Promise<string> {
  if (typeof blob.text === 'function') return blob.text()
  if (typeof blob.arrayBuffer === 'function') {
    return new TextDecoder('utf-8').decode(await blob.arrayBuffer())
  }
  return new Promise<string>((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result ?? ''))
    reader.onerror = () => reject(reader.error ?? new Error('读取台账文件失败'))
    reader.readAsText(blob, 'utf-8')
  })
}

function mergeHighRiskCsv(urgentCsv: string, severeCsv: string): string {
  const urgentRecords = parseCsvRecords(urgentCsv)
  const severeRecords = parseCsvRecords(severeCsv)
  const header = urgentRecords[0] ?? severeRecords[0]
  if (!header) return '\uFEFF'

  const detectedTimeIdx = header.cells.findIndex((col) => col.trim() === '发生时间')
  const timeColIndex = detectedTimeIdx >= 0 ? detectedTimeIdx : 7

  const seen = new Set<string>()
  const deduped = [...urgentRecords.slice(1), ...severeRecords.slice(1)]
    .filter((rec) => {
      const id = (rec.cells[0] ?? '').trim()
      const key = id || rec.raw
      if (seen.has(key)) return false
      seen.add(key)
      return true
    })
    .sort((a, b) => compareTimeDesc((a.cells[timeColIndex] ?? '').trim(), (b.cells[timeColIndex] ?? '').trim()))

  const lines = [header.raw, ...deduped.map((rec) => rec.raw)]
  return `\uFEFF${lines.join('\r\n')}\r\n`
}

function routeFilterSignature(): string {
  return FILTER_QUERY_KEYS.map((key) => `${key}=${queryParam(key)}`).join('&')
}

/** 将首页 KPI / 跨模块跳转带入的路由查询参数解析到筛选器，保证落地即生效并回显。 */
function applyRouteFilters(): void {
  Object.assign(filters, DEFAULT_FILTERS)
  highRiskPreset.value = false

  const preset = queryParam('preset')
  const keyword = queryParam('keyword')
  const risk = queryParam('risk')
  const status = queryParam('status')
  const area = queryParam('area')
  const eventType = queryParam('eventType')
  const assignee = queryParam('assignee')
  const source = queryParam('source')
  const timeRange = queryParam('timeRange')
  const deviceCode = queryParam('deviceCode')
  const from = queryParam('from')
  const to = queryParam('to')

  if (keyword) filters.keyword = keyword
  if (risk && VALID_RISK_VALUES.has(risk)) filters.risk = risk
  if (status && VALID_STATUS_VALUES.has(status)) filters.status = status
  if (area) filters.area = area
  if (eventType) filters.eventType = eventType
  if (assignee) filters.assignee = assignee
  if (source && VALID_SOURCE_VALUES.has(source)) filters.source = source
  if (timeRange && VALID_TIME_RANGES.has(timeRange)) filters.timeRange = timeRange
  if (deviceCode) filters.deviceCode = deviceCode
  if (isValidDateInput(from)) filters.from = from
  if (isValidDateInput(to)) filters.to = to

  if (preset === 'high-risk' && filters.risk === '全部') {
    highRiskPreset.value = true
    if (filters.status === '全部') filters.status = '未关闭'
  }
}

applyRouteFilters()
let lastFilterQuerySignature = routeFilterSignature()

const selectedMetric = computed(() => {
  if (highRiskPreset.value) return undefined
  return (Object.keys(METRIC_FILTERS) as AlertMetricKey[]).find((key) => {
    const expected = { ...DEFAULT_FILTERS, ...METRIC_FILTERS[key] }
    return (Object.keys(expected) as Array<keyof AlertFilterState>).every((field) => filters[field] === expected[field])
  })
})

// ---- 服务端状态 ----
const metrics = ref<AlertMetrics>({ ...EMPTY_METRICS })
const alerts = ref<AlertEvent[]>([])
const optionAlerts = ref<AlertEvent[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(10)
const listLoading = ref(false)
const metricsLoading = ref(false)
const listError = ref('')
const exporting = ref(false)

// ---- 详情抽屉 ----
const drawerVisible = ref(false)
const current = ref<AlertEvent>()
const detailLoading = ref(false)
const actionPending = ref(false)
const deepLinkError = ref('')

// ---- Dialog ----
const assignVisible = ref(false)
const assignMode = ref<'派单' | '转派'>('派单')
const treatmentVisible = ref(false)
const reviewVisible = ref(false)

let filterTimer: number | undefined

function errorMessage(cause: unknown, fallback: string): string {
  return cause instanceof Error && cause.message ? cause.message : fallback
}

// ---------- 查询 ----------
function buildListParams() {
  return {
    keyword: filters.keyword.trim() || undefined,
    risk: filters.risk !== '全部' ? filters.risk : undefined,
    status: filters.status !== '全部' ? filters.status : undefined,
    area: filters.area !== '全部' ? filters.area : undefined,
    eventType: filters.eventType !== '全部' ? filters.eventType : undefined,
    assignee: filters.assignee !== '全部' ? filters.assignee : undefined,
    source: filters.source !== '全部' ? filters.source : undefined,
    timeRange: filters.timeRange !== '全部' ? filters.timeRange : undefined,
    deviceCode: filters.deviceCode.trim() || undefined,
    from: toIsoOrUndefined(filters.from),
    to: toIsoOrUndefined(filters.to),
    page: page.value,
    pageSize: pageSize.value,
  }
}

async function exportLedger(): Promise<void> {
  if (exporting.value) return
  exporting.value = true
  try {
    const base = buildListParams()
    let csv: Blob
    if (highRiskPreset.value && filters.risk === '全部') {
      const [urgentBlob, severeBlob] = await Promise.all([
        alertApi.exportLedger({ ...base, risk: '紧急' }),
        alertApi.exportLedger({ ...base, risk: '严重' }),
      ])
      const [urgentText, severeText] = await Promise.all([
        readBlobText(urgentBlob),
        readBlobText(severeBlob),
      ])
      const mergedCsv = mergeHighRiskCsv(urgentText, severeText)
      csv = new Blob([mergedCsv], { type: 'text/csv;charset=utf-8' })
    } else {
      csv = await alertApi.exportLedger(base)
    }
    downloadFile(csv, '安全事件台账.csv')
  } catch (cause) {
    ElMessage.error(errorMessage(cause, '台账导出失败'))
  } finally {
    exporting.value = false
  }
}

const listGuard = createLatestGuard()
const metricsGuard = createLatestGuard()
const detailGuard = createLatestGuard()

async function loadMetrics(silent = false): Promise<void> {
  const token = metricsGuard.next()
  if (!silent) metricsLoading.value = true
  try {
    const dto = await alertApi.getAlertMetrics()
    if (!metricsGuard.isLatest(token)) return
    metrics.value = mapAlertMetricsDto(dto)
  } catch (cause) {
    if (!metricsGuard.isLatest(token)) return
    if (silent) return
    metrics.value = { ...EMPTY_METRICS }
    ElMessage.error(errorMessage(cause, '告警指标加载失败'))
  } finally {
    if (!silent) metricsLoading.value = false
  }
}

async function loadList(silent = false): Promise<void> {
  const token = listGuard.next()
  if (!silent) {
    listLoading.value = true
    listError.value = ''
  }
  try {
    if (highRiskPreset.value && filters.risk === '全部') {
      const base = buildListParams()
      const [urgentRes, severeRes] = await Promise.all([
        alertApi.getAlerts({ ...base, risk: '紧急', page: 1, pageSize: 200 }),
        alertApi.getAlerts({ ...base, risk: '严重', page: 1, pageSize: 200 }),
      ])
      if (!listGuard.isLatest(token)) return
      const seen = new Set<string>()
      const merged = [...mapAlertPage(urgentRes).list, ...mapAlertPage(severeRes).list]
        .filter((item) => {
          if (seen.has(item.id)) return false
          seen.add(item.id)
          return true
        })
        .sort((a, b) => compareTimeDesc(a.occurredAt || a.time || '', b.occurredAt || b.time || ''))
      const maxPage = Math.max(1, Math.ceil(merged.length / pageSize.value))
      if (page.value > maxPage) page.value = maxPage
      const start = (page.value - 1) * pageSize.value
      alerts.value = merged.slice(start, start + pageSize.value)
      total.value = merged.length
      listError.value = ''
      return
    }
    const result = mapAlertPage(await alertApi.getAlerts(buildListParams()))
    if (!listGuard.isLatest(token)) return
    alerts.value = result.list
    total.value = result.total
    page.value = result.page
    pageSize.value = result.pageSize
    listError.value = ''
  } catch (cause) {
    if (!listGuard.isLatest(token)) return
    // 静默刷新失败时保留已有数据，避免后台抖动把表格清空或弹错。
    if (silent) return
    alerts.value = []
    total.value = 0
    listError.value = errorMessage(cause, '告警列表加载失败')
  } finally {
    if (!silent) listLoading.value = false
  }
}

/** 筛选下拉选项只需要字段集合，单独拉取一次大页，不参与表格渲染 */
async function loadOptions(): Promise<void> {
  try {
    const result = mapAlertPage(await alertApi.getAlerts({ page: 1, pageSize: 200 }))
    optionAlerts.value = result.list
  } catch {
    optionAlerts.value = []
  }
}

function openDetail(row: AlertEvent): Promise<void> {
  return loadDetail(row.id, row)
}

async function loadDetail(id: string, row?: AlertEvent, fromLink = false): Promise<void> {
  // 详情竞态守卫：快速连点两行时，先发后到的响应不得覆盖当前选中项，
  // 否则后续「复核通过 / 驳回 / 升级」会作用在错误的事件上。
  const token = detailGuard.next()
  deepLinkError.value = ''
  drawerVisible.value = true
  detailLoading.value = true
  current.value = row
  try {
    const detail = mapAlertEvent(await alertApi.getAlertDetail(id))
    if (!detailGuard.isLatest(token)) return
    current.value = detail
  } catch (cause) {
    if (!detailGuard.isLatest(token)) return
    current.value = undefined
    drawerVisible.value = false
    if (fromLink) {
      const message = cause instanceof ApiError && cause.status === 404 ? '事件不存在'
        : cause instanceof ApiError && cause.status === 403 ? '当前账号无权查看此事件'
        : errorMessage(cause, '详情加载失败')
      deepLinkError.value = `来源事件 ${id}，${message}`
    } else {
      ElMessage.error(`告警 ${id}：${errorMessage(cause, '详情加载失败')}`)
    }
  } finally {
    if (detailGuard.isLatest(token)) detailLoading.value = false
  }
}

watch(() => route.query.eventId, (id) => {
  if (typeof id === 'string' && id.trim()) void loadDetail(id.trim(), undefined, true)
  else deepLinkError.value = ''
}, { immediate: true })

/** 统一刷新：写操作成功后只通过重新请求同步状态，绝不本地改状态 / 本地 push 时间线 */
async function refreshAlertContext(flags: { metrics?: boolean; list?: boolean; detail?: boolean; silent?: boolean } = {}): Promise<void> {
  const tasks: Promise<unknown>[] = []
  if (flags.metrics !== false) tasks.push(loadMetrics(flags.silent === true))
  if (flags.list !== false) tasks.push(loadList(flags.silent === true))
  if (flags.detail && current.value?.id) {
    const id = current.value.id
    tasks.push(
      alertApi.getAlertDetail(id).then((dto) => {
        // 刷新期间用户可能已切到另一条；只在仍停留在同一事件时回写。
        // 这里不得推进 detailGuard：否则会作废 openDetail 的 token，使其
        // finally 无法清除 detailLoading，抽屉会永久显示 loading 遮罩。
        if (current.value?.id !== id) return
        current.value = mapAlertEvent(dto)
      }),
    )
  }
  await Promise.all(tasks)
  await loadOptions()
}

// ---------- 写操作 ----------
async function runAction(work: () => Promise<unknown>, successText: string, refresh = true): Promise<boolean> {
  actionPending.value = true
  try {
    await work()
    ElMessage.success(successText)
    if (refresh) await refreshAlertContext({ metrics: true, list: true, detail: true })
    return true
  } catch (cause) {
    // 409 STATE_CONFLICT 等错误：直接展示后端 message，页面状态保持不变
    ElMessage.error(errorMessage(cause, '操作失败，请稍后重试'))
    return false
  } finally {
    actionPending.value = false
  }
}

async function onConfirm(): Promise<void> {
  if (!current.value) return
  try {
    await ElMessageBox.confirm('确认该安全事件已核实？确认后进入派单环节。', '确认事件', { type: 'warning' })
  } catch {
    return
  }
  const id = current.value.id
  await runAction(() => alertApi.confirmAlert(id), '事件已确认')
}

function onAssign(): void {
  assignMode.value = '派单'
  assignVisible.value = true
}

function onTransfer(): void {
  assignMode.value = '转派'
  assignVisible.value = true
}

async function onAssignConfirm(payload: AssignPayload | { assignee: string; priority: '普通' | '紧急'; limitMin: number; note: string }): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  if (assignMode.value === '转派') {
    await runAction(
      () => alertApi.transferAlert(id, {
        assignee: payload.assignee,
        assigneeId: (payload as { assigneeId?: string }).assigneeId,
        note: payload.note,
      }),
      `已转派给${payload.assignee}`,
    )
  } else {
    await runAction(() => alertApi.assignAlert(id, payload), `事件已派发给${payload.assignee}`)
  }
}

async function onStart(): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  await runAction(() => alertApi.startAlert(id), '已接单，开始处理')
}

function onTreat(): void {
  treatmentVisible.value = true
}

async function onTreatmentConfirm(payload: TreatmentPayload): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  await runAction(async () => {
    await alertApi.submitTreatment(id, payload)
    treatmentVisible.value = false
  }, '处置结果已提交，等待复核')
}

function onReview(): void {
  reviewVisible.value = true
}

async function onReviewApprove(): Promise<void> {
  if (!current.value) return
  try {
    await ElMessageBox.confirm('复核通过后事件将关闭，确认处置结果有效？', '安全复核', { type: 'warning' })
  } catch {
    return
  }
  const id = current.value.id
  // 复核人不写死：后端以会话主体作为审计兜底
  await runAction(() => alertApi.reviewAlert(id), '复核通过，事件已关闭')
  reviewVisible.value = false
}

async function onReviewReject(reason: string): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  reviewVisible.value = false
  await runAction(() => alertApi.rejectReview(id, reason), '已驳回，事件回到处理中')
}

async function onLinkage(): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  const message = current.value.soundLightOnly ? '已记录声光示警回执' : '联动回执已记录'
  await runAction(() => alertApi.triggerLinkage(id, 'success'), message)
}

async function onSimulateFail(): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  await runAction(() => alertApi.triggerLinkage(id, 'fail'), '已模拟设备侧回执失败，请现场确认')
}

async function onTakeover(): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  const reason = current.value.soundLightOnly ? '声光示警异常，人工现场确认' : 'PLC 回执超时，人工现场确认设备状态'
  await runAction(
    () => alertApi.takeoverAlert(id, { reason }),
    '已记录人工现场确认',
  )
}

async function onEscalate(): Promise<void> {
  if (!current.value) return
  const id = current.value.id
  const targetLevel = nextRiskLevel(current.value.risk)
  let reason = ''
  try {
    const { value } = await ElMessageBox.prompt(`事件将升级为「${targetLevel}」，请填写升级原因`, '事件升级', {
      confirmButtonText: '确认升级',
      cancelButtonText: '取消',
      inputType: 'textarea',
      inputPlaceholder: '如：现场情况恶化 / 设备无法停止 / 存在人员受伤风险',
      inputValidator: (v) => (!!v && v.trim().length > 0) || '请填写升级原因',
    })
    reason = String(value).trim()
  } catch {
    return
  }
  await runAction(
    () => alertApi.escalateAlert(id, { level: targetLevel, reason, targets: ['调度员', '管理人员'] }),
    `事件已升级为${targetLevel}`,
  )
}

// ---------- 筛选 / 分页 ----------
watch(
  () => routeFilterSignature(),
  (nextSig) => {
    if (nextSig === lastFilterQuerySignature) return
    lastFilterQuerySignature = nextSig
    applyRouteFilters()
  },
)

watch(
  () => filters.risk,
  (next) => {
    if (next !== '全部' && highRiskPreset.value) highRiskPreset.value = false
  },
)

watch(
  [filters, highRiskPreset],
  () => {
    window.clearTimeout(filterTimer)
    filterTimer = window.setTimeout(() => {
      page.value = 1
      void loadList()
    }, 250)
  },
  { deep: true },
)

function onPageChange(next: number): void {
  page.value = next
  void loadList()
}
function onSizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
  void loadList()
}
function resetFilters(): void {
  highRiskPreset.value = false
  Object.assign(filters, DEFAULT_FILTERS)
}
function clearHighRiskPreset(): void {
  highRiskPreset.value = false
  if (filters.status === '未关闭') filters.status = '全部'
}
/** 点击指标卡片只看该类；再点一次恢复全部 */
function selectMetric(key: AlertMetricKey): void {
  highRiskPreset.value = false
  Object.assign(filters, DEFAULT_FILTERS, selectedMetric.value === key ? {} : METRIC_FILTERS[key])
}
function retryList(): void {
  void loadList()
}

function openRule(ruleId: string): void {
  void router.push({ name: 'rules', query: { rule: ruleId } })
}

function locateOnMap(): void {
  const id = current.value?.id
  if (!id) return
  drawerVisible.value = false
  void router.push({ path: '/overview', query: { alert: id } })
}

onMounted(() => {
  void loadMetrics()
  void loadList()
  void loadOptions()
  // 其他终端（移动端 / 大屏）引起的变更经 WS 通知后自动刷新，无需 F5。
  // 共享 WS 会把所有领域事件都分发过来（含 1Hz 的 person.moved）；告警中心只关心
  // alert.*，否则 UWB 人员定位上报会让列表/指标无休止重拉并一直显示 loading。
  unsubscribeLive = liveStore.onAlertEvent((event) => {
    if (!isAlertEvent(event)) return
    window.clearTimeout(liveTimer)
    liveTimer = window.setTimeout(() => {
      void refreshAlertContext({ metrics: true, list: true, detail: true, silent: true })
    }, 300)
  })
  unsubscribeReconnect = liveStore.onReconnected(() => {
    return refreshAlertContext({ metrics: true, list: true, detail: true, silent: true })
  })
})

let unsubscribeLive: (() => void) | undefined
let unsubscribeReconnect: (() => void) | undefined
let liveTimer: number | undefined

onBeforeUnmount(() => {
  listGuard.next()
  metricsGuard.next()
  detailGuard.next()
  unsubscribeLive?.()
  unsubscribeReconnect?.()
  window.clearTimeout(liveTimer)
  window.clearTimeout(filterTimer)
})
</script>

<template>
  <section class="page-content alert-center-page">
    <div class="alert-page-toolbar">
      <el-button v-permission="{permission:'safety:module:alert:export',menu:'SCS:alarms',action:'EXPORT'}"
        :loading="exporting" @click="exportLedger">导出台账</el-button>
      <RouterLink class="alert-review-link" to="/operations/task-review">任务主线复盘（工单号）↗</RouterLink>
    </div>

    <div v-if="deepLinkError" class="dashboard-card alert-list-error" role="alert">
      <p>{{ deepLinkError }}</p>
    </div>

    <div v-loading="metricsLoading">
      <AlertOverview :metrics="metrics" :selected="selectedMetric" @select="selectMetric" />
    </div>

    <AlertFilters
      :filters="filters"
      :alerts="optionAlerts"
      :preset-label="presetLabel"
      @reset="resetFilters"
      @clear-preset="clearHighRiskPreset"
    />

    <AlertTable :alerts="alerts" :loading="listLoading" @open="openDetail" />

    <div v-if="listError" class="dashboard-card alert-list-error">
      <p>{{ listError }}</p>
      <button type="button" class="primary" @click="retryList">重新加载</button>
    </div>

    <div v-if="!listError && total > 0" class="alert-pagination">
      <el-pagination
        background
        layout="total, sizes, prev, pager, next"
        :total="total"
        :current-page="page"
        :page-size="pageSize"
        :page-sizes="[10, 20, 50]"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </div>

    <AlertDetailDrawer
      v-model="drawerVisible"
      :alert="current"
      :detail-loading="detailLoading"
      :action-pending="actionPending"
      @confirm="onConfirm"
      @assign="onAssign"
      @transfer="onTransfer"
      @start="onStart"
      @treat="onTreat"
      @linkage="onLinkage"
      @review="onReview"
      @escalate="onEscalate"
      @simulate-fail="onSimulateFail"
      @takeover="onTakeover"
      @open-rule="openRule"
      @locate="locateOnMap"
    />

    <AlertAssignDialog v-model="assignVisible" :mode="assignMode" :current="current?.assignee" :risk="current?.risk" @confirm="onAssignConfirm" />
    <TreatmentDialog v-model="treatmentVisible" :event-id="current?.id" :submitting="actionPending" @confirm="onTreatmentConfirm" />
    <AlertReviewDialog v-model="reviewVisible" :alert="current" @approve="onReviewApprove" @reject="onReviewReject" />
  </section>
</template>
