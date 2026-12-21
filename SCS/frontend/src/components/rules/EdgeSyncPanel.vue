<script setup lang="ts">
import { Loading, Check, Warning } from '@element-plus/icons-vue'
import type { EdgeNodeState, EdgeSyncState } from '@/types/rule'

defineProps<{ nodes: EdgeNodeState[]; platformVersion: string }>()

const labels: Record<EdgeSyncState, string> = {
  synced: '已同步',
  syncing: '同步中',
  mismatch: '版本不一致',
  failed: '下发失败',
  unconfirmed: '未确认',
}
</script>

<template>
  <section class="edge-sync">
    <div class="edge-sync__head">
      <h4>边缘同步状态</h4>
      <span class="edge-sync__platform">平台版本 <b>{{ platformVersion }}</b></span>
    </div>
    <ul class="edge-sync__list">
      <li v-for="n in nodes" :key="n.node" :data-state="n.state">
        <RouterLink class="edge-sync__node" :to="{ path: '/operations', query: { node: n.node } }"
          :title="`在运维监控查看 ${n.node}`">{{ n.node }} ↗</RouterLink>
        <span class="edge-sync__version">{{ n.version }}</span>
        <span class="edge-sync__state">
          <el-icon v-if="n.state === 'synced'"><Check /></el-icon>
          <el-icon v-else-if="n.state === 'syncing'" class="spin"><Loading /></el-icon>
          <el-icon v-else><Warning /></el-icon>
          {{ labels[n.state] }}
        </span>
      </li>
    </ul>
  </section>
</template>
