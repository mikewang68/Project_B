<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import MobileEvidenceUpload from '@/components/mobile/MobileEvidenceUpload.vue'
import { mobileApi } from '@/api/mobile'
import type { IncidentPhoto } from '@/types/incident'

const router = useRouter()
const report = reactive({ area: '', deviceCode: '', eventType: '', description: '' })
const clientReportId = crypto.randomUUID()
const photos = ref<IncidentPhoto[]>([])
const uploading = ref(false)
const submitting = ref(false)
const error = ref('')
const categories = ['人员安全隐患', '设备安全隐患', '作业区域异常']

async function submit(): Promise<void> {
  if (uploading.value || submitting.value) return
  if (!photos.value.length) {
    error.value = '请拍照或选择一张现场照片'
    return
  }
  error.value = ''
  submitting.value = true
  try {
    const event = await mobileApi.reportHazard({ ...report, clientReportId, photoIds: photos.value.map(photo => photo.id) })
    await router.replace({ name: 'mobile-alert-detail', params: { id: event.id } })
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '填报提交失败'
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="m-detail">
    <header class="m-detail__head"><h2>现场异常填报</h2></header>
    <form class="m-info-card hazard-form" @submit.prevent="submit">
      <label>区域 <input v-model.trim="report.area" maxlength="64" required placeholder="输入作业区域或区域编码" /></label>
      <label>设备编号 <input v-model.trim="report.deviceCode" maxlength="96" required /></label>
      <label>异常类型
        <select v-model="report.eventType" required>
          <option value="" disabled>选择异常类型</option>
          <option v-for="category in categories" :key="category">{{ category }}</option>
        </select>
      </label>
      <label>现场情况 <textarea v-model.trim="report.description" maxlength="600" required rows="3" /></label>
      <div><strong>现场照片</strong>
        <MobileEvidenceUpload :photos="photos" @add="photos.push($event)" @remove="photos = photos.filter(p => p.id !== $event)"
          @uploading="uploading = $event" />
      </div>
      <p v-if="error" role="alert">{{ error }}</p>
      <button v-permission="{permission:'safety:module:alert:handle',menu:'SCS:mobile-alerts',action:'EDIT'}" type="submit"
        class="m-btn m-btn--primary m-btn--block" :disabled="submitting || uploading">提交异常填报</button>
    </form>
  </div>
</template>

<style scoped>
.hazard-form, .hazard-form label { display: grid; gap: 8px; }
.hazard-form { gap: 14px; }
.hazard-form input, .hazard-form select, .hazard-form textarea {
  min-width: 0; width: 100%; min-height: 48px; padding: 9px; font: inherit; border: 1px solid var(--color-border); border-radius: 6px;
}
.hazard-form button { min-height: 48px; }
</style>
