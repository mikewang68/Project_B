<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import VideoWall from '@/components/video/VideoWall.vue'
import VideoPlaybackPanel from '@/components/video/VideoPlaybackPanel.vue'
import { buildSsoStartUrl } from '@/services/ssoJumpUrl'
import {
  buildVideoEmbedUrl,
  calcVideoStorageEstimate,
  DEFAULT_VIDEO_POLICY,
  fetchVideoCameras,
  normalizeGridCount,
  type VideoCameraMeta,
  type VideoGridCount,
  type VideoPolicyConfig,
} from '@/services/videoApi'

const route = useRoute()

const isEmbed = computed(() => route.query.embed === '1' || route.query.fullscreen === '1')
const systemCode = computed(() => String(route.query.systemCode || 'DTS').toUpperCase())
const projectId = computed(() => String(route.query.projectId || ''))
const regionId = computed(() => String(route.query.regionId || 'SHEN_TIE'))
const taskId = computed(() => String(route.query.taskId || ''))
const deviceCodeQuery = computed(() => String(route.query.deviceCode || '').trim())
const areaCodeQuery = computed(() => String(route.query.areaCode || '').trim())
const targetTimeQuery = computed(() => String(route.query.targetTime || '').trim())
const preSecQuery = computed(() => (route.query.preSec ? Number(route.query.preSec) : undefined))
const postSecQuery = computed(() => (route.query.postSec ? Number(route.query.postSec) : undefined))
const safeReturnUrl = computed(() => {
  const raw = String(route.query.returnUrl || '').trim()
  if (!raw) return ''
  try {
    const u = new URL(raw)
    if (u.protocol === 'https:' || u.protocol === 'http:') return u.toString()
  } catch {
    if (raw.startsWith('/')) return raw
  }
  return ''
})
const portalUrl = computed(() => {
  if (typeof window !== 'undefined') {
    const h = window.location.hostname.toLowerCase()
    if (h === 'bproject.de5.net' || h.endsWith('.bproject.de5.net')) return 'https://bproject.de5.net/portal/'
  }
  return 'https://portal.bpoc.internal/portal/'
})
const initialGrid = computed<VideoGridCount | undefined>(() =>
  route.query.grid ? normalizeGridCount(String(route.query.grid)) : undefined,
)
const selectedCodes = computed<string[]>(() => {
  const raw = String(route.query.cameraCodes || route.query.cameraCode || '').trim()
  return raw ? raw.split(',').map((s) => s.trim()).filter(Boolean) : []
})

const activeTab = ref<'live' | 'playback' | 'sdk'>(
  route.query.mode === 'playback' || Boolean(route.query.targetTime) ? 'playback' : 'live',
)
const playbackCameraCode = ref(selectedCodes.value[0] || 'CAM-01')

const loading = ref(false)
const unauthorized = ref(false)
const errorMsg = ref('')
const cameras = ref<VideoCameraMeta[]>([])
const videoConfig = ref<VideoPolicyConfig>({ ...DEFAULT_VIDEO_POLICY })
const storageNote = ref('')

// 存储测算交互滑块（默认 25 路 × 15 天，与第 27 次组会口径对齐）
const calcCams = ref(25)
const calcDays = ref(15)
const subEstimate = computed(() =>
  calcVideoStorageEstimate({
    cameraCount: calcCams.value,
    bitrateMbps: videoConfig.value.subBitrateMbps,
    days: calcDays.value,
    liveWallCount: 8,
  }),
)
const mainEstimate = computed(() =>
  calcVideoStorageEstimate({
    cameraCount: calcCams.value,
    bitrateMbps: videoConfig.value.mainBitrateMbps,
    days: calcDays.value,
    liveWallCount: 8,
  }),
)
const k4Estimate = computed(() =>
  calcVideoStorageEstimate({
    cameraCount: calcCams.value,
    bitrateMbps: 8,
    days: calcDays.value,
    liveWallCount: 8,
  }),
)

const embedExampleUrl = computed(() =>
  buildVideoEmbedUrl({
    origin: typeof window !== 'undefined' ? window.location.origin : 'https://dts.bpoc.internal',
    systemCode: 'PSMS',
    cameraCodes: ['CAM-01', 'CAM-02', 'CAM-04', 'CAM-07'],
    mode: 'live',
    grid: 8,
    taskId: taskId.value || 'TL-GY000001',
  }),
)

const ssoUrl = computed(() => {
  const origin = typeof window !== 'undefined' ? window.location.origin : 'https://dts.bpoc.internal'
  const next = `/dts${route.fullPath}`
  return buildSsoStartUrl(origin, 'DTS:home', next, origin)
})

async function loadCameras() {
  loading.value = true
  errorMsg.value = ''
  const [allRes, matchedRes] = await Promise.all([
    fetchVideoCameras({
      systemCode: systemCode.value,
      projectId: projectId.value || undefined,
      regionId: regionId.value || undefined,
    }),
    deviceCodeQuery.value || areaCodeQuery.value
      ? fetchVideoCameras({
          systemCode: systemCode.value,
          projectId: projectId.value || undefined,
          regionId: regionId.value || undefined,
          deviceCode: deviceCodeQuery.value || undefined,
          areaCode: areaCodeQuery.value || undefined,
        })
      : Promise.resolve(null),
  ])
  loading.value = false
  unauthorized.value = Boolean(allRes.unauthorized)
  if (!allRes.ok) {
    errorMsg.value = allRes.errorMessage || '监控点位加载失败'
    return
  }
  cameras.value = allRes.cameras
  videoConfig.value = allRes.videoConfig
  storageNote.value = allRes.storageEstimateNote || ''
  if (videoConfig.value.totalCount && videoConfig.value.totalCount >= 1) {
    calcCams.value = videoConfig.value.totalCount
  }

  if (selectedCodes.value[0]) {
    playbackCameraCode.value = selectedCodes.value[0].toUpperCase()
  } else if (matchedRes?.ok && matchedRes.cameras.length > 0) {
    playbackCameraCode.value = matchedRes.cameras[0].cameraCode
  } else if (cameras.value.length > 0 && !cameras.value.some((c) => c.cameraCode === playbackCameraCode.value)) {
    playbackCameraCode.value = cameras.value[0].cameraCode
  }
}

function openCameraPlayback(camCode: string) {
  playbackCameraCode.value = camCode
  activeTab.value = 'playback'
}

onMounted(() => {
  void loadCameras()
})
</script>

<template>
  <div class="vw-page" :class="{ embed: isEmbed }">
    <header v-if="!isEmbed" class="vw-header">
      <div>
        <h1>多路视频监控公共中心（SYS-E-12 · 动态多路分页 / 双击放大 / 只读 MP4 切片回放）</h1>
        <p>调用方：<b>{{ systemCode }}</b> · 区域：<b>{{ regionId }}</b> · 动态在册机位：<b>{{ cameras.length }} 路</b> · 切片周期：<b>{{ videoConfig.segmentDurationSec ?? 180 }}s</b> · 严守只监不控红线</p>
      </div>
      <div class="vw-head-right">
        <button type="button" class="vw-tab" :class="{ active: activeTab === 'live' }" @click="activeTab = 'live'">
          📺 多路实时监控墙 ({{ cameras.length }})
        </button>
        <button type="button" class="vw-tab" :class="{ active: activeTab === 'playback' }" @click="activeTab = 'playback'">
          ⏪ 按时间点 MP4 回放
        </button>
        <button type="button" class="vw-tab" :class="{ active: activeTab === 'sdk' }" @click="activeTab = 'sdk'">
          🧮 容量测算 & 公共函数 SDK
        </button>
        <a v-if="safeReturnUrl" :href="safeReturnUrl" class="vw-back">← 返回原系统</a>
        <RouterLink to="/" class="vw-back">← 三维作业台</RouterLink>
        <a :href="portalUrl" class="vw-back">统一门户</a>
      </div>
    </header>

    <div v-else class="vw-embed-tabs">
      <span>视频公共组件 [{{ systemCode }}] · {{ cameras.length }} 路</span>
      <div class="et-btns">
        <button type="button" class="vw-tab mini" :class="{ active: activeTab === 'live' }" @click="activeTab = 'live'">实时监控墙</button>
        <button type="button" class="vw-tab mini" :class="{ active: activeTab === 'playback' }" @click="activeTab = 'playback'">MP4 切片回放</button>
      </div>
    </div>

    <div v-if="unauthorized" class="vw-banner warn">
      <div>
        <b>当前浏览器未建立统一登录会话（401）</b>
        <p>视频公共只读接口校验统一 SSO Cookie，请点击右侧按钮经门户免登进入。</p>
      </div>
      <a :href="ssoUrl" class="vw-sso-link">经统一门户免登进入 →</a>
    </div>

    <div v-else-if="errorMsg" class="vw-banner err">{{ errorMsg }}</div>

    <main class="vw-content">
      <div v-if="loading && cameras.length === 0" class="vw-loading">正在加载 SYS-E-12 动态摄像头台账与 SYS 视频参数…</div>

      <VideoWall
        v-else-if="activeTab === 'live'"
        :cameras="cameras"
        :video-config="videoConfig"
        :system-code="systemCode"
        :initial-grid="initialGrid"
        :selected-codes="selectedCodes"
        :task-id="taskId || undefined"
        :project-id="projectId || undefined"
        :region-id="regionId || undefined"
        @open-playback="openCameraPlayback"
      />

      <VideoPlaybackPanel
        v-else-if="activeTab === 'playback'"
        :cameras="cameras"
        :system-code="systemCode"
        :initial-camera-code="playbackCameraCode"
        :initial-start-time="route.query.startTime ? String(route.query.startTime) : undefined"
        :initial-end-time="route.query.endTime ? String(route.query.endTime) : undefined"
        :initial-target-time="targetTimeQuery || undefined"
        :pre-sec="preSecQuery"
        :post-sec="postSecQuery"
        :auto-query="Boolean(targetTimeQuery || (route.query.startTime && route.query.endTime))"
        :task-id="taskId || undefined"
        :project-id="projectId || undefined"
        :region-id="regionId || undefined"
      />

      <section v-else class="vw-sdk-panel">
        <div class="sdk-card">
          <h3>一、中等清晰度码流与存储容量测算（对齐第 27 次组会笔记本实测基准）</h3>
          <p class="sdk-note">{{ storageNote }}</p>
          <div class="calc-inputs">
            <label>场站总摄像头路数：<input v-model.number="calcCams" type="number" min="1" max="256" /> 路</label>
            <label>录像留存天数：<input v-model.number="calcDays" type="number" min="1" max="180" /> 天</label>
          </div>
          <table class="calc-table">
            <thead>
              <tr>
                <th>清晰度档位</th>
                <th>单路码率</th>
                <th>8 路同屏带宽（含 15% 开销）</th>
                <th>{{ calcCams }} 路 × {{ calcDays }} 天监控盘容量</th>
                <th>若误放 Ceph 三副本裸盘占用</th>
              </tr>
            </thead>
            <tbody>
              <tr class="rec">
                <td><b>推荐 · 720p H.264 15fps 子码流（180s +faststart 切片）</b></td>
                <td>{{ videoConfig.subBitrateMbps }} Mbps</td>
                <td>{{ subEstimate.liveWallBandwidthMbps.toFixed(1) }} Mbps（≈{{ subEstimate.liveWallWithOverheadMbps.toFixed(1) }} Mbps）</td>
                <td><b>{{ subEstimate.logicalTb.toFixed(2) }} TB</b></td>
                <td>{{ subEstimate.ceph3xTb.toFixed(2) }} TB（建议落 NVR/独立监控盘）</td>
              </tr>
              <tr>
                <td>1080p H.264 主码流（双击放大 / 告警事件增强）</td>
                <td>{{ videoConfig.mainBitrateMbps }} Mbps</td>
                <td>{{ mainEstimate.liveWallBandwidthMbps.toFixed(1) }} Mbps（≈{{ mainEstimate.liveWallWithOverheadMbps.toFixed(1) }} Mbps）</td>
                <td>{{ mainEstimate.logicalTb.toFixed(2) }} TB</td>
                <td>{{ mainEstimate.ceph3xTb.toFixed(2) }} TB</td>
              </tr>
              <tr class="warn">
                <td>对照组 · 4K 8Mbps（不推荐常态全录）</td>
                <td>8 Mbps</td>
                <td>{{ k4Estimate.liveWallBandwidthMbps.toFixed(1) }} Mbps（≈{{ k4Estimate.liveWallWithOverheadMbps.toFixed(1) }} Mbps）</td>
                <td>{{ k4Estimate.logicalTb.toFixed(2) }} TB</td>
                <td>{{ k4Estimate.ceph3xTb.toFixed(2) }} TB（极易压垮存储）</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="sdk-card">
          <h3>二、跨系统公共函数 SDK（<code>bpocReplayVideoSdk.ts/.js</code> · 一行挂按钮，严守单窗规范）</h3>
          <ol class="sdk-list">
            <li><b>操作日志纯动画复现</b>：<code>openTaskReplay({ taskId, systemCode: 'PSMS', mode: 'same-tab' })</code></li>
            <li><b>按时间点提取硬盘 MP4 切片</b>：<code>openVideoClipByTime({ systemCode: 'PSMS', deviceCode: 'CR-02', targetTime: '2026-12-25T09:05:30+08:00', mode: 'modal-iframe' })</code></li>
            <li><b>页内嵌入式 iframe 地址</b>（React 19 / Vue 3 / 原生 JS 通用）：</li>
          </ol>
          <pre class="sdk-code">&lt;iframe src="{{ embedExampleUrl }}" width="100%" height="620" frameborder="0"&gt;&lt;/iframe&gt;</pre>
        </div>
      </section>
    </main>
  </div>
</template>

<style scoped lang="scss">
.vw-page {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: #061326;
  color: #e0f2fe;
  padding: 12px 16px;
  gap: 10px;
  overflow-y: auto;

  &.embed { padding: 6px 8px; }
}

.vw-header {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 10px 14px; background: rgba(7, 22, 46, 0.94);
  border: 1px solid rgba(56, 189, 248, 0.35); border-radius: 8px;
  h1 { margin: 0; font-size: 16px; color: #f0f9ff; }
  p { margin: 3px 0 0; font-size: 11.5px; color: #93c5fd; b { color: #00e5ff; } }
}

.vw-head-right { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.vw-tab {
  padding: 6px 12px; border-radius: 6px; font-size: 12px; cursor: pointer;
  background: rgba(11, 36, 62, 0.9); border: 1px solid rgba(56, 189, 248, 0.4); color: #bae6fd;
  &.active { background: #065a82; border-color: #00e5ff; color: #fff; font-weight: 700; }
  &.mini { padding: 3px 9px; font-size: 11px; }
}
.vw-back {
  padding: 6px 10px; border-radius: 6px; font-size: 12px; text-decoration: none;
  border: 1px solid rgba(56, 189, 248, 0.45); color: #7dd3fc;
  &:hover { background: rgba(6, 90, 130, 0.45); color: #fff; }
}

.vw-embed-tabs {
  display: flex; justify-content: space-between; align-items: center;
  padding: 4px 8px; background: rgba(7, 22, 46, 0.94); border-radius: 6px; font-size: 11.5px; color: #7dd3fc;
  .et-btns { display: flex; gap: 6px; }
}

.vw-banner {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 10px 12px; border-radius: 8px; font-size: 12px;
  p { margin: 2px 0 0; font-size: 11px; }
  &.warn { background: rgba(180, 83, 9, 0.24); border: 1px solid #f59e0b; color: #fef3c7; }
  &.err { background: rgba(127, 29, 29, 0.35); border: 1px solid #ef4444; color: #fecaca; }
}
.vw-sso-link {
  padding: 6px 12px; border-radius: 6px; background: #0284c7; color: #fff; text-decoration: none; font-weight: 600;
}

.vw-content { flex: 1; min-height: 0; }
.vw-loading { padding: 28px; text-align: center; color: #7dd3fc; }

.vw-sdk-panel { display: flex; flex-direction: column; gap: 12px; }
.sdk-card {
  padding: 14px; background: rgba(7, 22, 46, 0.94);
  border: 1px solid rgba(56, 189, 248, 0.35); border-radius: 8px;
  h3 { margin: 0 0 8px; font-size: 14px; color: #00e5ff; }
  .sdk-note { margin: 0 0 10px; font-size: 12px; color: #bae6fd; line-height: 1.5; }
}
.calc-inputs {
  display: flex; gap: 16px; margin-bottom: 10px; font-size: 12px; flex-wrap: wrap;
  input {
    width: 72px; padding: 3px 6px; border-radius: 4px;
    background: #041022; border: 1px solid #38bdf8; color: #fff;
  }
}
.calc-table {
  width: 100%; border-collapse: collapse; font-size: 12px;
  th, td { padding: 7px 9px; border: 1px solid rgba(56, 189, 248, 0.25); text-align: left; }
  th { background: rgba(6, 90, 130, 0.35); color: #7dd3fc; }
  tr.rec td { background: rgba(16, 185, 129, 0.12); }
  tr.warn td { background: rgba(185, 28, 28, 0.14); color: #fecaca; }
}
.sdk-list { margin: 0 0 10px; padding-left: 20px; font-size: 12px; line-height: 1.7; code { color: #38bdf8; } }
.sdk-code {
  margin: 0; padding: 10px; border-radius: 6px; overflow-x: auto;
  background: #020b18; border: 1px solid rgba(56, 189, 248, 0.35); color: #6ee7b7; font-size: 12px;
}
</style>
