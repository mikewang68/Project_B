<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '../api/http'
import { confirmWeighing, loadOrderWeighing, type OrderWeighing, type WeighingModule } from '../api/weighing'

const props = defineProps<{
  module: WeighingModule
  orderId: number
  canConfirm: boolean
  lines: { id: number; goodCode: string; goodName: string; lineNo: number }[]
}>()
const emit = defineEmits<{ posted: [] }>()
const detail = ref<OrderWeighing>()
const busy = ref(false)
const error = ref('')
const form = reactive({
  sourceCode: '', ticketNo: '', vehicleRef: '', measuredAt: '',
  grossKg: undefined as number | undefined, tareKg: undefined as number | undefined,
  lineId: props.lines.length === 1 ? props.lines[0]?.id : undefined, locationCode: '',
})
const net = computed(() => ((form.grossKg ?? 0) - (form.tareKg ?? 0)) / 1000)
const action = computed(() => props.module === 'stockin' ? '确认计量收货' : '确认计量发运')
const canSubmit = computed(() => !!(form.sourceCode && form.ticketNo.trim() && form.vehicleRef.trim()
  && form.measuredAt && form.lineId && form.locationCode.trim() && form.tareKg && net.value > 0))

async function load() {
  error.value = ''
  try {
    detail.value = await loadOrderWeighing(props.module, props.orderId)
    if (!form.sourceCode && detail.value.authorizedSources.length === 1) {
      form.sourceCode = detail.value.authorizedSources[0] ?? ''
    }
  } catch (reason) {
    error.value = reason instanceof ApiError ? reason.message : '磅单加载失败'
  }
}

async function submit() {
  if (!props.canConfirm || !canSubmit.value || busy.value || !form.lineId
      || form.grossKg === undefined || form.tareKg === undefined) return
  const measuredAt = new Date(form.measuredAt)
  if (Number.isNaN(measuredAt.getTime())) {
    error.value = '请输入有效的称重时间'
    return
  }
  const input = {
    ...form, lineId: form.lineId, grossKg: form.grossKg, tareKg: form.tareKg,
    measuredAt: measuredAt.toISOString(),
  }
  busy.value = true
  error.value = ''
  try {
    await ElMessageBox.confirm(
      `请核对原始磅单 ${input.ticketNo}。确认后按净重 ${net.value.toFixed(3)} 吨更新库存。`,
      action.value, { type: 'warning', confirmButtonText: '确认过账' },
    )
    const result = await confirmWeighing(props.module, props.orderId, input)
    ElMessage.success(`已过账 ${result.operationCode}`)
    form.ticketNo = ''
    form.vehicleRef = ''
    form.grossKg = undefined
    form.tareKg = undefined
    await load()
    emit('posted')
  } catch (reason) {
    if (reason !== 'cancel' && reason !== 'close') {
      error.value = reason instanceof ApiError ? reason.message : '过账失败，请核对磅单后重试'
    }
  } finally {
    busy.value = false
  }
}

onMounted(load)
</script>

<template>
  <section aria-label="散料计量">
    <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
    <p v-if="detail && !detail.authorizedSources.length">当前尚未配置可过账的计量来源。</p>
    <el-form v-if="detail?.authorizedSources.length && canConfirm" label-position="top" @submit.prevent="submit">
      <div class="form-grid">
        <el-form-item label="计量来源">
          <el-select v-model="form.sourceCode">
            <el-option v-for="source in detail.authorizedSources" :key="source" :label="source" :value="source" />
          </el-select>
        </el-form-item>
        <el-form-item label="原始磅单号"><el-input v-model="form.ticketNo" maxlength="80" /></el-form-item>
        <el-form-item label="车号或车次"><el-input v-model="form.vehicleRef" maxlength="64" /></el-form-item>
        <el-form-item label="称重时间（本机时区）">
          <el-date-picker v-model="form.measuredAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" />
        </el-form-item>
        <el-form-item label="毛重（千克）"><el-input-number v-model="form.grossKg" :min="1" :max="999999999" :precision="0" /></el-form-item>
        <el-form-item label="皮重（千克）"><el-input-number v-model="form.tareKg" :min="1" :max="999999999" :precision="0" /></el-form-item>
        <el-form-item label="单据明细">
          <el-select v-model="form.lineId">
            <el-option v-for="line in lines" :key="line.id" :value="line.id"
              :label="`${line.lineNo} · ${line.goodCode} · ${line.goodName}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="筒仓对应库位编码"><el-input v-model="form.locationCode" maxlength="64" /></el-form-item>
      </div>
      <p v-if="net > 0 && form.tareKg">净重 {{ net.toFixed(3) }} 吨</p>
      <el-button native-type="submit" type="primary" :loading="busy" :disabled="!canSubmit">{{ action }}</el-button>
    </el-form>
    <el-table v-if="detail" :data="detail.postings" stripe empty-text="暂无已过账磅单">
      <el-table-column prop="ticketNo" label="磅单号" min-width="125" />
      <el-table-column prop="sourceCode" label="计量来源" min-width="115" />
      <el-table-column prop="vehicleRef" label="车号或车次" min-width="120" />
      <el-table-column prop="locationCode" label="库位" min-width="100" />
      <el-table-column prop="grossKg" label="毛重 kg" min-width="85" />
      <el-table-column prop="tareKg" label="皮重 kg" min-width="85" />
      <el-table-column prop="netTonnes" label="净重 t" min-width="85" />
      <el-table-column prop="operationCode" label="库存流水单号" min-width="135" />
    </el-table>
  </section>
</template>

<style scoped>
form { margin-block: 16px; }
.el-date-editor { width: 100%; }
</style>
