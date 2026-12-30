<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Clock } from '@element-plus/icons-vue'
import { remainingSecByDeadline } from '@/adapters/alert'

const props = defineProps<{
  closed: boolean
  remainingSec?: number | undefined
  deadline?: string | null | undefined
}>()

// 以绝对 slaDeadline 为核心显示依据：本地每秒走秒，无需轮询后端
const now = ref(Date.now())
let timer: number | undefined
watch(
  () => props.closed ? undefined : props.deadline,
  (deadline) => {
    window.clearInterval(timer)
    timer = undefined
    if (deadline) {
      now.value = Date.now()
      timer = window.setInterval(() => (now.value = Date.now()), 1000)
    }
  },
  { immediate: true },
)
onBeforeUnmount(() => window.clearInterval(timer))

const effectiveSec = computed(() => {
  if (props.deadline) return remainingSecByDeadline(props.deadline, new Date(now.value))
  return props.remainingSec
})

function fmt(sec: number): string {
  const abs = Math.abs(sec)
  if (abs >= 86400) return `${Math.floor(abs / 86400)} 天`
  const hours = Math.floor(abs / 3600)
  const clock = [Math.floor((abs % 3600) / 60), abs % 60].map((n) => String(n).padStart(2, '0')).join(':')
  return hours ? `${hours}:${clock}` : clock
}

const tone = computed<'closed' | 'unset' | 'ok' | 'warn' | 'over'>(() => {
  if (props.closed) return 'closed'
  if (effectiveSec.value === undefined) return 'unset'
  if (effectiveSec.value < 0) return 'over'
  if (effectiveSec.value <= 300) return 'warn'
  return 'ok'
})
const text = computed(() => {
  if (props.closed) return '已办结'
  if (effectiveSec.value === undefined) return '未设时限'
  return effectiveSec.value < 0 ? `超时 ${fmt(effectiveSec.value)}` : `剩余 ${fmt(effectiveSec.value)}`
})
</script>

<template>
  <span class="sla-indicator" :data-tone="tone">
    <el-icon><Clock /></el-icon>{{ text }}
  </span>
</template>
