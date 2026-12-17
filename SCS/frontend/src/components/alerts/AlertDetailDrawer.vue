<script setup lang="ts">
import { computed } from 'vue'
import { Close, WarningFilled } from '@element-plus/icons-vue'
import { ElDrawer } from 'element-plus/es'
import RiskBadge from '@/components/shared/RiskBadge.vue'
import AlertStatusBadge from './AlertStatusBadge.vue'
import AlertEvidence from './AlertEvidence.vue'
import AlertLinkageStatus from './AlertLinkageStatus.vue'
import AlertTimeline from './AlertTimeline.vue'
import AlertActionBar from './AlertActionBar.vue'
import AlertReviewPack from './AlertReviewPack.vue'
import SLAIndicator from './SLAIndicator.vue'
import type { AlertEvent, AlertStatus } from '@/types/alert'
import { alertPhotoUrl } from '@/api/http'

const props = defineProps<{ modelValue: boolean; alert: AlertEvent | undefined; detailLoading?: boolean; actionPending?: boolean }>()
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

const deadline = computed(() => {
  const value = props.alert?.slaDeadline
  if (!value) return undefined
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? undefined : date.toLocaleString('zh-CN', { hour12: false })
})

function duration(sec: number): string {
  if (!sec) return '瞬时'
  return sec >= 60 ? `${Math.floor(sec / 60)} 分 ${sec % 60} 秒` : `${sec} 秒`
}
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

        <AlertReviewPack :key="alert.id" :event-id="alert.id" />

        <dl class="alert-base-grid">
          <div><dt>发生时间</dt><dd>{{ alert.time }}</dd></div>
          <div><dt>区域</dt><dd>{{ alert.area }}</dd></div>
          <div><dt>对象</dt><dd>{{ alert.target }}</dd></div>
          <div><dt>来源</dt><dd>{{ alert.source }}</dd></div>
          <div><dt>持续时间</dt><dd>{{ duration(alert.durationSec) }}</dd></div>
          <div><dt>规则编号</dt><dd><button type="button" class="rule-link" @click="emit('open-rule', alert.ruleId)">{{ alert.ruleId }} ↗</button></dd></div>
          <div><dt>规则版本</dt><dd>{{ alert.ruleVersion }}</dd></div>
          <div v-if="alert.confirmUser" class="wide"><dt>确认人 / 时间</dt><dd>{{ alert.confirmUser }} · {{ alert.confirmTime }}</dd></div>
          <div v-if="alert.acceptedAt"><dt>接单时间</dt><dd>{{ alert.acceptedAt.slice(11, 19) }}</dd></div>
          <div v-if="alert.arrivedAt"><dt>到场时间</dt><dd>{{ alert.arrivedAt.slice(11, 19) }}</dd></div>
          <div v-if="alert.acceptTime"><dt>{{ alert.acceptedAt ? '开始处理时间' : '接单时间' }}</dt><dd>{{ alert.acceptTime }}</dd></div>
        </dl>

        <AlertEvidence :evidence="alert.evidence" />
        <section v-if="alert.evidence?.kind === 'system-metric' && alert.evidence.photos?.length" class="alert-treatment-record">
          <h4>填报照片</h4>
          <div v-for="photo in alert.evidence.photos" :key="photo.id" class="alert-treatment-record__row">
            <a :href="alertPhotoUrl(alert.id, photo.id)" target="_blank" rel="noopener">
              <img :src="alertPhotoUrl(alert.id, photo.id)" :alt="photo.name" width="96" height="72" loading="lazy" />
            </a>
            <span>{{ photo.name }} · {{ photo.uploadedBy }} · {{ photo.uploadedAt }}</span>
          </div>
        </section>

        <template v-if="alert.linkageAvailable">
          <div v-if="!alert.soundLightOnly && !alert.linkageFinished && !alert.linkageFailed && alert.risk === '紧急'"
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
            <span>{{ photo.name }} · {{ photo.uploadedBy }} · {{ photo.uploadedAt }}</span>
          </div>
          <div class="alert-treatment-record__row"><small>处置人 / 时间</small><b>{{ alert.treatment.handler }} · {{ alert.treatment.submitTime }}</b></div>
          <div v-if="alert.treatment.note" class="alert-treatment-record__row"><small>备注</small><b>{{ alert.treatment.note }}</b></div>
        </section>

        <AlertTimeline :nodes="alert.timeline" />
      </div>

      <footer class="alert-drawer-footer">
        <AlertActionBar :alert="alert" :action-pending="actionPending" @confirm="emit('confirm')" @assign="emit('assign')" @transfer="emit('transfer')"
          @start="emit('start')" @treat="emit('treat')" @linkage="emit('linkage')" @review="emit('review')" @escalate="emit('escalate')" />
      </footer>
    </template>
  </ElDrawer>
</template>
