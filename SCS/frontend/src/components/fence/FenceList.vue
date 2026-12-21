<script setup lang="ts">
import { Plus } from '@element-plus/icons-vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import type { FenceRecord } from '@/types/fence'

export type FenceFilterKey = 'all' | 'danger' | 'equipment' | 'warning' | 'tracks'

const filterOptions: Array<{ key: FenceFilterKey; label: string }> = [
  { key: 'all', label: '全部' },
  { key: 'danger', label: '危险区' },
  { key: 'equipment', label: '设备区' },
  { key: 'warning', label: '预警/临时' },
  { key: 'tracks', label: '铁路股道' },
]

defineProps<{
  fences: FenceRecord[]
  selectedId: string
  disabledCount: number
  showDisabled: boolean
  activeFilter?: FenceFilterKey
}>()
defineEmits<{ select: [fence: FenceRecord]; create: []; 'toggle-disabled': []; 'change-filter': [key: FenceFilterKey] }>()
</script>

<template>
  <aside class="fence-list-card dashboard-card">
    <header><div><span>GEOFENCE</span><h2>围栏列表</h2></div><button v-permission="{permission:'safety:fence:edit',menu:'SCS:fences',action:'ADD'}" type="button" @click="$emit('create')"><el-icon><Plus /></el-icon>新建围栏</button></header>
    <div class="fence-list-filters" role="tablist" aria-label="围栏分类筛选">
      <button
        v-for="opt in filterOptions"
        :key="opt.key"
        type="button"
        role="tab"
        :aria-selected="(activeFilter ?? 'all') === opt.key"
        :class="{ 'is-active': (activeFilter ?? 'all') === opt.key }"
        @click="$emit('change-filter', opt.key)"
      >{{ opt.label }}</button>
    </div>
    <div class="fence-list">
      <button v-for="fence in fences" :key="fence.id" type="button" class="fence-list-item" :class="{ 'is-selected': selectedId === fence.id }" @click="$emit('select', fence)">
        <span class="fence-list-item__icon" :data-tone="fence.tone"><i></i></span>
        <span><small>{{ fence.id }}</small><b>{{ fence.name }}</b><em>{{ fence.kind }} · {{ fence.area }}</em></span>
        <StatusBadge :status="fence.status" />
      </button>
      <div v-if="!fences.length" class="fence-list-empty">
        <p>{{ (activeFilter ?? 'all') === 'all' ? '暂无生效或待发布围栏' : '当前筛选下暂无围栏' }}</p>
        <small v-if="disabledCount">已停用的 {{ disabledCount }} 条围栏默认隐藏</small>
      </div>
    </div>
    <footer v-if="disabledCount" class="fence-list-footer">
      <button type="button" @click="$emit('toggle-disabled')">
        {{ showDisabled ? '隐藏已停用围栏' : `显示已停用围栏（${disabledCount}）` }}
      </button>
    </footer>
  </aside>
</template>
