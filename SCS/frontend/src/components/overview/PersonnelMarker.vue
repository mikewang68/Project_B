<script setup lang="ts">
import { computed } from 'vue'
import { UserFilled } from '@element-plus/icons-vue'
import type { PersonnelPoint } from '@/types/overview'

const props = defineProps<{ person: PersonnelPoint; selected: boolean; source: string }>()
defineEmits<{ select: [person: PersonnelPoint] }>()

const lowBattery = computed(() => props.person.status !== '离线'
  && props.person.state !== 'offline'
  && (props.person.battery < 20 || props.person.braceletStatus === '低电量'))

const tooltipRisk = computed(() => {
  const base = props.person.zoneStatusLabel || props.person.risk
  return lowBattery.value ? `${base} · 低电量 ${props.person.battery}%` : base
})
</script>

<template>
  <button
    class="personnel-marker"
    :class="{ 'is-selected': selected }"
    :data-state="person.state"
    :data-low-battery="lowBattery || undefined"
    :style="{ left: `${person.x}%`, top: `${person.y}%` }"
    type="button"
    :aria-label="`查看${person.name}信息，${source}`"
    :data-live="source === '实时上报'"
    @click.stop="$emit('select', person)"
  >
    <span class="personnel-marker__core"><el-icon><UserFilled /></el-icon></span>
    <i :title="lowBattery ? `手环低电量 ${person.battery}%` : undefined"></i>
    <span class="marker-tooltip"><b>{{ person.name }} · {{ source }}</b><small>{{ person.area }} · {{ tooltipRisk }}</small></span>
  </button>
</template>

<style scoped>
.personnel-marker[data-live="false"] .personnel-marker__core { outline: 1px dashed #586372; outline-offset: 2px; }
.personnel-marker[data-live="false"] > i { background: white; border-color: #586372; }
</style>
