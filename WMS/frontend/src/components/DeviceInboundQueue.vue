<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/http'
import { confirmDeviceScan, listDeviceInbound, type DeviceInboundItem, type DeviceInboundPage } from '@/api/stockin'
import { useLiveRead } from '@/composables/useLiveRead'

const props = defineProps<{ canConfirm: boolean; locations: { code: string; name: string }[] }>()
const emit = defineEmits<{ posted: []; 'open-order': [id: number] }>()
const statusText = {
  WAITING_MATCH: '待匹配', WAITING_CONFIRMATION: '待确认', RECEIVED: '已收货', REVIEW: '待核对',
}
const statusColor = { WAITING_MATCH: 'warning', WAITING_CONFIRMATION: 'primary', RECEIVED: 'success', REVIEW: 'info' } as const
const result = ref<DeviceInboundPage>()
const page = ref(1)
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const confirmError = ref('')
const selected = ref<DeviceInboundItem>()
const lineId = ref<number>()
const locationCode = ref('')
const candidate = computed(() => selected.value?.candidates.find(line => line.lineId === lineId.value))
const controller = new AbortController()
const dateTime = new Intl.DateTimeFormat('zh-CN', { year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false })

async function load(next = page.value) {
  if (loading.value || controller.signal.aborted) return
  loading.value = true
  try {
    result.value = await listDeviceInbound(next, controller.signal)
    page.value = next
    error.value = ''
  } catch (err) {
    if (controller.signal.aborted) return
    if (err instanceof ApiError && [401, 403].includes(err.status)) result.value = undefined
    error.value = err instanceof ApiError ? err.message : '待入库列表加载失败，请刷新'
  } finally {
    loading.value = false
  }
}

function chooseLine(id?: number) {
  lineId.value = id
  locationCode.value = candidate.value?.preferredLocationCode ?? ''
}

function openReceipt(item: DeviceInboundItem) {
  if (!props.canConfirm || item.status !== 'WAITING_CONFIRMATION') return
  selected.value = item
  confirmError.value = ''
  chooseLine(item.candidates.length === 1 ? item.candidates[0]?.lineId : undefined)
}

function closeReceipt() {
  if (saving.value) return
  selected.value = undefined
  confirmError.value = ''
  void load()
}

async function confirm() {
  const item = selected.value
  const line = candidate.value
  const location = locationCode.value.trim()
  if (!item || !line || !location || saving.value || !props.canConfirm) return
  saving.value = true
  confirmError.value = ''
  try {
    const receipt = await confirmDeviceScan(line.orderId, { eventId: item.eventId, lineId: line.lineId, locationCode: location })
    if (controller.signal.aborted) return
    ElMessage.success('收货流水 ' + receipt.operationCode)
    selected.value = undefined
    emit('posted')
    await load()
  } catch (err) {
    if (controller.signal.aborted) return
    confirmError.value = err instanceof ApiError ? err.message : '收货回执未取得，可用当前内容重试'
  } finally {
    saving.value = false
  }
}

onMounted(() => void load())
onUnmounted(() => controller.abort())
useLiveRead(load, () => page.value === 1 && !loading.value && !saving.value && !selected.value)
</script>

<template>
  <section class="panel device-inbound" aria-label="待入库">
    <div class="device-inbound__header">
      <div>
        <h2>手持终端扫码</h2>
        <p v-if="result?.deviceId">设备 {{ result.deviceId }}</p>
      </div>
      <el-button :loading="loading" :disabled="saving" @click="load()">刷新扫码</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <el-alert v-if="result && !result.deviceId" title="当前仓库和货主未绑定手持终端" type="info" :closable="false" show-icon />
    <el-table v-else v-loading="loading" :data="result?.items ?? []" row-key="eventId"
              :empty-text="error ? '列表未加载' : '暂无手持终端扫码事件'" stripe>
      <el-table-column label="扫码标签" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ row.label || '—' }}</template>
      </el-table-column>
      <el-table-column label="扫码时间" min-width="175">
        <template #default="{ row }">{{ dateTime.format(new Date(row.observedAt)) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="112">
        <template #default="{ row }: { row: DeviceInboundItem }">
          <el-tag :type="statusColor[row.status]">{{ statusText[row.status] }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="入库单与匹配结果" min-width="260">
        <template #default="{ row }: { row: DeviceInboundItem }">
          <span v-if="row.orderCode">{{ row.orderCode }} · {{ row.operationCode }}</span>
          <span v-else>{{ row.reason || row.candidates[0]?.goodName || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="132">
        <template #default="{ row }: { row: DeviceInboundItem }">
          <el-button v-if="row.status === 'WAITING_CONFIRMATION'" :disabled="!canConfirm || loading || saving"
                     link type="primary" @click="openReceipt(row)">选择入库单</el-button>
          <el-button v-else-if="row.orderId" link type="primary" @click="emit('open-order', row.orderId)">查看入库单</el-button>
        </template>
      </el-table-column>
    </el-table>
    <div v-if="page > 1 || result?.hasMore" class="device-inbound__pages">
      <el-button :disabled="page <= 1 || loading" @click="load(page - 1)">上一页</el-button>
      <span>第 {{ page }} 页</span>
      <el-button :disabled="!result?.hasMore || loading" @click="load(page + 1)">下一页</el-button>
    </div>
  </section>

  <el-dialog :model-value="!!selected" title="确认手持终端收货" width="min(620px, 94vw)"
             :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving"
             @update:model-value="(open: boolean) => { if (!open) closeReceipt() }">
    <template v-if="selected">
      <p>扫码标签 {{ selected.label }}</p>
      <el-alert v-if="confirmError" :title="confirmError" type="error" :closable="false" show-icon />
      <el-form label-position="top" :disabled="saving">
        <el-form-item label="待收货入库单及明细">
          <el-select aria-label="待收货入库单及明细" :model-value="lineId" filterable placeholder="选择待收货明细" @change="chooseLine">
            <el-option v-for="line in selected.candidates" :key="line.lineId" :value="line.lineId"
                       :label="`${line.orderCode} / 第 ${line.lineNo} 行 · ${line.goodName} · ${line.batchCode} · 待收 ${line.remainingQty} ${line.unit}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="收货库位">
          <el-select v-if="locations.length" v-model="locationCode" aria-label="收货库位" filterable placeholder="选择收货库位">
            <el-option v-for="location in locations" :key="location.code" :value="location.code"
                       :label="location.code + ' · ' + location.name" />
          </el-select>
          <el-input v-else v-model="locationCode" aria-label="收货库位" maxlength="64" placeholder="输入库位编码" />
        </el-form-item>
      </el-form>
    </template>
    <template #footer>
      <el-button :disabled="saving" @click="closeReceipt">取消</el-button>
      <el-button type="primary" :loading="saving" :disabled="!canConfirm || !candidate || !locationCode.trim()" @click="confirm">
        {{ selected?.scale ? '确认收货 ' + selected.scale.netTonnes + ' 吨' : '确认收货 1 捆' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.device-inbound__header, .device-inbound__pages { display: flex; align-items: center; gap: 12px; }
.device-inbound__header { justify-content: space-between; margin-bottom: 12px; }
.device-inbound__header h2 { margin: 0; }
.device-inbound__header p { margin: 4px 0 0; color: var(--el-text-color-secondary); }
.device-inbound__pages { justify-content: flex-end; margin-top: 12px; }
.el-form { margin-top: 14px; }
.el-select { width: 100%; }
</style>
