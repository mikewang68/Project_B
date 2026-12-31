<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import Hls from 'hls.js'
import { sendDtsClickTelemetry } from '@/services/replayApi'
import {
  openLiveStream,
  type LiveStreamSession,
  type VideoCameraMeta,
  type VideoGridCount,
  type VideoPolicyConfig,
} from '@/services/videoApi'

const props = defineProps<{
  cameras: VideoCameraMeta[]
  videoConfig: VideoPolicyConfig
  systemCode: string
  initialGrid?: VideoGridCount
  selectedCodes?: string[]
  taskId?: string
  projectId?: string
  regionId?: string
}>()

const emit = defineEmits<{
  openPlayback: [cameraCode: string]
}>()

const GRID_OPTIONS: VideoGridCount[] = [1, 4, 8, 9, 16]
const gridCount = ref<VideoGridCount>(props.initialGrid ?? props.videoConfig.defaultGrid ?? 8)
const currentPage = ref(1)
const zoomedCameraCode = ref<string | null>(null)
const liveSessions = ref<Record<string, LiveStreamSession>>({})
const hlsInstances = new Map<string, Hls>()

watch(
  () => props.videoConfig.defaultGrid,
  (next) => {
    if (!props.initialGrid && next) gridCount.value = next
  },
)

const orderedCameras = computed<VideoCameraMeta[]>(() => {
  if (props.selectedCodes && props.selectedCodes.length > 0) {
    const wanted = new Set(props.selectedCodes.map((c) => c.trim().toUpperCase()))
    const prioritized = props.cameras.filter((c) => wanted.has(c.cameraCode.toUpperCase()))
    const rest = props.cameras.filter((c) => !wanted.has(c.cameraCode.toUpperCase()))
    return [...prioritized, ...rest]
  }
  return props.cameras
})

const totalPages = computed(() => Math.max(1, Math.ceil(orderedCameras.value.length / gridCount.value)))

watch(
  () => [orderedCameras.value.length, gridCount.value] as const,
  () => {
    if (currentPage.value > totalPages.value) currentPage.value = totalPages.value
    if (currentPage.value < 1) currentPage.value = 1
  },
)

const pageCameras = computed<VideoCameraMeta[]>(() => {
  const start = (currentPage.value - 1) * gridCount.value
  return orderedCameras.value.slice(start, start + gridCount.value)
})

const visibleSlots = computed<Array<VideoCameraMeta | null>>(() => {
  if (zoomedCameraCode.value) {
    const found = orderedCameras.value.find((c) => c.cameraCode === zoomedCameraCode.value)
    return [found ?? orderedCameras.value[0] ?? null]
  }
  const n = gridCount.value
  const list: Array<VideoCameraMeta | null> = [...pageCameras.value]
  while (list.length < n) list.push(null)
  return list
})

const gridClass = computed(() => {
  if (zoomedCameraCode.value || gridCount.value === 1) return 'grid-1'
  if (gridCount.value === 4) return 'grid-4'
  if (gridCount.value === 9) return 'grid-9'
  if (gridCount.value === 16) return 'grid-16'
  return 'grid-8'
})

async function requestStreamForCamera(cam: VideoCameraMeta, profile: 'SUB' | 'MAIN') {
  const session = await openLiveStream({
    systemCode: props.systemCode,
    cameraCode: cam.cameraCode,
    profile,
    protocol: props.videoConfig.preferProtocol,
    taskId: props.taskId,
    projectId: props.projectId,
    regionId: props.regionId,
  })
  liveSessions.value = { ...liveSessions.value, [cam.cameraCode]: session }
}

function attachVideoElement(cameraCode: string, el: HTMLVideoElement | null) {
  const old = hlsInstances.get(cameraCode)
  if (old) {
    old.destroy()
    hlsInstances.delete(cameraCode)
  }
  if (!el) return
  const sess = liveSessions.value[cameraCode]
  if (!sess?.playUrl) return
  if (sess.protocol === 'HLS' && Hls.isSupported()) {
    const hls = new Hls({ lowLatencyMode: true, enableWorker: true })
    hls.loadSource(sess.playUrl)
    hls.attachMedia(el)
    hlsInstances.set(cameraCode, hls)
  } else if (sess.protocol === 'HLS' || sess.protocol === 'MP4') {
    el.src = sess.playUrl
  }
}

function selectGrid(n: VideoGridCount) {
  zoomedCameraCode.value = null
  gridCount.value = n
  currentPage.value = 1
  sendDtsClickTelemetry({
    action: 'video_grid',
    taskId: props.taskId,
    projectId: props.projectId,
    regionId: props.regionId,
    detail: `切换监控宫格 ${n} 路`,
  })
}

function goPage(nextPage: number) {
  const p = Math.max(1, Math.min(totalPages.value, nextPage))
  if (p === currentPage.value) return
  zoomedCameraCode.value = null
  currentPage.value = p
}

function toggleZoom(cam: VideoCameraMeta | null) {
  if (!cam) return
  if (zoomedCameraCode.value === cam.cameraCode) {
    zoomedCameraCode.value = null
    void requestStreamForCamera(cam, 'SUB')
    sendDtsClickTelemetry({
      action: 'video_zoom',
      taskId: props.taskId,
      regionId: props.regionId,
      detail: `退出单路放大 ${cam.cameraCode}，恢复 ${gridCount.value} 宫格 SUB 子码流`,
    })
  } else {
    zoomedCameraCode.value = cam.cameraCode
    void requestStreamForCamera(cam, 'MAIN')
    sendDtsClickTelemetry({
      action: 'video_zoom',
      taskId: props.taskId,
      regionId: props.regionId,
      detail: `双击放大 ${cam.cameraCode}，切换 MAIN 主码流`,
    })
  }
}

function onKeyDown(evt: KeyboardEvent) {
  if (evt.key === 'Escape' && zoomedCameraCode.value) {
    const prev = orderedCameras.value.find((c) => c.cameraCode === zoomedCameraCode.value) ?? null
    zoomedCameraCode.value = null
    if (prev) void requestStreamForCamera(prev, 'SUB')
  }
}

watch(
  () => [pageCameras.value.map((c) => c.cameraCode).join(','), zoomedCameraCode.value] as const,
  () => {
    for (const cam of pageCameras.value) {
      if (!liveSessions.value[cam.cameraCode]) {
        void requestStreamForCamera(cam, zoomedCameraCode.value === cam.cameraCode ? 'MAIN' : 'SUB')
      }
    }
  },
  { immediate: true },
)

onMounted(() => {
  window.addEventListener('keydown', onKeyDown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeyDown)
  for (const h of hlsInstances.values()) h.destroy()
  hlsInstances.clear()
})
</script>

<template>
  <section class="vw-shell" aria-label="多路实时视频监控墙">
    <div class="vw-bar">
      <div class="vw-bar-left">
        <span class="vw-label">宫格布局：</span>
        <button
          v-for="g in GRID_OPTIONS"
          :key="g"
          type="button"
          class="vw-grid-btn"
          :class="{ active: !zoomedCameraCode && gridCount === g }"
          @click="selectGrid(g)"
        >
          {{ g }} 路
        </button>

        <div v-if="!zoomedCameraCode && totalPages > 1" class="vw-pager" data-testid="video-wall-pager">
          <button type="button" class="vw-grid-btn" :disabled="currentPage <= 1" @click="goPage(currentPage - 1)">
            ◀ 上一页
          </button>
          <span class="vw-page-info">
            第 {{ currentPage }} / {{ totalPages }} 页（共 {{ orderedCameras.length }} 路）
          </span>
          <button type="button" class="vw-grid-btn" :disabled="currentPage >= totalPages" @click="goPage(currentPage + 1)">
            下一页 ▶
          </button>
        </div>

        <button
          v-if="zoomedCameraCode"
          type="button"
          class="vw-grid-btn restore"
          @click="toggleZoom(orderedCameras.find((c) => c.cameraCode === zoomedCameraCode) ?? null)"
        >
          ⤢ 退出单路放大（ESC）
        </button>
      </div>
      <div class="vw-bar-right">
        <span class="vw-policy-chip" :class="{ sys: videoConfig.source === 'SYS_CONFIG' }">
          参数源：{{ videoConfig.source === 'SYS_CONFIG' ? 'SYS动态配置' : '默认兜底' }} · 当前 {{ orderedCameras.length }} 路
        </span>
        <span class="vw-policy-chip">
          子码流 720p@{{ videoConfig.subBitrateMbps }}Mbps · 切片 {{ videoConfig.segmentDurationSec ?? 180 }}s · 主推 {{ videoConfig.preferProtocol }}
        </span>
        <span class="vw-policy-chip">双击任一画面放大 / ESC 还原 · 严守只监不控</span>
      </div>
    </div>

    <div class="vw-grid" :class="gridClass">
      <article
        v-for="(cam, idx) in visibleSlots"
        :key="cam ? cam.cameraCode : `empty-${currentPage}-${idx}`"
        class="vw-cell"
        :class="{ zoomed: Boolean(zoomedCameraCode), alert: cam?.status === 'ALERT' }"
        :data-camera-code="cam?.cameraCode || ''"
        @dblclick="toggleZoom(cam)"
      >
        <template v-if="cam">
          <header class="vw-cell-head">
            <div class="vc-left">
              <span class="vc-dot" :class="cam.online ? 'on' : 'off'"></span>
              <b>{{ cam.cameraCode }}</b>
              <span class="vc-name" :title="`${cam.nameZh || cam.name}${cam.nameEn ? ' / ' + cam.nameEn : ''}`">
                {{ cam.nameZh || cam.name }}
              </span>
              <span v-if="cam.calibrationStatus === 'PENDING_CALIBRATION'" class="vc-pending">待标定</span>
            </div>
            <div class="vc-right">
              <span class="vc-prof">
                {{ zoomedCameraCode === cam.cameraCode ? `MAIN 1080p · ${videoConfig.mainBitrateMbps}M` : `SUB 720p · ${videoConfig.subBitrateMbps}M` }}
              </span>
              <button type="button" class="vc-mini-btn" title="双击或点击切换放大" @click.stop="toggleZoom(cam)">
                {{ zoomedCameraCode === cam.cameraCode ? '还原' : '放大' }}
              </button>
              <button type="button" class="vc-mini-btn" title="按时间段检索该摄像头录像" @click.stop="emit('openPlayback', cam.cameraCode)">
                回放
              </button>
            </div>
          </header>

          <div class="vw-stage">
            <video
              v-if="liveSessions[cam.cameraCode]?.playUrl && (liveSessions[cam.cameraCode]?.protocol === 'HLS' || liveSessions[cam.cameraCode]?.protocol === 'MP4')"
              :ref="(el) => attachVideoElement(cam.cameraCode, el as HTMLVideoElement | null)"
              autoplay
              muted
              playsinline
              controls
              class="vw-media"
            />
            <img
              v-else-if="liveSessions[cam.cameraCode]?.playUrl && (liveSessions[cam.cameraCode]?.protocol === 'MJPEG' || liveSessions[cam.cameraCode]?.protocol === 'SNAPSHOT')"
              :src="liveSessions[cam.cameraCode]?.playUrl || ''"
              :alt="cam.nameZh || cam.name"
              class="vw-media"
            />
            <iframe
              v-else-if="liveSessions[cam.cameraCode]?.playUrl && (liveSessions[cam.cameraCode]?.protocol === 'IFRAME' || liveSessions[cam.cameraCode]?.protocol === 'WEBRTC')"
              :src="liveSessions[cam.cameraCode]?.playUrl || ''"
              class="vw-media"
              :title="cam.nameZh || cam.name"
              sandbox="allow-scripts allow-same-origin"
            />
            <div v-else class="vw-unbound">
              <span class="u-badge">UNBOUND · 未接入现场流</span>
              <div class="u-cam">{{ cam.cameraCode }} · {{ cam.areaCode }}</div>
              <div v-if="cam.nameEn && cam.nameEn !== cam.cameraCode" class="u-en">{{ cam.nameEn }}</div>
              <div class="u-spec">
                目标档位：{{ liveSessions[cam.cameraCode]?.profile || (zoomedCameraCode === cam.cameraCode ? 'MAIN' : 'SUB') }}
                ({{ liveSessions[cam.cameraCode]?.bitrateKbps ? `${liveSessions[cam.cameraCode]?.bitrateKbps} kbps` : `${videoConfig.subBitrateMbps * 1000} kbps` }})
                · 协议预留 {{ videoConfig.preferProtocol }} / HLS / MP4
              </div>
              <small class="u-hint">不以三维画布截帧冒充监控视频；点击右上角「回放」可检索只读 MP4 切片</small>
            </div>
          </div>

          <footer class="vw-cell-foot">
            <span>{{ cam.nameEn && cam.nameEn !== cam.cameraCode ? cam.nameEn : `来源：${cam.sourceSystem}` }}</span>
            <span v-if="cam.cadX != null && cam.cadY != null">CAD ({{ Number(cam.cadX).toFixed(0) }}, {{ Number(cam.cadY).toFixed(0) }})</span>
            <span v-else class="foot-pending">CAD 待标定</span>
          </footer>
        </template>
        <div v-else class="vw-empty-slot">预留通道 #{{ (currentPage - 1) * gridCount + idx + 1 }}（未分配机位）</div>
      </article>
    </div>
  </section>
</template>

<style scoped lang="scss">
.vw-shell {
  display: flex;
  flex-direction: column;
  gap: 10px;
  height: 100%;
  min-height: 0;
}

.vw-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 12px;
  background: rgba(7, 22, 46, 0.92);
  border: 1px solid rgba(56, 189, 248, 0.35);
  border-radius: 8px;
}

.vw-bar-left, .vw-bar-right, .vw-pager {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.vw-pager {
  margin-left: 6px;
  padding-left: 8px;
  border-left: 1px solid rgba(56, 189, 248, 0.25);
}

.vw-page-info {
  font-size: 12px;
  color: #7dd3fc;
  font-weight: 600;
}

.vw-label { font-size: 12px; color: #93c5fd; font-weight: 600; }

.vw-grid-btn {
  padding: 4px 10px; border-radius: 5px; font-size: 12px; cursor: pointer;
  background: rgba(11, 36, 62, 0.9); border: 1px solid rgba(56, 189, 248, 0.4); color: #bae6fd;
  &:disabled { opacity: 0.42; cursor: not-allowed; }
  &.active { background: #065a82; border-color: #00e5ff; color: #fff; font-weight: 700; }
  &.restore { background: rgba(180, 83, 9, 0.35); border-color: #f59e0b; color: #fde68a; font-weight: 700; }
}

.vw-policy-chip {
  font-size: 11px; padding: 2px 8px; border-radius: 99px;
  background: rgba(10, 32, 58, 0.9); border: 1px solid rgba(56, 189, 248, 0.28); color: #94a3b8;
  &.sys { color: #6ee7b7; border-color: rgba(52, 211, 153, 0.5); }
}

.vw-grid {
  flex: 1;
  min-height: 460px;
  display: grid;
  gap: 8px;

  &.grid-1 { grid-template-columns: 1fr; }
  &.grid-4 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  &.grid-8 { grid-template-columns: repeat(4, minmax(0, 1fr)); }
  &.grid-9 { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  &.grid-16 { grid-template-columns: repeat(4, minmax(0, 1fr)); }
}

@media (max-width: 1100px) {
  .vw-grid.grid-8, .vw-grid.grid-16 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}

.vw-cell {
  display: flex;
  flex-direction: column;
  background: rgba(6, 18, 38, 0.95);
  border: 1px solid rgba(56, 189, 248, 0.35);
  border-radius: 8px;
  overflow: hidden;
  min-height: 205px;
  cursor: pointer;
  transition: border-color 0.15s ease;

  &:hover { border-color: #00e5ff; }
  &.zoomed { min-height: 520px; border-color: #00e5ff; box-shadow: 0 0 18px rgba(0, 229, 255, 0.25); }
  &.alert { border-color: #ef4444; }
}

.vw-cell-head {
  display: flex; align-items: center; justify-content: space-between; gap: 6px;
  padding: 5px 8px; background: rgba(10, 34, 62, 0.92); border-bottom: 1px solid rgba(56, 189, 248, 0.22);
  font-size: 11px;
  .vc-left { display: flex; align-items: center; gap: 5px; min-width: 0; b { color: #00e5ff; flex: none; } }
  .vc-name { color: #e0f2fe; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .vc-pending {
    flex: none; font-size: 9.5px; padding: 1px 5px; border-radius: 3px;
    background: rgba(245, 158, 11, 0.2); border: 1px solid rgba(245, 158, 11, 0.5); color: #fde68a;
  }
  .vc-dot {
    width: 7px; height: 7px; border-radius: 50%; flex: none;
    &.on { background: #34d399; box-shadow: 0 0 6px #34d399; }
    &.off { background: #94a3b8; }
  }
  .vc-right { display: flex; align-items: center; gap: 4px; flex: none; }
  .vc-prof { font-size: 10px; color: #7dd3fc; background: rgba(6, 90, 130, 0.35); padding: 1px 5px; border-radius: 3px; }
  .vc-mini-btn {
    padding: 1px 6px; border-radius: 3px; font-size: 10px; cursor: pointer;
    background: rgba(15, 48, 78, 0.9); border: 1px solid rgba(56, 189, 248, 0.45); color: #e0f2fe;
    &:hover { background: #0284c7; color: #fff; }
  }
}

.vw-stage {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  background: radial-gradient(circle at 50% 40%, rgba(12, 52, 82, 0.42), rgba(3, 10, 22, 0.96));
  position: relative;
  min-height: 145px;
}

.vw-media { width: 100%; height: 100%; object-fit: contain; border: 0; background: #000; }

.vw-unbound {
  padding: 10px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 5px;
  .u-badge {
    font-size: 10.5px; font-weight: 700; padding: 2px 9px; border-radius: 99px;
    background: rgba(245, 158, 11, 0.16); border: 1px solid rgba(245, 158, 11, 0.55); color: #fde68a;
  }
  .u-cam { font-size: 12px; font-weight: 600; color: #e0f2fe; }
  .u-en { font-size: 10.5px; color: #a5f3fc; }
  .u-spec { font-size: 10px; color: #7dd3fc; }
  .u-hint { font-size: 10px; color: #94a3b8; max-width: 260px; line-height: 1.4; }
}

.vw-cell-foot {
  display: flex; justify-content: space-between; align-items: center; gap: 6px;
  padding: 3px 8px; font-size: 10px; color: #94a3b8; background: rgba(4, 14, 30, 0.9);
  border-top: 1px solid rgba(56, 189, 248, 0.16);
  span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .foot-pending { color: #fde68a; flex: none; }
}

.vw-empty-slot {
  flex: 1; display: flex; align-items: center; justify-content: center;
  color: #64748b; font-size: 12px;
}
</style>
