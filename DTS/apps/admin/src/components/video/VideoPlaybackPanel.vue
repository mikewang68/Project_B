<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import Hls from 'hls.js'
import { sendDtsClickTelemetry } from '@/services/replayApi'
import {
  openVideoPlayback,
  searchVideoRecordings,
  type PlaybackSession,
  type VideoCameraMeta,
  type VideoRecordingsResult,
} from '@/services/videoApi'

const props = defineProps<{
  cameras: VideoCameraMeta[]
  systemCode: string
  initialCameraCode?: string
  initialStartTime?: string
  initialEndTime?: string
  taskId?: string
  projectId?: string
  regionId?: string
}>()

function toLocalDatetimeInput(d: Date): string {
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}`
}

const now = new Date()
const oneHourAgo = new Date(now.getTime() - 3600 * 1000)

const cameraCode = ref(props.initialCameraCode || props.cameras[0]?.cameraCode || 'CAM-01')
const startLocal = ref(props.initialStartTime ? toLocalDatetimeInput(new Date(props.initialStartTime)) : toLocalDatetimeInput(oneHourAgo))
const endLocal = ref(props.initialEndTime ? toLocalDatetimeInput(new Date(props.initialEndTime)) : toLocalDatetimeInput(now))
const taskIdInput = ref(props.taskId || '')

const loading = ref(false)
const recResult = ref<VideoRecordingsResult | null>(null)
const playbackSession = ref<PlaybackSession | null>(null)
const playbackRate = ref(1)
const videoRef = ref<HTMLVideoElement | null>(null)
let hls: Hls | null = null

watch(
  () => props.initialCameraCode,
  (code) => {
    if (code) cameraCode.value = code
  },
)

watch(
  () => props.cameras,
  (cams) => {
    if (cams.length > 0 && !cams.some((c) => c.cameraCode === cameraCode.value)) {
      cameraCode.value = cams[0].cameraCode
    }
  },
)

function applyQuickHours(hours: number) {
  const end = new Date()
  const start = new Date(end.getTime() - hours * 3600 * 1000)
  startLocal.value = toLocalDatetimeInput(start)
  endLocal.value = toLocalDatetimeInput(end)
  void queryRecordings()
}

function destroyHls() {
  if (hls) {
    hls.destroy()
    hls = null
  }
}

async function queryRecordings() {
  if (!cameraCode.value) return
  loading.value = true
  const stIso = new Date(startLocal.value).toISOString()
  const etIso = new Date(endLocal.value).toISOString()

  sendDtsClickTelemetry({
    action: 'video_playback',
    taskId: taskIdInput.value || undefined,
    projectId: props.projectId,
    regionId: props.regionId,
    detail: `检索录像 ${cameraCode.value} ${startLocal.value}~${endLocal.value}`,
  })

  const [rec, pb] = await Promise.all([
    searchVideoRecordings({
      systemCode: props.systemCode,
      cameraCode: cameraCode.value,
      startTime: stIso,
      endTime: etIso,
      projectId: props.projectId,
      regionId: props.regionId,
    }),
    openVideoPlayback({
      systemCode: props.systemCode,
      cameraCode: cameraCode.value,
      startTime: stIso,
      endTime: etIso,
      taskId: taskIdInput.value || undefined,
      projectId: props.projectId,
      regionId: props.regionId,
    }),
  ])

  loading.value = false
  recResult.value = rec
  playbackSession.value = pb
}

watch(
  () => [playbackSession.value?.playUrl, playbackSession.value?.format, videoRef.value] as const,
  ([url, fmt, el]) => {
    destroyHls()
    if (!url || !el) return
    if (fmt === 'HLS' && Hls.isSupported()) {
      hls = new Hls({ enableWorker: true })
      hls.loadSource(url)
      hls.attachMedia(el)
    } else {
      el.src = url
    }
    el.playbackRate = playbackRate.value
  },
  { flush: 'post' },
)

function setSpeed(speed: number) {
  playbackRate.value = speed
  if (videoRef.value) videoRef.value.playbackRate = speed
}

const rangeDurationMin = computed(() => {
  const s = new Date(startLocal.value).getTime()
  const e = new Date(endLocal.value).getTime()
  if (!Number.isFinite(s) || !Number.isFinite(e) || e <= s) return 0
  return Math.round((e - s) / 60000)
})

onBeforeUnmount(() => {
  destroyHls()
})
</script>

<template>
  <section class="vpb-shell" aria-label="按时间段历史监控录像检索与回放">
    <div class="vpb-form">
      <label class="vpb-field">
        <span>摄像头点位</span>
        <select v-model="cameraCode" class="vpb-ctrl">
          <option v-for="c in cameras" :key="c.cameraCode" :value="c.cameraCode">
            {{ c.cameraCode }} · {{ c.name }}
          </option>
        </select>
      </label>
      <label class="vpb-field">
        <span>开始时间</span>
        <input v-model="startLocal" type="datetime-local" class="vpb-ctrl" />
      </label>
      <label class="vpb-field">
        <span>结束时间</span>
        <input v-model="endLocal" type="datetime-local" class="vpb-ctrl" />
      </label>
      <label class="vpb-field">
        <span>关联 TaskID（可选）</span>
        <input v-model="taskIdInput" type="text" class="vpb-ctrl" placeholder="如 TL-GY000001" />
      </label>
      <div class="vpb-btns">
        <button type="button" class="vpb-btn primary" :disabled="loading" @click="queryRecordings">
          {{ loading ? '检索中…' : '🔍 检索时间段录像' }}
        </button>
        <button type="button" class="vpb-btn" @click="applyQuickHours(1)">近 1 小时</button>
        <button type="button" class="vpb-btn" @click="applyQuickHours(6)">近 6 小时</button>
        <button type="button" class="vpb-btn" @click="applyQuickHours(24)">近 24 小时</button>
      </div>
    </div>

    <!-- 录像分段色带与空缺提示 -->
    <div class="vpb-timeline-card">
      <div class="tl-head">
        <b>录像时间轴分段色带（跨度 {{ rangeDurationMin }} 分钟）</b>
        <span v-if="recResult" class="tl-status" :class="recResult.segments.length > 0 ? 'has' : 'gap'">
          {{ recResult.segments.length > 0 ? `命中 ${recResult.segments.length} 段录像` : `空缺 / ${recResult.upstreamStatus}` }}
        </span>
      </div>
      <div class="tl-bar">
        <template v-if="recResult && recResult.segments.length > 0">
          <div
            v-for="seg in recResult.segments"
            :key="seg.clipId"
            class="tl-seg"
            :class="seg.type.toLowerCase()"
            :title="`${seg.clipId}: ${seg.startTime} ~ ${seg.endTime}`"
          >
            {{ seg.type === 'EVENT' ? '事件高清段' : '定时子码流段' }}
          </div>
        </template>
        <div v-else class="tl-gap">
          无录像空缺段（{{ recResult?.upstreamStatus || '点击“检索时间段录像”查询现场 NVR 分段' }} · 绝不循环播放假视频充数）
        </div>
      </div>
      <p v-if="recResult?.note" class="tl-note">{{ recResult.note }}</p>
    </div>

    <!-- 录像回放播放视口 -->
    <div class="vpb-player-card">
      <div v-if="playbackSession?.playUrl" class="vpb-video-wrap">
        <video ref="videoRef" controls playsinline class="vpb-video" />
        <div class="vpb-speed-row">
          <span>回放倍速：</span>
          <button
            v-for="sp in [0.5, 1, 2, 4]"
            :key="sp"
            type="button"
            class="vpb-btn"
            :class="{ primary: playbackRate === sp }"
            @click="setSpeed(sp)"
          >
            {{ sp }}x
          </button>
        </div>
      </div>
      <div v-else class="vpb-unbound-stage">
        <span class="u-pill">{{ playbackSession?.status || '待检索' }} · SYS-E-12 VIDEO_CLIP 契约就绪</span>
        <b>{{ cameraCode }} 历史录像回放窗口（支持 HLS / MP4 拖动与 0.5x~4x 倍速）</b>
        <p>
          {{
            playbackSession?.message ||
            '请选择摄像头与时间段并点击“检索时间段录像”。待现场 NVR（GB/T 28181）或 SCS 录像检索口对接返回有效 playUrl 后，本播放器无需改代码即可直接播控。'
          }}
        </p>
        <div class="u-policy">
          录像策略：子码流 720p@2Mbps 24h 连续录于现场 NVR 硬盘 + 告警前后（-15s/+30s）1080p 主码流增强 · 默认留存 {{ recResult?.retentionDays ?? 15 }} 天
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
.vpb-shell { display: flex; flex-direction: column; gap: 12px; }

.vpb-form {
  display: flex; align-items: flex-end; gap: 10px; flex-wrap: wrap;
  padding: 12px; background: rgba(7, 22, 46, 0.92);
  border: 1px solid rgba(56, 189, 248, 0.35); border-radius: 8px;
}

.vpb-field {
  display: flex; flex-direction: column; gap: 4px; font-size: 11px; color: #93c5fd;
  .vpb-ctrl {
    padding: 5px 8px; border-radius: 5px; font-size: 12px; min-width: 170px;
    background: rgba(4, 15, 32, 0.95); border: 1px solid rgba(56, 189, 248, 0.4); color: #e0f2fe;
  }
}

.vpb-btns { display: flex; gap: 6px; flex-wrap: wrap; }
.vpb-btn {
  padding: 6px 11px; border-radius: 5px; font-size: 12px; cursor: pointer;
  background: rgba(11, 38, 66, 0.9); border: 1px solid rgba(56, 189, 248, 0.42); color: #bae6fd;
  &.primary { background: #065a82; border-color: #00e5ff; color: #fff; font-weight: 700; }
  &:disabled { opacity: 0.55; cursor: wait; }
}

.vpb-timeline-card, .vpb-player-card {
  padding: 12px; background: rgba(7, 20, 42, 0.92);
  border: 1px solid rgba(56, 189, 248, 0.32); border-radius: 8px;
}

.tl-head {
  display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; font-size: 12px;
  .tl-status {
    font-size: 11px; padding: 2px 8px; border-radius: 99px;
    &.has { background: rgba(16, 185, 129, 0.2); color: #6ee7b7; }
    &.gap { background: rgba(245, 158, 11, 0.18); color: #fde68a; }
  }
}

.tl-bar {
  min-height: 30px; border-radius: 6px; overflow: hidden; display: flex; align-items: center;
  background: rgba(3, 12, 26, 0.95); border: 1px dashed rgba(148, 163, 184, 0.35);
}
.tl-seg {
  padding: 6px 10px; font-size: 11px; color: #fff;
  &.timed { background: #0284c7; }
  &.event { background: #d97706; }
}
.tl-gap { width: 100%; text-align: center; font-size: 11.5px; color: #94a3b8; padding: 6px; }
.tl-note { margin: 8px 0 0; font-size: 11.5px; color: #fde68a; }

.vpb-video-wrap { display: flex; flex-direction: column; gap: 8px; }
.vpb-video { width: 100%; max-height: 440px; background: #000; border-radius: 6px; }
.vpb-speed-row { display: flex; align-items: center; gap: 6px; font-size: 12px; color: #93c5fd; }

.vpb-unbound-stage {
  min-height: 260px; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px;
  text-align: center; padding: 20px;
  .u-pill {
    font-size: 11px; font-weight: 700; padding: 3px 10px; border-radius: 99px;
    background: rgba(245, 158, 11, 0.16); border: 1px solid rgba(245, 158, 11, 0.55); color: #fde68a;
  }
  b { font-size: 14px; color: #e0f2fe; }
  p { margin: 0; max-width: 620px; font-size: 12px; color: #94a3b8; line-height: 1.6; }
  .u-policy {
    font-size: 11.5px; color: #7dd3fc; background: rgba(6, 90, 130, 0.25);
    border: 1px solid rgba(56, 189, 248, 0.35); border-radius: 6px; padding: 6px 12px;
  }
}
</style>
