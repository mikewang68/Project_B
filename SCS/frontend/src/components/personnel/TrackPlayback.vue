<script setup lang="ts">
import { computed, useId, useTemplateRef, watch } from 'vue'
import { Close, VideoPause, VideoPlay } from '@element-plus/icons-vue'
import type { TrackReview } from './trackReview'

const props = defineProps<{ playing: boolean; index: number; speed: number; review: TrackReview }>()
const emit = defineEmits<{
  play: []
  pause: []
  seek: [index: number]
  jump: [index: number]
  speed: [speed: number]
  exit: []
}>()
const rangeId = useId()
const list = useTemplateRef<HTMLOListElement>('list')
const last = computed(() => props.review.frames.length - 1)
const frame = computed(() => props.review.frames[props.index])
const control = computed(() => props.playing ? '暂停回放' : props.index === last.value && last.value > 0 ? '重新播放' : '播放轨迹')
const events = computed(() => props.review.events.map(event => ({ ...event, ...props.review.frames[event.frame]! })))
const hasGap = computed(() => props.review.frames.some(item => item.point.breakBefore))
const empty = computed(() => {
  if (last.value < 1) return '仅有一个采样点，无法判断进出。'
  if (!props.review.fenceCount) return '暂无可用的已生效围栏，无法判断进出。'
  return '本段轨迹未检测到进出。'
})
// 只滚动事件列表，避免自动播放带动页面或抢走键盘焦点。
watch(() => props.index, () => {
  const panel = list.value
  const row = panel?.querySelector<HTMLElement>('[aria-current="step"]')
  if (!panel || !row) return
  const bottom = row.offsetTop + row.offsetHeight
  if (row.offsetTop < panel.scrollTop || bottom > panel.scrollTop + panel.clientHeight) panel.scrollTop = row.offsetTop
}, { flush: 'post' })
</script>

<template>
  <section class="track-playback review">
    <button type="button" class="track-playback__main" :disabled="last < 1" :aria-label="control" :title="control" @click="playing ? emit('pause') : emit('play')">
      <el-icon aria-hidden="true"><VideoPause v-if="playing" /><VideoPlay v-else /></el-icon>
    </button>
    <div class="track-playback__timeline">
      <label :for="rangeId">历史轨迹 · {{ frame?.label }} · {{ frame?.time }}</label>
      <input :id="rangeId" type="range" min="0" :max="last" :value="index" :disabled="last < 1"
        :aria-valuetext="`${frame?.label}，${frame?.time}`" @input="emit('seek', Number(($event.target as HTMLInputElement).value))" />
    </div>
    <button v-for="rate in [1, 2]" :key="rate" type="button" :disabled="last < 1" :class="{ active: speed === rate }"
      :aria-pressed="speed === rate" @click="emit('speed', rate)">{{ rate }}x</button>
    <button type="button" class="track-playback__exit" @click="emit('exit')"><el-icon aria-hidden="true"><Close /></el-icon>退出回放</button>
    <div class="review-summary">
      <h3>围栏进出{{ review.fenceCount && last > 0 ? ` · ${events.length} 次` : '' }}</h3>
      <span>按当前已生效围栏和采样点连线估算，非实时告警。按点播放，时间为北京采样时间。</span>
      <strong v-if="hasGap">已跳过无效定位，断点之间不推算进出。</strong>
    </div>
    <ol v-if="events.length" ref="list" class="review-events" aria-label="围栏进出事件">
      <li v-for="(event, order) in events" :key="`${event.fenceId}-${event.frame}-${order}`" class="review-event-row">
        <button type="button" class="review-event" :aria-current="event.frame === index ? 'step' : undefined"
          :aria-label="`跳到第${order + 1}次${event.action}${event.name}，${event.label}，${event.time}`" @click="emit('jump', event.frame)">
          <b>{{ event.action }}</b><span class="review-name">{{ event.name }}</span><span>{{ event.label }}</span><span>{{ event.time }}</span>
        </button>
        <RouterLink class="review-fence-link" :to="{ path: '/fences', query: { fence: event.fenceId } }"
          :title="`查看电子围栏 ${event.name} 详情`" :aria-label="`查看电子围栏 ${event.name} 详情`">详情 ↗</RouterLink>
      </li>
    </ol>
    <p v-else class="review-empty">{{ empty }}</p>
  </section>
</template>

<style scoped>
.track-playback.review {
  position: static; transform: none; width: 100%; flex: none; grid-template-columns: 38px minmax(0, 1fr) 36px 36px auto;
  gap: 5px 8px; border-radius: 0 0 16px 16px; box-shadow: none; color: var(--color-text-secondary);
  font-size: 12px; font-variant-numeric: tabular-nums;
}
.review button { min-inline-size: 28px; font-size: 12px; }
.review button:disabled { opacity: .6; cursor: default; }
.review :is(button, input):focus-visible { outline: 2px solid #155b91; outline-offset: -2px; }
.track-playback__timeline input { display: block; margin: 0; min-block-size: 24px; }
.review-summary, .review-empty, .review-events { grid-column: 1 / -1; margin: 0; }
.review-summary { display: flex; align-items: baseline; flex-wrap: wrap; gap: 3px 10px; }
.review-summary h3 { margin: 0; color: var(--color-text-primary); font-size: 13px; }
.review-events { position: relative; max-height: 76px; overflow-y: auto; padding-left: 32px; }
.review-event-row { display: flex; align-items: center; gap: 2px; }
.review-events .review-event {
  display: flex; align-items: center; gap: 4px 12px; flex-wrap: wrap; flex: 1; min-width: 0; margin: 2px 0;
  min-block-size: 33px; padding: 5px 9px; border-left: 3px solid transparent; text-align: left;
}
.review-fence-link { flex: none; padding: 4px 6px; border-radius: 6px; color: var(--color-primary); font-size: 11px; font-weight: 650; text-decoration: none; }
.review-fence-link:hover, .review-fence-link:focus-visible { background: var(--color-primary-soft); }
.review-fence-link:focus-visible { outline: 2px solid #155b91; outline-offset: -2px; }
.review-event:hover, .review-event[aria-current] { color: #155b91; background: var(--color-primary-soft); }
.review-event[aria-current] { border-left-color: currentColor; font-weight: 650; }
.review-name { flex: 1 1 110px; overflow-wrap: anywhere; }
@media (max-width: 620px) {
  .track-playback.review { grid-template-columns: 38px 38px 38px 1fr; }
  .track-playback__timeline { grid-column: 1 / -1; grid-row: 1; }
  .track-playback__exit { justify-self: end; }
}
</style>
