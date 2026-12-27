<script setup lang="ts">
import { ElDialog } from 'element-plus/es'
import { PhoneFilled, WarningFilled } from '@element-plus/icons-vue'

defineProps<{ modelValue: boolean }>()
defineEmits<{ 'update:modelValue': [value: boolean]; confirm: [] }>()
</script>

<template>
  <ElDialog :model-value="modelValue" width="470px" class="collision-confirm-dialog" :show-close="false" @update:model-value="$emit('update:modelValue', $event)">
    <div class="collision-dialog-icon danger"><el-icon><WarningFilled /></el-icon></div>
    <h2>登记现场停机人工复核</h2>
    <p>设备安全状态只读回读已超时。请仅在现场人员确认设备已安全停机后完成复核登记（平台仅作业务留痕，不下发任何停机或控制指令）。</p>
    <div class="dialog-check-summary"><span><i class="success"></i>防护通知：已推送设备控制层</span><span><i class="danger"></i>状态回读：超时</span><span><i class="warning"></i>设备状态：待现场复核</span></div>
    <template #footer><button type="button" @click="$emit('update:modelValue', false)">取消</button><button v-permission="'safety:module:collision:execute'" type="button" class="danger" @click="$emit('confirm')"><el-icon><PhoneFilled /></el-icon>确认现场已停机（仅业务留痕）</button></template>
  </ElDialog>
</template>
