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
  progress?: number
}>(), {
  suffix: '',
  tone: 'blue',
  variant: 'default',
  progress: 0,
})

const clampedProgress = computed(() => Math.max(8, Math.min(100, props.progress || (props.variant === 'default' ? 62 : 18))))
</script>

<template>
  <article class="safety-stat-card" :data-tone="tone" :data-variant="variant">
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
    </div>
  </article>
</template>
