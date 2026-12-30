<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { ElDialog } from 'element-plus/es'
import { alertPhotoUrl } from '@/api/http'
import type { AlertEvent } from '@/types/alert'
import { formatEventTime } from '@/utils/eventTime'

const props = defineProps<{ modelValue: boolean; alert: AlertEvent | undefined }>()
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  approve: []
  reject: [reason: string]
}>()

const reason = shallowRef('')
const rejectReason = computed(() => reason.value.trim())
const photos = computed(() => props.alert?.treatment?.photos ?? [])
watch(() => props.modelValue, (open) => { if (open) reason.value = '' })
</script>

<template>
  <ElDialog :model-value="modelValue" width="520px" class="review-alert-dialog" :show-close="false"
    @update:model-value="emit('update:modelValue', $event)">
    <template #header>
      <div class="alert-dialog-heading"><span>SAFETY REVIEW</span><h2>{{ alert ? `${alert.risk}事件复核` : '事件复核' }}</h2>
        <p v-if="alert">{{ alert.id }} · {{ alert.title }}</p></div>
    </template>
    <div v-if="alert?.treatment" class="review-treatment">
      <div class="review-treatment__head"><small>处置措施</small>
        <span v-for="m in alert.treatment.measures" :key="m" class="review-chip">{{ m }}</span>
      </div>
      <div class="review-treatment__row"><small>处置结果</small><b>{{ alert.treatment.result }}</b></div>
      <div v-if="alert.treatment.attachment" class="review-treatment__row"><small>附件</small><b>{{ alert.treatment.attachment }}</b></div>
      <div class="review-treatment__row"><small>现场照片</small>
        <div v-if="photos.length" class="review-photos">
          <a v-for="photo in photos" :key="photo.id" :href="alertPhotoUrl(alert.id, photo.id)" target="_blank" rel="noopener">
            <img :src="alertPhotoUrl(alert.id, photo.id)" :alt="photo.name" width="96" height="72" loading="lazy" />
          </a>
        </div>
        <b v-else class="review-photos__none">未上传照片</b>
      </div>
      <div class="review-treatment__row"><small>处置人 / 时间</small><b>{{ alert.treatment.handler }} · {{ formatEventTime(alert.treatment.submittedAt, alert.treatment.submitTime) }}</b></div>
      <div v-if="alert.treatment.note" class="review-treatment__row"><small>处置备注</small><b>{{ alert.treatment.note }}</b></div>
      <label class="review-reject-note"><small>驳回原因（驳回时必填）</small>
        <el-input v-model="reason" type="textarea" :rows="2" placeholder="如：现场仍有风险，请继续处置" />
      </label>
    </div>
    <template #footer>
      <button v-permission="'safety:module:alert:approve'" type="button" class="warning" :disabled="!rejectReason"
        :title="rejectReason ? undefined : '请先填写驳回原因'" @click="emit('reject', rejectReason)">驳回继续处理</button>
      <button v-permission="'safety:module:alert:approve'" type="button" class="primary" @click="emit('approve')">通过并关闭</button>
    </template>
  </ElDialog>
</template>

<style scoped>
.review-photos { display: flex; flex-wrap: wrap; gap: 8px; }
.review-photos img { display: block; border-radius: 8px; object-fit: cover; background: var(--color-border); }
.review-photos__none { color: var(--color-text-tertiary); font-weight: 500; }
button.warning:disabled { opacity: .5; cursor: not-allowed; }
</style>
