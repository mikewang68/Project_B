<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { Delete, Picture } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus/es'
import type { IncidentPhoto } from '@/types/incident'
import { mobileApi } from '@/api/mobile'

const props = defineProps<{ photos: IncidentPhoto[]; eventId?: string }>()
const emit = defineEmits<{
  add: [photo: IncidentPhoto]
  remove: [id: string]
  uploading: [value: boolean]
}>()

const fileInput = ref<HTMLInputElement>()
const uploading = ref(false)
const previews = new Map<string, string>()

function pickLocal(): void {
  fileInput.value?.click()
}

async function onFile(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || uploading.value || props.photos.length >= 3) return
  if (file.size > 1048576) {
    ElMessage.warning('请选择 1 MB 以内的照片')
    return
  }
  uploading.value = true
  emit('uploading', true)
  try {
    const photo = await mobileApi.uploadPhoto(file, props.eventId)
    const thumb = URL.createObjectURL(file)
    previews.set(photo.id, thumb)
    emit('add', { id: photo.id, name: photo.name, thumb, time: photo.uploadedAt, uploadedBy: photo.uploadedBy })
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '照片上传失败')
  } finally {
    uploading.value = false
    emit('uploading', false)
  }
}

function remove(id: string): void {
  const url = previews.get(id)
  if (url) URL.revokeObjectURL(url)
  previews.delete(id)
  emit('remove', id)
}
onBeforeUnmount(() => previews.forEach(url => URL.revokeObjectURL(url)))
</script>

<template>
  <div class="m-upload">
    <div class="m-upload__actions">
      <button type="button" class="m-btn m-btn--ghost" :disabled="uploading || photos.length >= 3" @click="pickLocal">
        <el-icon><Picture /></el-icon>{{ uploading ? '上传中…' : '拍照或选择照片' }}
      </button>
      <input ref="fileInput" type="file" accept="image/jpeg,image/png" capture="environment" aria-label="现场照片" hidden @change="onFile" />
    </div>
    <div v-if="props.photos.length" class="m-upload__list">
      <div v-for="p in props.photos" :key="p.id" class="m-upload__item">
        <img :src="p.thumb === 'mock' ? undefined : p.thumb" alt="现场证据" width="96" height="72" loading="lazy" />
        <span v-if="p.thumb === 'mock'" class="m-upload__placeholder">已上传</span>
        <div>
          <b>{{ p.name }}</b>
          <small>{{ p.uploadedBy }} · 已上传</small>
        </div>
        <button type="button" class="m-upload__del" :aria-label="'移除 ' + p.name" @click="remove(p.id)">
          <el-icon><Delete /></el-icon>
        </button>
      </div>
    </div>
  </div>
</template>
