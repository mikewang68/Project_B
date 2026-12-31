<script setup lang="ts">
import { computed } from 'vue'
import { Close, Picture } from '@element-plus/icons-vue'
import { ElDrawer, ElImage } from 'element-plus/es'
import AIDetectionImage from './AIDetectionImage.vue'
import AIEventStatusBadge from './AIEventStatusBadge.vue'
import ConfidenceBadge from './ConfidenceBadge.vue'
import CameraHealthBadge from './CameraHealthBadge.vue'
import AITimeline from './AITimeline.vue'
import ReviewActionBar from './ReviewActionBar.vue'
import AiAdvisoryPanel from '@/components/shared/AiAdvisoryPanel.vue'
import type { AiEvent } from '@/types/ai'
import { canonicalModelIdForRuntime } from '@/adapters/aiModelLink'

const props = withDefaults(defineProps<{ modelValue: boolean; event: AiEvent | undefined; loading?: boolean }>(), {
  loading: false,
})

function assetRef(value: string | undefined): string {
  return /[A-Z]+(?:-[A-Z]+)*-\d+/.exec(value ?? '')?.[0] ?? ''
}

const relatedPersonRef = computed(() => assetRef(props.event?.relatedPerson))
const relatedDeviceRef = computed(() => assetRef(props.event?.relatedDevice))
const cameraOpsRef = computed(() => {
  const camera = props.event?.camera ?? ''
  return /^CAM-\d{2}$/.test(camera) ? camera : ''
})
const modelTarget = computed(() => {
  const canonical = canonicalModelIdForRuntime(props.event?.model)
  return { path: '/ai/models', query: canonical ? { model: canonical } : {} }
})
const SCS_DEVICE_IDS = new Set(['CRANE-01', 'TIP-02', 'VEH-07', 'VEH-08'])
const relatedDeviceLink = computed(() => {
  const ref = relatedDeviceRef.value
  if (!ref) return null
  return SCS_DEVICE_IDS.has(ref)
    ? { path: '/devices', query: { device: ref } }
    : { path: '/alarms', query: { keyword: ref } }
})
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  confirm: []
  falseReport: []
  uncertain: []
  assign: []
  processing: []
  close: []
}>()
</script>

<template>
  <ElDrawer :model-value="modelValue" size="560px" :with-header="false" class="ai-event-drawer"
    @update:model-value="emit('update:modelValue', $event)">
    <div v-if="loading" class="ai-drawer-scroll ai-drawer-loading">
      <span>正在加载事件详情…</span>
    </div>
    <template v-else-if="event">
      <header class="ai-drawer-header">
        <div>
          <span>AI REVIEW CENTER</span>
          <h2>{{ event.type }}</h2>
          <p>{{ event.id }}</p>
        </div>
        <button type="button" aria-label="关闭详情" @click="emit('update:modelValue', false)"><el-icon><Close /></el-icon></button>
      </header>

      <div class="ai-drawer-scroll">
        <div class="ai-drawer-status">
          <div><small>复核状态</small><AIEventStatusBadge :status="event.status" /></div>
          <div><small>风险等级</small><span class="ai-risk-tag" :data-risk="event.risk">{{ event.risk }}风险</span></div>
          <div><small>摄像头</small><CameraHealthBadge :health="event.health" /></div>
        </div>

        <AIDetectionImage class="ai-drawer-shot" :scene="event.scene" :boxes="event.boxes" :health="event.health"
          :camera="event.camera" :time="event.time" :snapshot-url="event.snapshotUrl" />

        <section v-if="event.snapshotUrl" class="ai-snapshot-evidence">
          <div class="ai-snapshot-evidence__header">
            <h4><el-icon><Picture /></el-icon>现场抓拍原图与视觉特征</h4>
            <span class="ai-snapshot-evidence__hint">点击缩略图可开启高清放大审阅</span>
          </div>
          <div class="ai-snapshot-evidence__preview">
            <ElImage
              :src="event.snapshotUrl"
              :preview-src-list="[event.snapshotUrl]"
              fit="cover"
              class="ai-snapshot-evidence__img"
              loading="lazy"
              preview-teleported
            />
          </div>
        </section>

        <dl class="ai-drawer-grid">
          <div><dt>事件类型</dt><dd>{{ event.type }}</dd></div>
          <div><dt>风险等级</dt><dd>{{ event.risk }}风险</dd></div>
          <div><dt>摄像头</dt><dd>
            <RouterLink v-if="cameraOpsRef" class="ai-linked-alert"
              :to="{ path: '/operations', query: { device: cameraOpsRef } }"
              :title="`在运维监控查看 ${cameraOpsRef} 设备诊断`">{{ event.camera }} · {{ event.cameraName }} ↗</RouterLink>
            <template v-else>{{ event.camera }} · {{ event.cameraName }}</template>
          </dd></div>
          <div><dt>所在区域</dt><dd>{{ event.area }}</dd></div>
          <div><dt>触发时间</dt><dd>{{ event.time }}</dd></div>
          <div><dt>持续时间</dt><dd>{{ event.durationSec ? event.durationSec.toFixed(1) + ' 秒' : '--' }}</dd></div>
          <div><dt>模型版本</dt><dd>
            <RouterLink class="ai-linked-alert" :to="modelTarget" title="查看模型管理">{{ event.model }} ↗</RouterLink>
          </dd></div>
          <div><dt>置信度</dt><dd><ConfidenceBadge :confidence="event.confidence" :threshold="event.threshold" /></dd></div>
          <div class="wide"><dt>区域规则</dt><dd>{{ event.rule }}<em v-if="event.threshold">（阈值 {{ event.threshold }}%）</em></dd></div>
          <div><dt>关联人员</dt><dd>
            <RouterLink v-if="relatedPersonRef" class="ai-linked-alert"
              :to="{ path: '/alarms', query: { keyword: relatedPersonRef } }"
              :title="`查看 ${relatedPersonRef} 相关告警`">{{ event.relatedPerson }} ↗</RouterLink>
            <template v-else>{{ event.relatedPerson }}</template>
          </dd></div>
          <div><dt>关联设备</dt><dd>
            <RouterLink v-if="relatedDeviceLink" class="ai-linked-alert" :to="relatedDeviceLink"
              :title="`查看 ${relatedDeviceRef} 相关记录`">{{ event.relatedDevice }} ↗</RouterLink>
            <template v-else>{{ event.relatedDevice }}</template>
          </dd></div>
          <div v-if="event.linkedAlertId" class="wide"><dt>关联告警</dt>
            <dd><RouterLink class="ai-linked-alert" :to="{ path: '/alarms', query: { eventId: event.linkedAlertId } }">{{ event.linkedAlertId }}（已进入统一告警主链）</RouterLink></dd>
          </div>
        </dl>

        <section class="ai-judge-panel">
          <h4>AI 判定</h4>
          <p>{{ event.judgeText }}</p>
          <div class="ai-judge-metrics">
            <span><small>置信度</small><b :class="{ low: event.confidence && event.confidence < event.threshold }">{{ event.confidence ? event.confidence.toFixed(1) + '%' : '--' }}</b></span>
            <span><small>持续时间</small><b>{{ event.durationSec ? event.durationSec.toFixed(1) + ' 秒' : '--' }}</b></span>
            <span><small>规则阈值</small><b>{{ event.threshold ? event.threshold + '%' : '--' }}</b></span>
            <span class="wide"><small>检测模型</small><b>{{ event.model }}</b></span>
          </div>
        </section>

        <AiAdvisoryPanel
          target-type="ai-event"
          :target-id="event.id"
          title="AI 复核处置建议"
          button-label="生成复核建议"
        />

        <section v-if="event.reviewer || event.falseReason || event.assignee" class="ai-review-result">
          <h4>人工复核记录</h4>
          <div v-if="event.reviewer" class="ai-review-result__row"><span>复核人</span><b>{{ event.reviewer }} · {{ event.reviewTime }}</b></div>
          <div v-if="event.falseReason" class="ai-review-result__row"><span>误报原因</span><b>{{ event.falseReason }}</b></div>
          <div v-if="event.assignee" class="ai-review-result__row"><span>派单信息</span><b>{{ event.assignee }} · {{ event.assignmentPriority }}优先级 · {{ event.processStatus }}</b></div>
          <div v-if="event.assignmentNote" class="ai-review-result__row"><span>处置备注</span><b>{{ event.assignmentNote }}</b></div>
        </section>

        <AITimeline :nodes="event.timeline" />
      </div>

      <footer class="ai-drawer-footer">
        <ReviewActionBar :event="event" @confirm="emit('confirm')" @false-report="emit('falseReport')"
          @uncertain="emit('uncertain')" @assign="emit('assign')" @processing="emit('processing')" @close="emit('close')" />
      </footer>
    </template>
  </ElDrawer>
</template>
