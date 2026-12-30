<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ElDialog } from 'element-plus/es'
import MobileEvidenceUpload from '@/components/mobile/MobileEvidenceUpload.vue'
import type { TreatmentPayload } from '@/api/alerts'
import { useAuthStore } from '@/stores/auth'
import { TREATMENT_MEASURES } from '@/types/alert'
import type { IncidentPhoto } from '@/types/incident'

const props = defineProps<{ modelValue: boolean; eventId?: string | undefined; submitting?: boolean }>()
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  confirm: [payload: TreatmentPayload]
}>()

const RESULTS = [
  { label: '风险已解除', resolved: true },
  { label: '仍需观察', resolved: false },
] as const

const auth = useAuthStore()
// 照片接口按移动端告警的编辑权限校验，没有该权限时不展示一个必然失败的上传按钮
const canUpload = computed(() => auth.canAction('SCS:mobile-alerts', 'EDIT', 'safety:module:alert:handle'))

const measures = ref<string[]>([])
const photos = ref<IncidentPhoto[]>([])
const note = shallowRef('')
const resolved = shallowRef<boolean>()
const uploading = shallowRef(false)
const ready = computed(() => measures.value.length > 0 && resolved.value !== undefined && !uploading.value && !props.submitting)

watch(() => props.modelValue, (open) => {
  if (!open) return
  measures.value = []
  photos.value = []
  note.value = ''
  resolved.value = undefined
  uploading.value = false
})

function toggle(m: string): void {
  const i = measures.value.indexOf(m)
  if (i >= 0) measures.value.splice(i, 1)
  else measures.value.push(m)
}
function removePhoto(id: string): void {
  photos.value = photos.value.filter((photo) => photo.id !== id)
}
/** 只提交现场真实填写的内容；弹窗由父组件在提交成功后关闭，失败时保留已填内容。 */
function submit(): void {
  const result = RESULTS.find((item) => item.resolved === resolved.value)
  if (!ready.value || !result) return
  emit('confirm', {
    measures: [...measures.value],
    result: result.label,
    riskResolved: result.resolved,
    photoIds: photos.value.map((photo) => photo.id),
    note: note.value.trim(),
  })
}
</script>

<template>
  <ElDialog :model-value="modelValue" width="520px" class="treatment-dialog" :show-close="false" destroy-on-close
    @update:model-value="emit('update:modelValue', $event)">
    <template #header>
      <div class="alert-dialog-heading"><span>FIELD TREATMENT</span><h2>提交处置结果</h2>
        <p>记录现场处置措施，提交后进入复核环节（严重 / 紧急事件不可直接关闭）</p></div>
    </template>
    <div class="alert-form">
      <div class="treatment-measures" role="group" aria-label="处置措施"><small>处置措施（多选）</small>
        <button v-for="m in TREATMENT_MEASURES" :key="m" type="button" :class="{ active: measures.includes(m) }"
          :aria-pressed="measures.includes(m)" @click="toggle(m)">
          <i></i>{{ m }}
        </button>
      </div>
      <div class="treatment-result" role="group" aria-label="处置结果"><small>处置结果</small>
        <button v-for="item in RESULTS" :key="item.label" type="button" class="treatment-result__option"
          :class="{ active: resolved === item.resolved }" :aria-pressed="resolved === item.resolved"
          @click="resolved = item.resolved">{{ item.label }}</button>
      </div>
      <div class="treatment-photos"><small>现场照片（选填，最多 3 张）</small>
        <MobileEvidenceUpload v-if="canUpload" :photos="photos" v-bind="eventId ? { eventId } : {}"
          @add="photos.push($event)" @remove="removePhoto" @uploading="uploading = $event" />
        <p v-else>当前账号没有上传现场照片的权限，可由现场人员在移动端提交。</p>
      </div>
      <label><small>备注</small>
        <el-input v-model="note" type="textarea" :rows="3" maxlength="600" placeholder="补充现场情况（选填）" />
      </label>
    </div>
    <template #footer>
      <button type="button" :disabled="submitting" @click="emit('update:modelValue', false)">取消</button>
      <button v-permission="'safety:module:alert:handle'" type="button" class="primary" :disabled="!ready" @click="submit">
        {{ submitting ? '提交中…' : '提交处置结果' }}
      </button>
    </template>
  </ElDialog>
</template>

<style scoped>
.treatment-measures small, .treatment-photos small { color: var(--color-text-tertiary); font-size: 12px; }
.treatment-photos small { display: block; margin-bottom: 7px; }
.treatment-photos p { margin: 0; color: var(--color-text-secondary); font-size: 12px; }
.treatment-result__option { min-height: 34px; padding: 0 14px; border: 1px solid var(--color-border); border-radius: 10px; color: var(--color-text-secondary); background: #fff; cursor: pointer; font-size: 12px; font-weight: 650; }
.treatment-result__option.active { border-color: var(--color-primary); color: var(--color-primary); background: var(--color-primary-faint); }
</style>
