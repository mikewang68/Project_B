<script setup lang="ts">
import { computed } from 'vue'
import type { Component } from 'vue'

const props = withDefaults(defineProps<{
  label: string
  value: string | number
  suffix?: string
  note: string
  icon: Component
  tone?: 'blue' | 'green' | 'amber' | 'red'
  variant?: 'default' | 'progress' | 'signal' | 'risk'
  progress?: number | undefined
  clickable?: boolean
  actionHint?: string
  ariaLabel?: string
}>(), {
  suffix: '',
  tone: 'blue',
  variant: 'default',
  progress: 0,
  clickable: false,
  actionHint: '查看',
  ariaLabel: '',
})

const emit = defineEmits<{ select: [] }>()

const clampedProgress = computed(() => Math.max(8, Math.min(100, props.progress || (props.variant === 'default' ? 62 : 18))))
const computedAriaLabel = computed(() =>
  props.ariaLabel || `${props.label} ${props.value}${props.suffix}，${props.note}，点击${props.actionHint}`,
)

function onActivate(): void {
  if (!props.clickable) return
  emit('select')
}
</script>

<template>
  <article
    class="safety-stat-card"
    :class="{ 'is-clickable': clickable }"
    :data-tone="tone"
    :data-variant="variant"
    :role="clickable ? 'button' : undefined"
    :tabindex="clickable ? 0 : undefined"
    :aria-label="clickable ? computedAriaLabel : undefined"
    @click="onActivate"
    @keydown.enter.prevent="onActivate"
    @keydown.space.prevent="onActivate"
  >
    <div class="safety-stat-card__head">
      <span class="safety-stat-card__icon"><el-icon><component :is="icon" /></el-icon></span>
      <span class="safety-stat-card__note"><i></i>{{ note }}</span>
    </div>
    <small>{{ label }}</small>
    <div class="safety-stat-card__value"><strong>{{ value }}</strong><em>{{ suffix }}</em></div>
    <div class="safety-stat-card__foot">
      <div v-if="variant === 'signal'" class="stat-signal" aria-hidden="true"><i></i><i></i><i></i><i></i><i></i></div>
      <div v-else class="stat-progress" :data-tone="tone" aria-hidden="true">
        <i :style="{ width: `${variant === 'progress' ? progress : clampedProgress}%` }"></i>
      </div>
      <span v-if="clickable" class="safety-stat-card__action" aria-hidden="true">{{ actionHint }} ↗</span>
    </div>
  </article>
</template>
