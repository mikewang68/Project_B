<script setup lang="ts">
import { computed, shallowRef } from 'vue'
import { alertApi, type AlertReviewPack, type ReviewSection } from '@/api/alerts'
import { downloadFile } from '@/api/download'
import type { TimelineNode, TreatmentResult } from '@/types/alert'
import AlertTimeline from './AlertTimeline.vue'

const props = defineProps<{ eventId: string }>()
const pack = shallowRef<AlertReviewPack>()
const open = shallowRef(false)
const loading = shallowRef(false)
const error = shallowRef('')

type OrderEvent = { event_id: string; occurred_at?: string; event_type: string; result?: string; decision?: string }
type Condition = { condition_key: string; observed: unknown; result: string; quality_code?: string; evidence_ref?: string; ts_event?: string }
type Clip = { cameraId: string; clipId?: string; status: string; from?: string; to?: string; reason?: string }
const order = computed(() => pack.value?.workOrder.data as {
  task_id?: string; task_revision?: number; events?: OrderEvent[]; psms_timeline_status?: string
} | undefined)
const snapshot = computed(() => pack.value?.deviceSnapshot.data as { capturedAt?: string; conditions?: Condition[]; description?: string } | undefined)
const handling = computed(() => pack.value?.handling.data as {
  status: string; assignee: string; timeline: TimelineNode[]; treatment?: TreatmentResult; reviewer?: string; reviewNote?: string; closedAt?: string
} | undefined)
const video = computed(() => pack.value?.videoIndex.data as { cameras?: Clip[]; snapshots?: string[] } | undefined)

function status(section: ReviewSection): string {
  return section.status === 'AVAILABLE' ? '可查看' : '不可用'
}

async function toggle(): Promise<void> {
  open.value = !open.value
  if (!open.value) return
  loading.value = true
  error.value = ''
  try {
    pack.value = await alertApi.reviewPack(props.eventId)
  } catch (cause) {
    pack.value = undefined
    error.value = cause instanceof Error ? cause.message : '复盘加载失败'
  } finally {
    loading.value = false
  }
}

function save(): void {
  if (!pack.value) return
  downloadFile(new Blob([JSON.stringify(pack.value, null, 2)], { type: 'application/json;charset=UTF-8' }),
    props.eventId + '-复盘.json')
}
</script>

<template>
  <section class="review-pack">
    <el-button :aria-expanded="open" :loading="loading" @click="toggle">四要素复盘</el-button>
    <div v-if="open" class="review-pack__content">
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="pack && !loading">
        <div class="review-pack__head"><el-button @click="save">导出复盘 JSON</el-button></div>
        <details>
          <summary><span>工单时序</span><small :data-status="pack.workOrder.status">{{ status(pack.workOrder) }}</small></summary>
          <p v-if="order?.task_id">{{ order.task_id }} · 版次 {{ order.task_revision }} · 工艺时序 {{ order.psms_timeline_status }}</p>
          <p v-if="pack.workOrder.reason">{{ pack.workOrder.reason }}</p>
          <ol v-if="order?.events?.length">
            <li v-for="event in order.events" :key="event.event_id">
              {{ event.occurred_at }} · {{ event.event_type }} {{ event.result || event.decision || '' }}
            </li>
          </ol>
        </details>
        <details>
          <summary><span>设备触发快照</span><small :data-status="pack.deviceSnapshot.status">{{ status(pack.deviceSnapshot) }}</small></summary>
          <p>{{ pack.deviceCode }} {{ snapshot?.capturedAt || '' }} {{ pack.deviceSnapshot.reason || snapshot?.description || '' }}</p>
          <ul v-if="snapshot?.conditions?.length">
            <li v-for="condition in snapshot.conditions" :key="condition.condition_key">
              {{ condition.condition_key }} · {{ condition.result }} · 实测 {{ condition.observed ?? '缺测' }}
              {{ condition.quality_code || '' }} {{ condition.ts_event || '' }} {{ condition.evidence_ref || '' }}
            </li>
          </ul>
        </details>
        <details>
          <summary><span>告警处置与复核</span><small :data-status="pack.handling.status">{{ status(pack.handling) }}</small></summary>
          <p v-if="pack.handling.reason">{{ pack.handling.reason }}</p>
          <p v-if="handling">{{ handling.status }} · {{ handling.assignee }} {{ handling.treatment?.result || '' }}</p>
          <p v-if="handling?.reviewer">{{ handling.reviewer }} · {{ handling.closedAt }} · {{ handling.reviewNote }}</p>
          <AlertTimeline v-if="handling?.timeline?.length" :nodes="handling.timeline" />
        </details>
        <details>
          <summary><span>视频索引</span><small :data-status="pack.videoIndex.status">{{ status(pack.videoIndex) }}</small></summary>
          <p v-if="pack.videoIndex.reason">{{ pack.videoIndex.reason }}</p>
          <ul v-if="video?.cameras?.length">
            <li v-for="clip in video.cameras" :key="clip.cameraId">
              {{ clip.cameraId }} · {{ clip.clipId || clip.reason }} {{ clip.from || '' }} {{ clip.to || '' }}
            </li>
          </ul>
          <p v-if="video?.snapshots?.length">关联抓拍 {{ video.snapshots.length }} 张</p>
        </details>
      </template>
    </div>
  </section>
</template>

<style scoped>
.review-pack { margin: 0 0 14px; }
.review-pack__content { display: grid; gap: 6px; margin-top: 8px; }
.review-pack__content > details { padding: 0 12px; border: 1px solid var(--color-border); border-radius: 8px; overflow-wrap: anywhere; }
.review-pack__content summary { padding: 10px 0; font-weight: 650; cursor: pointer; }
.review-pack__content small { margin-inline-start: 10px; color: var(--color-text-secondary); font-size: 12px; font-weight: 500; }
.review-pack__content small[data-status='UNAVAILABLE'] { color: var(--color-warning-text, #8a580c); }
.review-pack__content p { margin: 0 0 8px; }
.review-pack__content ol, .review-pack__content ul { margin: 6px 0; padding-inline-start: 22px; }
</style>
