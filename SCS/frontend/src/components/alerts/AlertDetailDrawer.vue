<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Close, WarningFilled } from '@element-plus/icons-vue'
import { ElDrawer } from 'element-plus/es'
import RiskBadge from '@/components/shared/RiskBadge.vue'
import AlertStatusBadge from './AlertStatusBadge.vue'
import AlertEvidence from './AlertEvidence.vue'
import AlertLinkageStatus from './AlertLinkageStatus.vue'
import AlertTimeline from './AlertTimeline.vue'
import AlertActionBar from './AlertActionBar.vue'
import AlertLocationMiniMap from './AlertLocationMiniMap.vue'
import AlertReviewPack from './AlertReviewPack.vue'
import SLAIndicator from './SLAIndicator.vue'
import AiAdvisoryPanel from '@/components/shared/AiAdvisoryPanel.vue'
import type { AlertEvent, AlertStatus } from '@/types/alert'
import type { AiEvent } from '@/types/ai'
import { alertPhotoUrl } from '@/api/http'
import { aiEventApi } from '@/api/aiEvents'
import { canonicalModelIdForRuntime } from '@/adapters/aiModelLink'
import { useAuthStore } from '@/stores/auth'
import { formatDuration, formatEventTime } from '@/utils/eventTime'
import { closeBpocModal, openTaskReplay, openVideoClipByTime } from '@/utils/bpocReplayVideoSdk'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    alert: AlertEvent | undefined
    detailLoading?: boolean | undefined
    actionPending?: boolean | undefined
    simulatorEnabled?: boolean | undefined
  }>(),
  {
    detailLoading: false,
    actionPending: false,
    simulatorEnabled: undefined,
  },
)
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  confirm: []
  assign: []
  transfer: []
  start: []
  treat: []
  linkage: []
  review: []
  escalate: []
  'simulate-fail': []
  takeover: []
  'open-rule': [ruleId: string]
  locate: []
}>()

const progressText: Record<AlertStatus, string> = {
  待确认: '等待确认告警', 已确认: '等待派单', 待派单: '等待派单', 待处理: '等待现场处理',
  处理中: '现场处置进行中', 已升级: '升级后继续处置', 待复核: '处置结果已提交，等待复核', 已关闭: '处置已办结',
}

const progress = computed(() => {
  const alert = props.alert
  if (!alert) return ''
  if (alert.status === '待处理') {
    if (alert.mobileStage === 'ACCEPTED') return '已接单，等待到场'
    if (alert.mobileStage === 'ARRIVED') return '已到场，等待开始处理'
  }
  return progressText[alert.status]
})

const deadline = computed(() => formatEventTime(props.alert?.slaDeadline))
/** 开始处理只存了时分秒，日期取自同一时刻的时间线节点。 */
const startedAt = computed(() => props.alert?.timeline.find((node) => node.time === props.alert?.acceptTime)?.at)

// 告警 → AI 原始事件反向查找：AI 复核确认生成的告警可回到原始 AI 识别事件
const auth = useAuthStore()
const isSimulatorEnabled = computed(() =>
  props.simulatorEnabled ?? (auth.simulatorEnabled ?? (import.meta.env.MODE !== 'production')),
)
/** 未接联动设备的告警不展示“等待执行”的步骤；已有记录的仍照常展示。 */
const showLinkage = computed(() => {
  const alert = props.alert
  if (!alert?.linkageAvailable) return false
  return alert.soundLightOnly === true || isSimulatorEnabled.value
    || !!alert.linkageFinished || !!alert.linkageFailed || !!alert.takeover
    || alert.linkage.some((step) => step.state !== 'wait')
})
const canViewAi = computed(() => auth.canPage('/ai'))
const linkedAiEvent = ref<AiEvent>()
let linkedAiRequest = 0
watch(
  [() => props.modelValue, () => props.alert?.id, () => props.alert?.source, () => props.alert?.evidence?.kind, canViewAi],
  ([open, id, source, evidenceKind, allowed]) => {
    const token = ++linkedAiRequest
    if (!allowed || !open || !id || (source !== 'AI违规' && evidenceKind !== 'ai')) {
      linkedAiEvent.value = undefined
      return
    }
    linkedAiEvent.value = undefined
    void aiEventApi.getAiEventByAlert(id)
      .then((event) => { if (token === linkedAiRequest) linkedAiEvent.value = event })
      .catch(() => {
        // 无关联原始事件或当前账号无 AI 模块权限时保留普通入口
      })
  },
  { immediate: true },
)

const CAMERA_CODE_RE = /^[A-Z0-9][A-Z0-9_.-]{1,63}$/

/** 告警 → 业务模块深链：与地图定位互补，直接把用户带到人员定位 / 设备防碰撞 / 电子围栏 / AI 原始事件与摄像头诊断。 */
const relatedLinks = computed(() => {
  const alert = props.alert
  if (!alert) return [] as Array<{ label: string; to: { path: string; query: Record<string, string> } }>
  const links: Array<{ label: string; to: { path: string; query: Record<string, string> } }> = []
  const key = (alert.dedupKey ?? '').trim()
  const collision = /^COLLISION:([^:]+):([^:]+)$/.exec(key)
  if (collision) {
    links.push({ label: `设备防碰撞 · ${collision[1]}`, to: { path: '/devices', query: { device: collision[1]! } } })
  }
  const person = /^PERSON_(?:INTRUSION|BUFFER_WARNING):([^:]+)(?::([^:]+))?$/.exec(key)
  if (person) {
    links.push({ label: `人员定位 · ${person[1]}`, to: { path: '/people', query: { person: person[1]! } } })
    if (person[2]) links.push({ label: `电子围栏 · ${person[2]}`, to: { path: '/fences', query: { fence: person[2]! } } })
  }
  if (linkedAiEvent.value) {
    links.push({ label: `AI 原始事件 · ${linkedAiEvent.value.id}`, to: { path: '/ai', query: { eventId: linkedAiEvent.value.id } } })
    const modelId = canonicalModelIdForRuntime(linkedAiEvent.value.model)
    if (modelId) links.push({ label: `AI 模型 · ${modelId}`, to: { path: '/ai/models', query: { model: modelId } } })
  } else if (alert.source === 'AI违规') {
    links.push({ label: 'AI违规识别', to: { path: '/ai', query: {} } })
  }
  const rawCamera = linkedAiEvent.value?.camera
    ?? (alert.evidence?.kind === 'ai' ? alert.evidence.camera : '')
  const cameraId = (rawCamera ?? '').trim().toUpperCase()
  if (CAMERA_CODE_RE.test(cameraId)) {
    links.push({ label: `摄像头诊断 · ${cameraId}`, to: { path: '/operations', query: { device: cameraId } } })
  }
  return links.filter(link => auth.canPage(link.to.path))
})

const videoOpening = shallowRef(false)

const alertTaskId = computed(() => props.alert?.taskId?.trim() || '')

const alertCameraCode = computed<string | undefined>(() => {
  const rawCamera = linkedAiEvent.value?.camera
    ?? (props.alert?.evidence?.kind === 'ai' ? props.alert.evidence.camera : '')
  const code = (rawCamera ?? '').trim().toUpperCase()
  return CAMERA_CODE_RE.test(code) ? code : undefined
})

const alertDeviceCode = computed<string | undefined>(() => {
  const alert = props.alert
  if (!alert) return undefined
  const key = (alert.dedupKey ?? '').trim()
  const collision = /^COLLISION:([^:]+):([^:]+)$/.exec(key)
  if (collision?.[1]) return collision[1].trim().toUpperCase()
  const sourceType = (alert.decisionSourceType ?? '').trim().toUpperCase()
  const sourceCode = (alert.decisionSourceCode ?? '').trim()
  if (
    sourceCode
    && sourceType !== 'FENCE'
    && sourceType !== 'PERSON'
    && /^[A-Za-z][A-Za-z0-9_.-]{1,63}$/.test(sourceCode)
    && !/^P-\d+/i.test(sourceCode)
  ) {
    return sourceCode.toUpperCase()
  }
  const targetText = (alert.target ?? '').trim()
  const matched = /\b((?:CRANE|CR|BC|TIPPER|TIP|VEH|SILO|LOADER|WB|ELV|RTG|EQ|LOCO|DEV)[A-Za-z0-9_-]*)\b/i.exec(targetText)
  if (matched?.[1]) return matched[1].toUpperCase()
  if (/^[A-Za-z][A-Za-z0-9_.-]{1,63}$/.test(targetText) && !/^P-\d+/i.test(targetText)) {
    return targetText.toUpperCase()
  }
  return undefined
})

const alertTargetTime = computed<string>(() => {
  const alert = props.alert
  if (!alert) return ''
  if (alert.occurredAt?.trim()) return alert.occurredAt.trim()
  const timelineAt = alert.timeline.find((node) => node.at?.trim())?.at?.trim()
  if (timelineAt) return timelineAt
  const rawTime = alert.time?.trim() || ''
  if (/^\d{4}-\d{2}-\d{2}T/.test(rawTime)) return rawTime
  if (/^\d{2}:\d{2}(?::\d{2})?$/.test(rawTime)) {
    const today = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date())
    const hms = rawTime.length === 5 ? `${rawTime}:00` : rawTime
    return `${today}T${hms}+08:00`
  }
  return new Date().toISOString()
})

function handleOpenAlertReplay(): void {
  const tid = alertTaskId.value
  if (!tid) return
  openTaskReplay({
    taskId: tid,
    systemCode: 'SCS',
    projectId: auth?.activeProjectId ?? undefined,
    regionId: auth?.activeRegionId ?? undefined,
    focusTime: alertTargetTime.value || undefined,
    mode: 'same-tab',
  })
}

async function handleOpenAlertVideo(): Promise<void> {
  const alert = props.alert
  const targetTime = alertTargetTime.value
  if (!alert || !targetTime || videoOpening.value) return
  videoOpening.value = true
  try {
    await openVideoClipByTime({
      systemCode: 'SCS',
      targetTime,
      cameraCode: alertCameraCode.value,
      deviceCode: alertDeviceCode.value,
      areaCode: alert.area?.trim() || undefined,
      taskId: alertTaskId.value || undefined,
      projectId: auth?.activeProjectId ?? undefined,
      regionId: auth?.activeRegionId ?? undefined,
      scsOrigin: typeof window !== 'undefined' ? window.location.origin : undefined,
      mode: 'modal-iframe',
    })
  } finally {
    videoOpening.value = false
  }
}

watch(() => props.modelValue, (open) => {
  if (!open) closeBpocModal()
})

onBeforeUnmount(() => closeBpocModal())
</script>

<template>
  <ElDrawer :model-value="modelValue" size="min(680px, 100%)" title="告警详情" :with-header="false" class="alert-detail-drawer"
    @update:model-value="emit('update:modelValue', $event)">
    <template v-if="alert">
      <header class="alert-drawer-header">
        <div class="alert-drawer-header__main">
          <h2>{{ alert.title }}</h2>
          <p>{{ alert.id }}<em v-if="alert.upgradedFrom"> · 由{{ alert.upgradedFrom }}升级</em></p>
        </div>
        <div class="alert-drawer-header__badges">
          <RiskBadge :risk="alert.risk" />
          <button type="button" aria-label="关闭" @click="emit('update:modelValue', false)"><el-icon><Close /></el-icon></button>
        </div>
      </header>

      <div v-loading="detailLoading" class="alert-drawer-scroll">
        <dl class="alert-drawer-overview" aria-label="处置概况">
          <div><dt>状态</dt><dd><AlertStatusBadge :status="alert.status" /></dd></div>
          <div><dt>责任人</dt><dd>{{ alert.assignee }}</dd></div>
          <div>
            <dt>处置时限</dt>
            <dd>
              <SLAIndicator :closed="alert.status === '已关闭'" :remaining-sec="alert.slaRemainingSec" :deadline="alert.slaDeadline" />
              <time v-if="deadline" :datetime="alert.slaDeadline ?? undefined">{{ deadline }}</time>
            </dd>
          </div>
          <div><dt>处置进度</dt><dd>{{ progress }}</dd></div>
        </dl>

        <div class="alert-dts-actions" role="group" aria-label="三维复现与视频取证">
          <button
            v-if="alertTaskId"
            type="button"
            class="alert-dts-btn alert-dts-btn--primary"
            @click="handleOpenAlertReplay"
          >
            三维复现
          </button>
          <button
            type="button"
            class="alert-dts-btn"
            :disabled="!alertTargetTime || videoOpening"
            @click="handleOpenAlertVideo"
          >
            {{ videoOpening ? '加载视频中…' : '提取视频' }}
          </button>
        </div>

        <AlertReviewPack :key="alert.id" :event-id="alert.id" />

        <AiAdvisoryPanel
          target-type="alert"
          :target-id="alert.id"
          title="AI 智能处置建议"
          button-label="生成处置建议"
        />

        <AlertLocationMiniMap :alert="alert" @locate="emit('locate')" />

        <dl class="alert-base-grid">
          <div><dt>发生时间</dt><dd>{{ formatEventTime(alert.occurredAt, alert.time) }}</dd></div>
          <div><dt>区域</dt><dd>{{ alert.area }}</dd></div>
          <div><dt>对象</dt><dd>{{ alert.target }}</dd></div>
          <div><dt>来源</dt><dd>{{ alert.source }}</dd></div>
          <div><dt>持续时间</dt><dd>{{ alert.durationSec ? formatDuration(alert.durationSec) : '瞬时' }}</dd></div>
          <div><dt>规则编号</dt><dd>
            <button v-if="alert.ruleId" type="button" class="rule-link" @click="emit('open-rule', alert.ruleId)">{{ alert.ruleId }} ↗</button>
            <span v-else class="alert-muted">未关联规则</span>
          </dd></div>
          <div><dt>规则版本</dt><dd>{{ alert.ruleVersion || '—' }}</dd></div>
          <div class="wide"><dt>地图定位</dt><dd><button type="button" class="rule-link" @click="emit('locate')">在安全态势地图中查看 ↗</button></dd></div>
          <div v-if="relatedLinks.length" class="wide"><dt>关联业务</dt><dd class="alert-related-links">
            <RouterLink v-for="link in relatedLinks" :key="link.label" :to="link.to">{{ link.label }} ↗</RouterLink>
          </dd></div>
          <div v-if="alert.confirmUser" class="wide"><dt>确认人 / 时间</dt><dd>{{ alert.confirmUser }} · {{ formatEventTime(alert.confirmedAt, alert.confirmTime) }}</dd></div>
          <div v-if="alert.acceptedAt"><dt>接单时间</dt><dd>{{ formatEventTime(alert.acceptedAt) }}</dd></div>
          <div v-if="alert.arrivedAt"><dt>到场时间</dt><dd>{{ formatEventTime(alert.arrivedAt) }}</dd></div>
          <div v-if="alert.acceptTime"><dt>{{ alert.acceptedAt ? '开始处理时间' : '接单时间' }}</dt><dd>{{ formatEventTime(startedAt, alert.acceptTime) }}</dd></div>
        </dl>

        <AlertEvidence :evidence="alert.evidence" />
        <section v-if="alert.evidence?.kind === 'system-metric' && alert.evidence.photos?.length" class="alert-treatment-record">
          <h4>填报照片</h4>
          <div v-for="photo in alert.evidence.photos" :key="photo.id" class="alert-treatment-record__row">
            <a :href="alertPhotoUrl(alert.id, photo.id)" target="_blank" rel="noopener">
              <img :src="alertPhotoUrl(alert.id, photo.id)" :alt="photo.name" width="96" height="72" loading="lazy" />
            </a>
            <span>{{ photo.name }} · {{ photo.uploadedBy }} · {{ formatEventTime(photo.uploadedAt, photo.uploadedAt) }}</span>
          </div>
        </section>

        <template v-if="showLinkage">
          <div v-if="isSimulatorEnabled && !alert.soundLightOnly && !alert.linkageFinished && !alert.linkageFailed && alert.risk === '紧急'"
            v-permission="{ permission: 'safety:module:alert:handle', menu: 'SCS:alarms', action: 'CONFIRM' }" class="linkage-demo-bar">
            <el-icon><WarningFilled /></el-icon>
            <span>联动演示：可走正常联动，或模拟 PLC 回执失败场景</span>
            <button type="button" @click="emit('simulate-fail')">模拟联动失败</button>
          </div>
          <AlertLinkageStatus :steps="alert.linkage" :failed="!!alert.linkageFailed"
            :finished="!!alert.linkageFinished" :takeover="!!alert.takeover" :sound-light-only="alert.soundLightOnly" @takeover="emit('takeover')" />
        </template>

        <section v-if="alert.treatment" class="alert-treatment-record">
          <h4>处置结果</h4>
          <div class="alert-treatment-record__measures">
            <span v-for="m in alert.treatment.measures" :key="m">{{ m }}</span>
          </div>
          <div class="alert-treatment-record__row"><small>结果</small><b>{{ alert.treatment.result }}</b></div>
          <div v-if="alert.treatment.attachment" class="alert-treatment-record__row"><small>附件</small><b>{{ alert.treatment.attachment }}</b></div>
          <div v-for="photo in alert.treatment.photos" :key="photo.id" class="alert-treatment-record__row">
            <a :href="alertPhotoUrl(alert.id, photo.id)" target="_blank" rel="noopener">
              <img :src="alertPhotoUrl(alert.id, photo.id)" :alt="photo.name" width="96" height="72" loading="lazy" />
            </a>
            <span>{{ photo.name }} · {{ photo.uploadedBy }} · {{ formatEventTime(photo.uploadedAt, photo.uploadedAt) }}</span>
          </div>
          <div class="alert-treatment-record__row"><small>处置人 / 时间</small><b>{{ alert.treatment.handler }} · {{ formatEventTime(alert.treatment.submittedAt, alert.treatment.submitTime) }}</b></div>
          <div v-if="alert.treatment.note" class="alert-treatment-record__row"><small>备注</small><b>{{ alert.treatment.note }}</b></div>
        </section>

        <AlertTimeline :nodes="alert.timeline" />
      </div>

      <footer class="alert-drawer-footer">
        <AlertActionBar :alert="alert" :action-pending="actionPending" :simulator-enabled="isSimulatorEnabled" @confirm="emit('confirm')" @assign="emit('assign')" @transfer="emit('transfer')"
          @start="emit('start')" @treat="emit('treat')" @linkage="emit('linkage')" @review="emit('review')" @escalate="emit('escalate')" />
      </footer>
    </template>
  </ElDrawer>
</template>
