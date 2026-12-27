<script setup lang="ts">
import { computed, shallowRef } from 'vue'
import { sanitizeStreamUrl } from '@/utils/mediaUrl'

/** 公共视频函数入参对齐的片段描述（字段与后端 VideoSegment / review-pack 增强字段一致）。 */
export interface VideoSegmentCard {
  systemCode?: string
  cameraCode?: string
  cameraId?: string
  cameraName?: string
  zoneCode?: string
  deviceCode?: string
  startTime?: string | null
  endTime?: string | null
  from?: string | null
  to?: string | null
  streamUrl?: string | null
  playbackAvailable?: boolean
  sourceStatus?: string
  fallbackHint?: string | null
  attributionFallback?: boolean
  clipId?: string
  status?: string
  reason?: string
}

const props = defineProps<{ segments: VideoSegmentCard[]; emptyText?: string }>()

const selected = shallowRef<VideoSegmentCard | undefined>()

const cards = computed<VideoSegmentCard[]>(() => props.segments ?? [])

function code(card: VideoSegmentCard): string {
  return card.cameraCode || card.cameraId || '未编号'
}

function name(card: VideoSegmentCard): string {
  return card.cameraName || code(card)
}

function timeRange(card: VideoSegmentCard): string {
  const start = card.startTime ?? card.from ?? ''
  const end = card.endTime ?? card.to ?? ''
  if (!start && !end) return '时段未指定'
  return `${formatTime(start)} ~ ${formatTime(end)}`.trim()
}

function safeStreamUrl(card: VideoSegmentCard): string | undefined {
  return sanitizeStreamUrl(card.streamUrl)
}

function playable(card: VideoSegmentCard): boolean {
  return card.playbackAvailable === true && Boolean(safeStreamUrl(card))
}

function stateText(card: VideoSegmentCard): string {
  if (playable(card)) return '可回放'
  if (card.sourceStatus === 'SIMULATED_PLACEHOLDER') return '模拟占位片段'
  return '暂未接入真实视频流（现场摄像头未部署）· 已定位点位与时段'
}

function formatTime(iso: string | null | undefined): string {
  if (!iso) return ''
  try { return new Date(iso).toLocaleString('zh-CN', { hour12: false }) } catch { return iso }
}

function openDetail(card: VideoSegmentCard): void {
  selected.value = card
}

function closeDetail(): void {
  selected.value = undefined
}
</script>

<template>
  <div class="video-grid">
    <p v-if="cards.length === 0" class="video-grid__empty">{{ emptyText ?? '暂无关联监控片段' }}</p>

    <div v-else class="video-grid__cells">
      <article
        v-for="(card, index) in cards" :key="`${code(card)}-${index}`"
        class="video-card" :class="{ 'is-playable': playable(card) }"
        tabindex="0"
        :aria-label="`${name(card)}（${code(card)}），双击查看点位详情`"
        @dblclick="openDetail(card)"
        @keydown.enter="openDetail(card)"
      >
        <div class="video-card__head">
          <strong class="video-card__name">{{ name(card) }}</strong>
          <code class="video-card__code">{{ code(card) }}</code>
        </div>

        <div v-if="playable(card)" class="video-card__player">
          <video :src="safeStreamUrl(card)" controls preload="none" />
        </div>
        <div v-else class="video-card__placeholder">
          <span class="video-card__badge">无实时视频</span>
          <p class="video-card__state">{{ stateText(card) }}</p>
          <span class="video-card__period">{{ timeRange(card) }}</span>
        </div>

        <dl class="video-card__meta">
          <div><dt>系统码</dt><dd>{{ card.systemCode || 'SCS' }}</dd></div>
          <div><dt>时段</dt><dd>{{ timeRange(card) }}</dd></div>
          <div v-if="card.zoneCode"><dt>区域</dt><dd>{{ card.zoneCode }}</dd></div>
          <div v-if="card.attributionFallback"><dt>归属</dt><dd>默认 CAD 锚点兜底（未标归属）</dd></div>
        </dl>

        <p class="video-card__hint">双击查看点位详情</p>
      </article>
    </div>

    <!-- 点位详情：与现有弹窗风格一致（白底、圆角、细边框、克制阴影） -->
    <div v-if="selected" class="video-detail" role="dialog" aria-label="点位详情">
      <header class="video-detail__head">
        <strong>点位详情 · {{ name(selected) }}</strong>
        <button type="button" class="video-detail__close" @click="closeDetail">关闭</button>
      </header>
      <dl class="video-detail__list">
        <div><dt>摄像头编号</dt><dd class="video-detail__mono">{{ code(selected) }}</dd></div>
        <div><dt>系统码</dt><dd>{{ selected.systemCode || 'SCS' }}</dd></div>
        <div><dt>区域</dt><dd>{{ selected.zoneCode || '—' }}</dd></div>
        <div><dt>设备</dt><dd class="video-detail__mono">{{ selected.deviceCode || '—' }}</dd></div>
        <div><dt>时段</dt><dd>{{ timeRange(selected) }}</dd></div>
        <div><dt>流地址</dt><dd class="video-detail__mono">{{ selected.streamUrl || '未配置' }}</dd></div>
        <div><dt>可回放</dt><dd>{{ playable(selected) ? '是' : '否' }}</dd></div>
        <div><dt>来源状态</dt><dd>{{ selected.sourceStatus || '—' }}</dd></div>
        <div v-if="selected.attributionFallback"><dt>归属</dt><dd>默认 CAD 锚点兜底（未标归属）</dd></div>
      </dl>
      <p v-if="!playable(selected)" class="video-detail__fallback">
        {{ selected.fallbackHint || stateText(selected) }}
      </p>
    </div>
  </div>
</template>

<style scoped>
.video-grid { display: flex; flex-direction: column; gap: 10px; min-width: 0; }
.video-grid__empty { margin: 0; color: var(--color-text-tertiary); font-size: 12.5px; }

/* ---- 网格：统一列宽与卡片高度对齐 ---- */
.video-grid__cells { display: grid; grid-template-columns: repeat(auto-fill, minmax(232px, 1fr)); gap: 12px; align-items: stretch; }
.video-card { border: 1px solid var(--color-border); border-radius: var(--radius-card); padding: 10px 12px; background: #fff; cursor: pointer; display: flex; flex-direction: column; gap: 8px; min-width: 0; transition: border-color var(--app-transition), box-shadow var(--app-transition); }
.video-card:hover { border-color: var(--app-clickable-hover-border); box-shadow: var(--shadow-card); }
.video-card:focus-visible { outline: none; border-color: var(--color-primary); box-shadow: var(--app-focus-shadow); }

.video-card__head { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; min-width: 0; }
.video-card__name { font-size: 13px; overflow-wrap: anywhere; }
.video-card__code { flex: none; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; color: var(--color-text-tertiary); }

.video-card__player video { width: 100%; border-radius: var(--radius-button); background: #000; }

/* ---- 无流占位卡 ---- */
.video-card__placeholder { border: 1px dashed var(--color-border); border-radius: var(--radius-button); padding: 12px; background: var(--app-surface-secondary); display: flex; flex-direction: column; gap: 6px; }
.video-card__badge { align-self: flex-start; font-size: 11.5px; padding: 2px 8px; border-radius: 999px; background: var(--app-color-warning-light); color: var(--app-color-warning); white-space: nowrap; }
.video-card__state { margin: 0; font-size: 12.5px; color: var(--color-text-secondary); line-height: 1.5; overflow-wrap: anywhere; }
.video-card__period { font-size: 12px; color: var(--color-text-tertiary); font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }

.video-card__meta { margin: 0; display: grid; gap: 4px; font-size: 12px; color: var(--color-text-secondary); }
.video-card__meta > div { display: flex; gap: 6px; min-width: 0; }
.video-card__meta dt { flex: none; min-width: 48px; color: var(--color-text-tertiary); }
.video-card__meta dd { margin: 0; overflow-wrap: anywhere; }
.video-card__hint { margin: auto 0 0; font-size: 11.5px; color: var(--color-text-tertiary); }

/* ---- 点位详情 ---- */
.video-detail { border: 1px solid var(--color-border); border-radius: var(--radius-card); padding: 12px 14px; background: #fff; box-shadow: var(--shadow-card); }
.video-detail__head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 8px; }
.video-detail__close { flex: none; height: 28px; padding: 0 10px; border-radius: var(--radius-button); border: 1px solid var(--color-border); background: #fff; cursor: pointer; font-size: 12.5px; white-space: nowrap; transition: border-color var(--app-transition), color var(--app-transition); }
.video-detail__close:hover { border-color: var(--app-clickable-hover-border); color: var(--color-primary); }
.video-detail__list { margin: 0; display: grid; gap: 4px; font-size: 12.5px; }
.video-detail__list > div { display: flex; gap: 8px; min-width: 0; }
.video-detail__list dt { flex: none; min-width: 72px; color: var(--color-text-tertiary); }
.video-detail__list dd { margin: 0; overflow-wrap: anywhere; }
.video-detail__mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-variant-numeric: tabular-nums; }
.video-detail__fallback { margin: 8px 0 0; font-size: 12.5px; color: var(--app-color-warning); overflow-wrap: anywhere; }

@media (max-width: 640px) {
  .video-grid__cells { grid-template-columns: 1fr; }
}
</style>
