<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/http'
import { confirmDeviceScan, listDeviceScans, type DeviceReceiptPreview } from '@/api/stockin'
import { useLiveRead } from '@/composables/useLiveRead'

const props = defineProps<{ orderId: number; canConfirm: boolean; locations: { code: string; name: string }[] }>()
const emit = defineEmits<{ posted: [] }>()
const scans = ref<DeviceReceiptPreview[]>([])
const selectedId = ref('')
const lineId = ref<number | null>(null)
const locationCode = ref('')
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const postingCode = ref('')
const selected = computed(() => scans.value.find(scan => scan.eventId === selectedId.value))

async function refresh() {
  if (loading.value || saving.value) return
  loading.value = true
  try {
    scans.value = await listDeviceScans(props.orderId)
    error.value = ''
  } catch (err) {
    scans.value = []
    error.value = err instanceof ApiError ? err.message : '扫码列表加载失败'
  } finally {
    loading.value = false
  }
}

function select(scan?: DeviceReceiptPreview) {
  selectedId.value = scan?.eventId ?? ''
  chooseLine(scan?.matches[0]?.id ?? null)
  postingCode.value = ''
}

function chooseLine(id: number | null) {
  lineId.value = id
  locationCode.value = selected.value?.matches.find(line => line.id === id)?.preferredLocationCode ?? ''
}

async function confirm() {
  const scan = selected.value
  if (!scan || scan.reviewReason || !props.canConfirm || saving.value || !locationCode.value.trim()
      || lineId.value === null || !scan.matches.some(line => line.id === lineId.value)) return
  saving.value = true
  try {
    const result = await confirmDeviceScan(props.orderId, {
      eventId: scan.eventId, lineId: lineId.value, locationCode: locationCode.value.trim(),
    })
    postingCode.value = result.operationCode
    ElMessage.success('收货流水 ' + result.operationCode)
    emit('posted')
  } catch (err) {
    ElMessage.error(err instanceof ApiError ? err.message : '扫码确认失败，请检查事件及库位')
  } finally {
    saving.value = false
    await refresh()
  }
}

onMounted(refresh)
useLiveRead(refresh, () => !loading.value && !saving.value)
</script>

<template>
  <div>
    <el-button :loading="loading" :disabled="saving" @click="refresh">刷新扫码事件</el-button>
    <el-alert v-if="error" class="device-receipt-status" type="info" :title="error" :closable="false" />
    <el-table v-else :data="scans" highlight-current-row empty-text="当前入库单没有匹配的近期扫码事件"
              @current-change="select">
      <el-table-column prop="label" label="扫码标签" min-width="150" />
      <el-table-column prop="eventId" label="事件编号" min-width="230" show-overflow-tooltip />
      <el-table-column label="状态" min-width="160">
        <template #default="{ row }">{{ row.posting?.operationCode || row.reviewReason || '待确认' }}</template>
      </el-table-column>
    </el-table>

    <template v-if="selected">
      <p v-if="selected.scale">
        毛重 {{ selected.scale.grossKg }} kg，皮重 {{ selected.scale.tareKg }} kg，
        净重 {{ selected.scale.netTonnes }} 吨
      </p>
      <p v-if="postingCode">收货流水 {{ postingCode }}</p>
      <el-form v-if="!selected.reviewReason && selected.matches.length" label-position="top">
        <el-form-item label="收货明细">
          <el-select :model-value="lineId" :disabled="saving" @change="chooseLine">
            <el-option v-for="line in selected.matches" :key="line.id" :value="line.id"
                       :label="line.goodName + ' · ' + line.batchCode + ' · 待收 ' + line.remainingQty" />
          </el-select>
        </el-form-item>
        <el-form-item label="库位">
          <el-select v-if="locations.length" v-model="locationCode" :disabled="saving" filterable>
            <el-option v-for="location in locations" :key="location.code" :value="location.code"
                       :label="location.code + ' · ' + location.name" />
          </el-select>
          <el-input v-else v-model="locationCode" :disabled="saving" maxlength="64" />
        </el-form-item>
        <el-button type="primary" :loading="saving" :disabled="!canConfirm || !locationCode.trim()"
                   @click="confirm">{{ selected.scale ? '确认按净重收货' : '确认收货 1 捆' }}</el-button>
      </el-form>
    </template>
  </div>
</template>

<style scoped>
.device-receipt-status { margin-top: 12px; }
</style>
