<script setup lang="ts">
import { onBeforeUnmount, shallowRef, useId, useTemplateRef } from 'vue'
import { downloadFile } from '@/api/download'
import { captureMap, type SnapshotOptions } from './mapSnapshot'

const props = defineProps<Omit<SnapshotOptions, 'includeNames'> & { surface: HTMLElement | null; hasPeople: boolean }>()
const title = useId()
const dialog = useTemplateRef<HTMLDialogElement>('dialog')
const names = shallowRef(false)
const error = shallowRef('')
const preview = shallowRef<(Awaited<ReturnType<typeof captureMap>> & { url: string })>()
let generation = 0
function release() {
  generation++
  if (preview.value) URL.revokeObjectURL(preview.value.url)
  preview.value = undefined
  error.value = ''
}
async function capture() {
  release()
  const request = generation
  try {
    if (!props.surface) throw new Error()
    const result = await captureMap(props.surface, {
      includeNames: props.hasPeople && names.value, ruler: props.ruler, caption: props.caption,
    })
    if (request === generation && dialog.value?.open) preview.value = { ...result, url: URL.createObjectURL(result.blob) }
  } catch {
    if (request === generation) error.value = '未能生成图片，请确认地图已加载，或使用支持本地图片导出的浏览器。'
  }
}
function open() {
  names.value = false
  dialog.value?.showModal()
  void capture()
}
function close() {
  release()
  if (dialog.value?.open) dialog.value.close()
}
function save() {
  if (preview.value) downloadFile(preview.value.blob, preview.value.filename)
}
defineExpose({ open, close })
onBeforeUnmount(release)
</script>

<template>
  <dialog ref="dialog" class="map-export-panel" :aria-labelledby="title" @click.stop @keydown.stop @close="!dialog?.open && release()">
    <header><strong :id="title">地图截图与导出</strong><form method="dialog"><button aria-label="关闭截图预览" autofocus>×</button></form></header>
    <div class="picture">
      <img v-if="preview" :src="preview.url" alt="当前地图视野的 PNG 导出预览" />
      <p v-else role="status">{{ error || '正在生成地图截图…' }}</p>
    </div>
    <div class="options">
      <label v-if="hasPeople"><input v-model="names" type="checkbox" @change="capture" />包含图上可见的人员姓名</label>
      <span v-if="preview">{{ preview.width }} × {{ preview.height }} px</span>
    </div>
    <p>仅在本机生成，保留当前视野和可见图层。请核对图中位置及人员信息后再保存。</p>
    <footer>
      <button type="button" @click="capture">重新截图</button>
      <button type="button" class="save" :disabled="!preview" @click="save">保存 PNG</button>
    </footer>
  </dialog>
</template>

<style scoped>
.map-export-panel { margin: auto; padding: 16px; width: min(850px, 95vw); max-height: 94dvh; overflow: auto;
  overscroll-behavior: contain; border: 1px solid #cbd8e4; border-radius: 14px; color: #203f59; background: #fff;
  box-shadow: 0 12px 60px #061a3350; font: 14px/1.5 'Microsoft YaHei', sans-serif; }
:global(html:has(.map-export-panel[open])) { overflow: hidden; }
.map-export-panel::backdrop { background: #06162a91; }
header, footer, label, .options { display: flex; align-items: center; gap: 8px; }
header, .options { justify-content: space-between; flex-wrap: wrap; }
header { margin-bottom: 10px; font-size: 16px; }
.picture { display: grid; place-items: center; min-height: 100px; background: #809db71a; overflow: hidden; border-radius: 6px; }
img { display: block; max-width: 100%; max-height: 55dvh; object-fit: contain; }
.options { margin-top: 10px; font-size: 13px; }
label { min-height: 32px; cursor: pointer; }
input { accent-color: #006c87; width: 16px; height: 16px; }
p { padding: 6px 0; margin: 0; font-size: 13px; }
footer { justify-content: flex-end; margin-top: 8px; }
button { min-height: 36px; min-width: 36px; border-radius: 7px; background: #e8eff6; padding: 0 12px; border: 0; color: #234561; font: inherit; cursor: pointer; }
header button { font-size: 21px; }
button:hover { box-shadow: inset 0 0 0 2px #4091af; }
button:focus-visible, input:focus-visible { outline: 2px solid #0b99bd; outline-offset: 2px; }
.save { color: white; background: #076386; }
.save:disabled { opacity: .55; cursor: wait; }
[data-theme='dark'] .map-export-panel { color: #d9efff; background: #0e263e; border-color: #3a6586; color-scheme: dark; }
</style>
