<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import type { InterlockCondition, InterlockEvent, WorkOrderInspection } from '@/api/interlocks'

const props = defineProps<{ work: WorkOrderInspection }>()
const auth = useAuthStore()
const pageSize = 24
const page = shallowRef(1)
const step = shallowRef('')
const steps = computed(() => [...new Set(props.work.events.flatMap(event => event.step_id ? [event.step_id] : []))].sort())
const events = computed(() => [...props.work.events].reverse().filter(event => !step.value || event.step_id === step.value))
const visible = computed(() => events.value.slice((page.value - 1) * pageSize, page.value * pageSize))
const recovery = computed(() => [...props.work.events].reverse().find(event => event.physical_outcome))
const permits = computed(() => [...(props.work.permits ?? [])].reverse())
const latestPermit = computed(() => permits.value[0])
const recentRevocation = computed(() => permits.value.find(permit => permit.permit_state === 'REVOKED'))
const completedGates = computed(() => Object.keys(props.work.verified_gate_receipts ?? {}).sort())
const fenceIds = computed(() => [...new Set([
  ...(props.work.current_conditions ?? []),
  ...props.work.events.flatMap(event => event.conditions ?? []),
].map(condition => condition.object_id)
  .filter((id): id is string => !!id && id.startsWith('FENCE-')))])
const timeFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium', hour12: false })
watch([() => props.work, step], () => { page.value = 1 })
watch(() => props.work.task_id, () => { step.value = '' })

const labels: Record<string, string> = {
  REGISTERED: '已登记', AUTHORIZED: '已获许可', ISSUED: '已签发', REVOKED: '已撤回',
  EXPIRED: '已过期', COMPLETED: '已完成', HOLD: '暂缓放行', BLOCKED: '阻断',
  PASS: '通过', FAIL: '未通过', UNKNOWN: '待确认', PENDING: '待回执', RECEIVED: '已接收',
  READY_FOR_REAPPLY: '可重新申请', EXCEPTION_RECORDED: '异常已记录', PENDING_VERIFICATION: '待现场核实',
  STOPPED: '已停机', ZONE_OCCUPIED: '区域被占用', SIGNAL_STALE: '信号过期', SIGNAL_MISSING: '缺少信号',
  FENCE_ENABLED: '电子围栏启用', DOOR_OPEN_LIMIT: '防护门开到位', ZONE_CLEAR: '作业区出清',
  BRIDGE_STOPPED: '行车停机反馈', WMS_STEEL_LOCATION: 'WMS 钢材货位状态',
  TASK_REGISTERED: '工单登记', PERMIT_ASSESSED: '许可判定', ASSESSMENT: '许可判定',
  PERMIT_REVOKED: '许可撤回', PSMS_BUSINESS_ACK: '工艺系统业务回执',
  REVOCATION_FIRST_ATTEMPT: '发送撤回通知', RECOVERY_REVIEWED: '恢复复查',
}

function label(code?: string): string {
  return code ? labels[code] ?? code : '待确认'
}

function signalStatus(condition: InterlockCondition): string {
  if (condition.reason_code === 'SIGNAL_MISSING') return '缺少信号'
  if (condition.quality_code === 'STALE' || condition.reason_code === 'SIGNAL_STALE') return '信号过期'
  return label(condition.result)
}

function signalReading(condition: InterlockCondition): string {
  if (condition.result === 'UNKNOWN' || condition.observed == null) return '待确认'
  if (typeof condition.observed === 'boolean') return condition.observed ? '是' : '否'
  return typeof condition.observed === 'object' ? '查看实测值' : String(condition.observed)
}

function stateTone(state?: string): string {
  if (state === 'REVOKED' || state === 'FAIL' || state === 'BLOCKED') return 'danger'
  if (state === 'PASS' || state === 'ISSUED' || state === 'AUTHORIZED' || state === 'READY_FOR_REAPPLY') return 'success'
  return 'warning'
}

function reasons(event: InterlockEvent): string[] {
  return event.blocking_reasons?.length ? event.blocking_reasons : event.reason_codes?.length ? event.reason_codes : event.reasons ?? []
}

function outcome(event: InterlockEvent): string {
  return event.decision || event.result || event.event_type || event.event || ''
}
function display(value: unknown): string {
  if (value == null) return '—'
  return typeof value === 'object' ? JSON.stringify(value) : String(value)
}

function timestamp(value: string): string {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : timeFormat.format(date)
}
</script>

<template>
  <div class="work-inspection">
    <section class="dashboard-card work-inspection__section" aria-labelledby="work-summary">
      <header class="work-inspection__header">
        <h2 id="work-summary">工单状态</h2>
        <span class="work-source" :data-source="work.data_source">{{ work.data_source === 'RECORDED_SIMULATION' ? '归档仿真数据' : '本机实时仿真' }}</span>
      </header>
      <div class="work-cross-links">
        <RouterLink v-for="fenceId in fenceIds" :key="fenceId" :to="{ path: '/fences', query: { fence: fenceId } }">
          查看电子围栏 · {{ fenceId }} ↗
        </RouterLink>
        <RouterLink v-if="auth.canPage('/operations')" to="/operations">运维监控 ↗</RouterLink>
        <RouterLink v-if="auth.canPage('/alarms')" to="/alarms">告警中心 ↗</RouterLink>
      </div>
      <dl class="work-summary-grid">
        <div v-if="work.work_step"><dt>当前关口</dt><dd>{{ work.work_step }}</dd></div>
        <div v-if="work.action_state"><dt>动作状态</dt><dd><span :data-tone="stateTone(work.action_state)">{{ label(work.action_state) }}</span></dd></div>
        <div v-if="work.work_step || latestPermit"><dt>最近一笔许可</dt><dd><span :data-tone="stateTone(latestPermit?.permit_state)">{{ latestPermit ? label(latestPermit.permit_state) : '暂无许可' }}</span></dd></div>
        <div v-if="recovery"><dt>最近恢复复查</dt><dd><span :data-tone="stateTone(recovery.result)">{{ label(outcome(recovery)) }}</span> · {{ label(recovery.physical_outcome) }}</dd></div>
        <div v-if="work.verified_gate_receipts"><dt>已完成关口</dt><dd>{{ completedGates.length }} 个</dd></div>
        <div v-if="work.door_zone_occupied !== undefined"><dt>门区占用</dt><dd>{{ work.door_zone_occupied ? '占用' : '已出清' }}</dd></div>
        <div v-if="work.resource_owners"><dt>作业资源</dt><dd>{{ Object.keys(work.resource_owners).length ? '仍有占用' : '已出清' }}</dd></div>
      </dl>
      <details class="work-detail">
        <summary>工单与关联记录</summary>
        <dl class="work-detail-grid">
          <div><dt>工单号</dt><dd>{{ work.task_id }}</dd></div>
          <div><dt>作业链</dt><dd>{{ work.line }}</dd></div>
          <div v-if="work.task_revision !== undefined"><dt>工单版次</dt><dd>{{ work.task_revision }}</dd></div>
          <div v-if="work.process_version !== undefined"><dt>工艺版本</dt><dd>{{ work.process_version }}</dd></div>
          <div v-if="work.action_instance_id"><dt>动作实例</dt><dd>{{ work.action_instance_id }}</dd></div>
          <div v-if="work.action_state"><dt>动作状态代码</dt><dd>{{ work.action_state }}</dd></div>
          <div v-if="work.door_owner"><dt>门区占用号</dt><dd>{{ work.door_owner }}</dd></div>
          <div v-if="work.resource_owners && Object.keys(work.resource_owners).length"><dt>资源占用记录</dt><dd>{{ display(work.resource_owners) }}</dd></div>
          <div v-for="gate in completedGates" :key="gate"><dt>{{ gate }} 完成回执</dt><dd>{{ display(work.verified_gate_receipts?.[gate]) }}</dd></div>
        </dl>
      </details>
      <details v-for="alert in work.alerts" :key="alert.event_id" class="work-detail">
        <summary>关联告警</summary>
        <dl class="work-detail-grid">
          <div><dt>告警号</dt><dd>{{ alert.event_id }}</dd></div>
          <div><dt>许可号</dt><dd>{{ alert.permit_id }}</dd></div>
          <div><dt>追踪号</dt><dd>{{ alert.trace_id }}</dd></div>
        </dl>
        <RouterLink v-if="auth.canPage('/alarms')" :to="{ path: '/alarms', query: { eventId: alert.event_id } }">打开关联告警</RouterLink>
      </details>
    </section>

    <section v-if="work.current_conditions?.length" class="dashboard-card work-inspection__section" aria-labelledby="work-signals">
      <header class="work-inspection__header">
        <h3 id="work-signals">当前实测条件</h3>
        <time v-if="work.observed_at" :datetime="work.observed_at">查询于 {{ timestamp(work.observed_at) }}</time>
      </header>
      <details v-for="(condition, index) in work.current_conditions" :key="index" class="work-detail">
        <summary class="work-signal">
          <span>{{ label(condition.condition_key) }}</span>
          <span class="work-reading">{{ signalReading(condition) }}</span>
          <strong :data-tone="stateTone(condition.result)">{{ signalStatus(condition) }}</strong>
        </summary>
        <dl class="work-detail-grid">
          <div><dt>条件代码</dt><dd>{{ condition.condition_key }}</dd></div>
          <div v-if="condition.object_id"><dt>实测对象</dt><dd>
            <RouterLink v-if="condition.object_id.startsWith('FENCE-') && auth.canPage('/fences')"
              :to="{ path: '/fences', query: { fence: condition.object_id } }">{{ condition.object_id }} ↗</RouterLink>
            <template v-else>{{ condition.object_id }}</template>
          </dd></div>
          <div><dt>实测值</dt><dd>{{ display(condition.observed) }}</dd></div>
          <div v-if="condition.result"><dt>判定代码</dt><dd>{{ condition.result }}</dd></div>
          <div v-if="condition.quality_code"><dt>质量代码</dt><dd>{{ condition.quality_code }}</dd></div>
          <div v-if="condition.reason_code"><dt>原因代码</dt><dd>{{ condition.reason_code }}</dd></div>
          <div v-if="condition.ts_event"><dt>信号时间</dt><dd>{{ condition.ts_event }}</dd></div>
          <div v-if="condition.evidence_ref"><dt>证据编号</dt><dd>{{ condition.evidence_ref }}</dd></div>
        </dl>
      </details>
    </section>

    <section v-if="permits.length" class="dashboard-card work-inspection__section" aria-labelledby="work-permits">
      <h3 id="work-permits">许可及业务回执</h3>
      <div v-if="recentRevocation" class="work-revocation">
        <strong>最近撤回原因</strong>
        <span>{{ recentRevocation.blocking_reasons?.map(label).join('、') || '暂无原因回执' }}</span>
      </div>
      <details v-for="permit in permits" :key="permit.permit_id" class="work-detail">
        <summary>
          <strong :data-tone="stateTone(permit.permit_state)">{{ label(permit.permit_state) }}</strong> · 版次 {{ permit.permit_revision }}
          <span v-if="permit.recipient_ack_status?.issue"> · 签发回执{{ label(permit.recipient_ack_status.issue) }}</span>
          <span v-if="permit.recipient_ack_status?.revocation"> · 撤回回执{{ label(permit.recipient_ack_status.revocation) }}</span>
        </summary>
        <dl class="work-detail-grid">
          <div><dt>许可号</dt><dd>{{ permit.permit_id }}</dd></div>
          <div><dt>状态代码</dt><dd>{{ permit.permit_state }}</dd></div>
          <div v-if="permit.issued_at"><dt>签发时间</dt><dd>{{ permit.issued_at }}</dd></div>
          <div v-if="permit.valid_until"><dt>有效期至</dt><dd>{{ permit.valid_until }}</dd></div>
          <div v-if="permit.revoked_at"><dt>撤回时间</dt><dd>{{ permit.revoked_at }}</dd></div>
          <div v-if="permit.blocking_reasons?.length"><dt>撤回原因代码</dt><dd>{{ permit.blocking_reasons.join('、') }}</dd></div>
          <div v-if="permit.recipient_ack_status"><dt>回执代码</dt><dd>{{ display(permit.recipient_ack_status) }}</dd></div>
        </dl>
      </details>
    </section>

    <section class="dashboard-card work-inspection__section">
      <h3>逐动作判定与回执</h3>
      <label v-if="steps.length">关口 <select v-model="step"><option value="">全部</option><option v-for="item in steps" :key="item">{{ item }}</option></select></label>
      <p v-if="!visible.length">当前工单暂无动作记录。</p>
      <details v-for="(event, index) in visible" :key="event.event_id ?? page + '-' + index" class="work-detail">
        <summary>
          {{ event.step_id || work.work_step }} {{ label(event.event_type || event.event || event.action) }}
          <span v-if="event.decision || event.result"> · {{ label(outcome(event)) }}</span>
          <time v-if="event.occurred_at || event.ts" :datetime="event.occurred_at || event.ts"> · {{ timestamp(event.occurred_at || event.ts || '') }}</time>
        </summary>
        <dl class="work-detail-grid">
          <div v-if="event.event_id"><dt>记录编号</dt><dd>{{ event.event_id }}</dd></div>
          <div v-if="event.event_type || event.event"><dt>记录类型</dt><dd>{{ event.event_type || event.event }}</dd></div>
          <div v-if="event.action"><dt>动作代码</dt><dd>{{ event.action }}</dd></div>
          <div v-if="event.decision || event.result"><dt>判定代码</dt><dd>{{ outcome(event) }}</dd></div>
          <div v-if="event.physical_outcome"><dt>现场结果代码</dt><dd>{{ event.physical_outcome }}</dd></div>
          <div v-if="event.action_instance_id"><dt>动作实例</dt><dd>{{ event.action_instance_id }}</dd></div>
          <div v-if="event.predecessor_receipt_ids?.length"><dt>前驱回执</dt><dd>{{ event.predecessor_receipt_ids.join('、') }}</dd></div>
          <div v-if="event.permit_id"><dt>许可</dt><dd>{{ event.permit_id }}</dd></div>
          <div v-if="event.receipt_id"><dt>完成回执</dt><dd>{{ event.receipt_id }}</dd></div>
          <div v-if="reasons(event).length"><dt>阻断原因代码</dt><dd>{{ reasons(event).join('、') }}</dd></div>
          <div v-if="event.evidence || event.evidence_refs?.length"><dt>实测证据</dt><dd>{{ display(event.evidence ?? event.evidence_refs) }}</dd></div>
        </dl>
        <ul v-if="event.conditions?.length">
          <li v-for="(condition, i) in event.conditions" :key="i">
            {{ condition.condition_key }} / {{ condition.object_id }} · {{ condition.result }} · 实测 {{ display(condition.observed) }}
            {{ condition.reason_code || '' }} {{ condition.quality_code || '' }} {{ condition.fact_type || '' }} {{ condition.ts_event || '' }} {{ condition.evidence_ref || '' }}
          </li>
        </ul>
      </details>
      <nav v-if="events.length > pageSize" aria-label="动作记录分页">
        <el-button :disabled="page === 1" @click="page--">上一页</el-button>
        <span>第 {{ page }} 页 · 共 {{ events.length }} 条</span>
        <el-button :disabled="page * pageSize >= events.length" @click="page++">下一页</el-button>
      </nav>
    </section>
  </div>
</template>

<style scoped>
.work-inspection { display: grid; gap: 12px; overflow-wrap: anywhere; }
.work-inspection__section { padding: 16px; }
.work-inspection h2, .work-inspection h3 { margin: 0 0 8px; }
.work-inspection p, .work-inspection ul { margin: 6px 0; }
.work-inspection__header { display: flex; align-items: baseline; flex-wrap: wrap; gap: 8px 16px; }
.work-inspection__header time { color: var(--color-text-secondary); font-size: 12px; }
.work-source { padding: 3px 8px; border-radius: 6px; background: var(--color-primary-soft); color: var(--color-text); font-size: 12px; }
.work-source[data-source='RECORDED_SIMULATION'] { background: var(--color-warning-soft); }
.work-summary-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(140px, 100%), 1fr)); gap: 8px; margin: 4px 0 12px; }
.work-summary-grid > div { min-width: 0; padding: 10px 12px; border: 1px solid var(--color-border); border-radius: 8px; }
.work-summary-grid dt, .work-detail-grid dt { color: var(--color-text-secondary); font-size: 12px; }
.work-summary-grid dd { margin: 3px 0 0; font-weight: 700; font-size: 17px; }
.work-inspection [data-tone='danger'] { color: var(--color-danger-text, #a52834); }
.work-inspection [data-tone='warning'] { color: var(--color-warning-text, #8a580c); }
.work-inspection [data-tone='success'] { color: var(--color-success-text, #256638); }
.work-detail { border-top: 1px solid var(--color-border); padding: 9px 0; }
.work-inspection summary { cursor: pointer; }
.work-signal { display: grid; grid-template-columns: auto minmax(0, 1fr) minmax(0, 1fr) auto; align-items: baseline; gap: 8px; }
.work-signal::before { content: '▸'; color: var(--color-text-secondary); }
.work-detail[open] > .work-signal::before { content: '▾'; }
.work-reading { color: var(--color-text-secondary); }
.work-detail-grid { display: grid; gap: 4px; margin: 10px 0 0 15px; }
.work-detail-grid > div { display: grid; grid-template-columns: minmax(68px, 7em) minmax(0, 1fr); align-items: baseline; gap: 8px; }
.work-detail-grid dd { margin: 0; }
.work-revocation { display: flex; flex-wrap: wrap; gap: 6px 12px; margin: 8px 0; padding: 8px 12px; border-radius: 6px; background: var(--color-danger-soft); color: var(--color-danger-text, #a52834); }
.work-inspection nav { display: flex; flex-wrap: wrap; align-items: baseline; gap: 10px; }
.work-cross-links { display: flex; flex-wrap: wrap; gap: 8px; margin: 0 0 10px; }
.work-cross-links a { padding: 5px 10px; border-radius: 7px; color: var(--color-primary); background: var(--color-primary-soft); font-size: 12px; font-weight: 650; }
</style>
