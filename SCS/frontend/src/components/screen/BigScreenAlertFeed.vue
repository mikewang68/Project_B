<script setup lang="ts">
import { screenStatus } from '@/adapters/mobileAlert'
import type { MobileIncident } from '@/types/incident'

defineProps<{ incidents: MobileIncident[] }>()
defineEmits<{ locate: [incident: MobileIncident] }>()

function riskSummary(i: MobileIncident): string {
  // 联动失败（如设备侧回执超时）优先提示，三端可见
  if (i.linkage?.plc === 'failed' || i.linkage?.shutdown === 'failed') {
    return '联动异常 · 设备侧回执超时，需现场确认'
  }
  if (i.evidence.kind === 'collision') return `距离：${i.evidence.distance}m · 相对速度 ${i.evidence.relSpeed}m/s`
  if (i.evidence.kind === 'ai') return `AI 置信度 ${i.evidence.confidence}% · ${i.evidence.camera}`
  if (i.evidence.kind === 'personnel') return `${i.target.split('（')[0]} · 手环${i.evidence.bandState?.replace('在线 · ', '') || '状态未知'}`
  return i.evidence.description
}

const statusTone: Record<string, string> = {
  待确认: 'wait', 已确认: 'wait', 待派单: 'wait', 待接单: 'wait', 已接单: 'doing', 已到场: 'doing', 处理中: 'doing', 待复核: 'review', 已关闭: 'closed',
}
</script>

<template>
  <section class="bs-panel bs-feed">
    <div class="bs-panel__head">
      <div><span>REALTIME EVENTS</span><h2>实时安全事件</h2></div>
      <span class="bs-feed__live"><i></i>LIVE</span>
    </div>
    <div class="bs-feed__list">
      <TransitionGroup name="bs-feed-item">
        <article
          v-for="incident in incidents"
          :key="incident.id"
          class="bs-feed-item"
          :data-risk="incident.risk"
        >
          <div class="bs-feed-item__risk">{{ incident.risk }}</div>
          <div class="bs-feed-item__body">
            <b><button type="button" class="bs-locate" :aria-label="`查看位置，${incident.title}，${incident.time}`"
              @click="$emit('locate', incident)">{{ incident.title }}</button></b>
            <p>{{ riskSummary(incident) }}</p>
            <footer>
              <span>{{ incident.area }}</span>
              <span :data-state="statusTone[screenStatus(incident)]">{{ screenStatus(incident) }}</span>
              <time>{{ incident.time }}</time>
            </footer>
          </div>
        </article>
      </TransitionGroup>
    </div>
  </section>
</template>

<style scoped>
.bs-feed-item { position: relative; }
.bs-locate { border: 0; padding: 0; color: inherit; font: inherit; text-align: left; background: none; cursor: pointer; }
.bs-locate::after { content: ''; position: absolute; inset: 0; border-radius: 10px; }
.bs-locate:hover::after, .bs-locate:focus-visible::after { outline: 2px solid #79bbff; outline-offset: -2px; }
</style>
