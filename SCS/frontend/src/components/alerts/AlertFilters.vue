<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { ArrowDown, ArrowUp, Search } from '@element-plus/icons-vue'
import { ALERT_RISKS, ALERT_SOURCES, ALERT_STATUSES, ALERT_STATUS_GROUPS, type AlertEvent } from '@/types/alert'

export interface AlertFilterState {
  keyword: string
  timeRange: string
  area: string
  eventType: string
  risk: string
  status: string
  assignee: string
  source: string
  deviceCode: string
  from: string
  to: string
}

const props = withDefaults(defineProps<{
  filters: AlertFilterState
  alerts: AlertEvent[]
  presetLabel?: string
}>(), {
  presetLabel: '',
})
const emit = defineEmits<{ reset: []; clearPreset: [] }>()

const advancedOpen = shallowRef(false)

const areaOptions = computed(() => Array.from(new Set(props.alerts.map((a) => a.area).filter(Boolean))))
const typeOptions = computed(() => Array.from(new Set(props.alerts.map((a) => a.eventType).filter(Boolean))))
const assigneeOptions = computed(() =>
  Array.from(new Set(props.alerts.map((a) => a.assignee).filter((x) => Boolean(x) && x !== '待分配'))),
)

const activeAdvancedCount = computed(() => {
  const f = props.filters
  let count = 0
  if (f.timeRange && f.timeRange !== '全部') count++
  if (f.eventType && f.eventType !== '全部') count++
  if (f.assignee && f.assignee !== '全部') count++
  if (f.source && f.source !== '全部') count++
  if (f.deviceCode.trim()) count++
  if (f.from) count++
  if (f.to) count++
  return count
})

watch(
  activeAdvancedCount,
  (next, prev) => {
    if (next > 0 && (prev === undefined || prev === 0)) {
      advancedOpen.value = true
    }
  },
  { immediate: true },
)
</script>

<template>
  <div class="dashboard-card alert-filter-bar">
    <div v-if="presetLabel" class="alert-filter-preset" data-testid="alert-preset-banner">
      <span>当前快捷筛选：<b>{{ presetLabel }}</b></span>
      <button type="button" @click="emit('clearPreset')">清除快捷筛选</button>
    </div>

    <div class="alert-filter-primary">
      <label class="alert-filter-search">
        <small>关键词</small>
        <span class="alert-filter-search__box">
          <el-icon><Search /></el-icon>
          <el-input v-model="filters.keyword" placeholder="搜索编号 / 标题 / 对象 / 规则编号" />
        </span>
      </label>
      <label><small>风险等级</small>
        <el-select v-model="filters.risk">
          <el-option label="全部" value="全部" />
          <el-option v-for="r in ALERT_RISKS" :key="r" :label="r" :value="r" />
        </el-select>
      </label>
      <label><small>处置状态</small>
        <el-select v-model="filters.status">
          <el-option label="全部" value="全部" />
          <el-option v-for="g in ALERT_STATUS_GROUPS" :key="g" :label="g" :value="g" />
          <el-option v-for="s in ALERT_STATUSES" :key="s" :label="s" :value="s" />
        </el-select>
      </label>
      <label><small>所属区域</small>
        <el-select v-model="filters.area">
          <el-option label="全部" value="全部" />
          <el-option v-for="a in areaOptions" :key="a" :label="a" :value="a" />
        </el-select>
      </label>
      <div class="alert-filter-actions">
        <button
          type="button"
          class="alert-filter-toggle"
          :class="{ 'is-open': advancedOpen, 'has-active': activeAdvancedCount > 0 }"
          :aria-expanded="advancedOpen"
          data-testid="toggle-advanced-filters"
          @click="advancedOpen = !advancedOpen"
        >
          <span>{{ activeAdvancedCount > 0 ? `更多筛选 (${activeAdvancedCount})` : '更多筛选' }}</span>
          <el-icon><ArrowUp v-if="advancedOpen" /><ArrowDown v-else /></el-icon>
        </button>
        <button type="button" class="alert-filter-reset" @click="emit('reset')">重置</button>
      </div>
    </div>

    <div v-if="advancedOpen" class="alert-filter-advanced" data-testid="advanced-filter-panel">
      <label><small>时间段</small>
        <el-select v-model="filters.timeRange">
          <el-option label="全部" value="全部" />
          <el-option label="近 2 小时" value="近2小时" />
          <el-option label="近 4 小时" value="近4小时" />
        </el-select>
      </label>
      <label><small>事件类型</small>
        <el-select v-model="filters.eventType">
          <el-option label="全部" value="全部" />
          <el-option v-for="t in typeOptions" :key="t" :label="t" :value="t" />
        </el-select>
      </label>
      <label><small>处置人</small>
        <el-select v-model="filters.assignee">
          <el-option label="全部" value="全部" />
          <el-option v-for="p in assigneeOptions" :key="p" :label="p" :value="p" />
        </el-select>
      </label>
      <label><small>告警来源</small>
        <el-select v-model="filters.source">
          <el-option label="全部" value="全部" />
          <el-option v-for="c in ALERT_SOURCES" :key="c" :label="c" :value="c" />
        </el-select>
      </label>
      <label><small>设备号</small>
        <el-input v-model="filters.deviceCode" aria-label="设备编号" placeholder="精确设备编号" />
      </label>
      <label class="alert-filter-datetime"><small>开始时间</small><input v-model="filters.from" type="datetime-local" /></label>
      <label class="alert-filter-datetime"><small>结束时间</small><input v-model="filters.to" type="datetime-local" /></label>
    </div>
  </div>
</template>
