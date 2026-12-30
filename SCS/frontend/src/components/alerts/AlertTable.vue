<script setup lang="ts">
import { View } from '@element-plus/icons-vue'
import { ElTable, ElTableColumn } from 'element-plus/es/components/table/index'
import 'element-plus/es/components/table/style/css'
import RiskBadge from '@/components/shared/RiskBadge.vue'
import AlertStatusBadge from './AlertStatusBadge.vue'
import AlertSourceTag from './AlertSourceTag.vue'
import SLAIndicator from './SLAIndicator.vue'
import type { AlertEvent } from '@/types/alert'
import { formatEventMinute } from '@/utils/eventTime'

defineProps<{ alerts: AlertEvent[]; loading?: boolean }>()
const emit = defineEmits<{ open: [alert: AlertEvent] }>()

function rowClass({ row }: { row: AlertEvent }): string {
  return row.risk === '紧急' ? 'alert-row-urgent' : ''
}
</script>

<template>
  <div class="dashboard-card alert-table-card">
    <el-table v-loading="loading" :data="alerts" :row-class-name="rowClass" @row-click="(row: AlertEvent) => emit('open', row)">
      <el-table-column prop="id" label="事件编号" min-width="130">
        <template #default="{ row }"><span class="alert-table-id">{{ row.id }}</span></template>
      </el-table-column>
      <el-table-column label="风险" min-width="82">
        <template #default="{ row }"><RiskBadge :risk="row.risk" /></template>
      </el-table-column>
      <el-table-column prop="title" label="事件类型" min-width="120" show-overflow-tooltip />
      <el-table-column label="发生时间" min-width="100">
        <template #default="{ row }"><time :datetime="row.occurredAt">{{ formatEventMinute(row.occurredAt, row.time) }}</time></template>
      </el-table-column>
      <el-table-column label="当前状态" min-width="90">
        <template #default="{ row }"><AlertStatusBadge :status="row.status" /></template>
      </el-table-column>
      <el-table-column label="处置时限" min-width="132">
        <template #default="{ row }"><SLAIndicator :closed="row.status === '已关闭'" :remaining-sec="row.slaRemainingSec" :deadline="row.slaDeadline" /></template>
      </el-table-column>
      <el-table-column prop="assignee" label="责任人" min-width="104" show-overflow-tooltip />
      <el-table-column prop="area" label="区域" min-width="78" show-overflow-tooltip />
      <el-table-column prop="target" label="对象" min-width="80" show-overflow-tooltip />
      <el-table-column label="来源" min-width="106">
        <template #default="{ row }"><AlertSourceTag :source="row.source" /></template>
      </el-table-column>
      <el-table-column label="操作" width="94" fixed="right">
        <template #default="{ row }">
          <button type="button" class="alert-row-view" @click.stop="emit('open', row as AlertEvent)">
            <el-icon><View /></el-icon>详情
          </button>
        </template>
      </el-table-column>
      <template #empty>
        <div class="alert-table-empty">当前筛选条件下暂无告警</div>
      </template>
    </el-table>
  </div>
</template>
