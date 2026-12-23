<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { confirmPsmsInbound, listPsmsInboundTasks, loadArrangementOptions, retryPsmsInboundDelivery,
  type ArrangementOptions, type PsmsInboundTask } from '@/api/psmsInbound'

const emit = defineEmits<{ openOrder: [id: number] }>()
const auth = useAuthStore()
const tasks = ref<PsmsInboundTask[]>([]), loading = ref(false), busy = ref(''), error = ref('')
const tenant = computed(() => auth.user?.tenant)
const scope = computed(() => JSON.stringify([auth.user?.id, auth.user?.authorizationVersion, auth.user?.menuOperations, tenant.value?.companyCode, tenant.value?.currentWarehouse.code, tenant.value?.currentOwner.code]))
const statuses: Record<string,string> = { WAITING_WAREHOUSE:'待确认仓库', WAREHOUSE_CONFIRMED:'已确认仓库', PARTIALLY_RECEIVED:'部分收货', FULLY_RECEIVED:'已收齐', EXCEPTION:'需处理' }
const deliveries: Record<string,string> = { NONE:'尚无回执', PENDING:'待回传', SENDING:'回传中', DELIVERED:'已回传', BLOCKED:'回传需处理' }
const arranging = ref<PsmsInboundTask>(), options = ref<ArrangementOptions>()
const optionLoading = ref(false), arrangementError = ref('')
const leaderId = ref<number>(), memberIds = ref<number[]>([]), note = ref('')
const locations = ref<Record<string, string>>(Object.create(null))
const ready = computed(() => !!leaderId.value && !!options.value &&
  arranging.value?.lines.every(line => !!locations.value[line.lineId]))
let optionRequest = 0
let generation = 0
async function load() {
  const version = ++generation
  loading.value = true
  try {
    const result = await listPsmsInboundTasks()
    if (version === generation) { tasks.value = result; error.value = '' }
  } catch (e) {
    if (version === generation) { error.value = e instanceof Error ? e.message : '调度到货任务加载失败'; tasks.value = [] }
  } finally { if (version === generation) loading.value = false }
}
function canConfirm(task: PsmsInboundTask) {
  return auth.canAction('WMS:stockin','ADD','stockin:write') && task.status === 'WAITING_WAREHOUSE' &&
    task.companyCode === tenant.value?.companyCode && task.ownerCode === tenant.value?.currentOwner.code
}
function closeArrangement() {
  optionRequest++
  arranging.value = undefined
  options.value = undefined
  optionLoading.value = false
}
async function openArrangement(task: PsmsInboundTask) {
  const current = tenant.value
  if (!current || busy.value || !canConfirm(task)) return
  const expectedScope = scope.value
  const request = ++optionRequest
  arranging.value = task; options.value = undefined; arrangementError.value = ''
  leaderId.value = undefined; memberIds.value = []; note.value = ''; locations.value = Object.create(null)
  optionLoading.value = true
  try {
    const result = await loadArrangementOptions(task.taskId)
    if (scope.value !== expectedScope || request !== optionRequest) return
    if (result.warehouseCode !== current.currentWarehouse.code || result.ownerCode !== current.currentOwner.code) {
      arrangementError.value = '当前仓库或货主已变化，请关闭窗口后重新打开'
      return
    }
    options.value = result
    const [firstLocation] = result.locationCodes
    if (firstLocation && result.locationCodes.length === 1) {
      for (const line of task.lines) locations.value[line.lineId] = firstLocation
    }
  } catch (e) {
    if (request === optionRequest) arrangementError.value = e instanceof Error ? e.message : '分配选项加载失败'
  } finally {
    if (request === optionRequest) optionLoading.value = false
  }
}
async function confirm() {
  const task = arranging.value, current = tenant.value
  if (!task || !current || !ready.value || !leaderId.value || busy.value || !canConfirm(task)) return
  const expectedScope = scope.value
  busy.value = task.taskId; arrangementError.value = ''
  try {
    const result = await confirmPsmsInbound(task.taskId, current.currentWarehouse.code, current.currentOwner.code, {
      leaderId: leaderId.value, memberIds: memberIds.value,
      locations: task.lines.map(line => ({ lineId: line.lineId, locationCode: locations.value[line.lineId] ?? '' })),
      note: note.value.trim(),
    })
    if (scope.value !== expectedScope) return
    closeArrangement()
    ElMessage.success(`已创建待收货单：${result.wmsOrderCode}`)
    await load()
    if (result.wmsOrderId) emit('openOrder', result.wmsOrderId)
  } catch (e) {
    if (scope.value === expectedScope) {
      arrangementError.value = e instanceof ApiError ? e.message : '未取得确认结果，请核对任务状态后重试'
      await load()
    }
  } finally { busy.value = '' }
}
async function retry(task: PsmsInboundTask) {
  if (!auth.canAction('WMS:stockin','EDIT','stockin:write') || busy.value) return
  busy.value = task.taskId
  try { await retryPsmsInboundDelivery(task.taskId); await load(); ElMessage.success('原回执已重新排队') }
  catch (e) { error.value = e instanceof Error ? e.message : '回执重试失败' }
  finally { busy.value = '' }
}
watch(() => [scope.value,auth.canAction('WMS:stockin','VIEW','stockin:read')], () => {
  closeArrangement()
  generation++; tasks.value = []
  if (auth.canAction('WMS:stockin','VIEW','stockin:read')) void load()
  else { loading.value=false; error.value='当前账号无权查询调度到货任务' }
}, { immediate: true })
defineExpose({ reload: load })
</script>

<template>
  <section class="panel psms-tasks" aria-label="调度到货任务">
    <div class="psms-heading"><div><h2>调度到货任务</h2><p>由生产调度派发，确认目的仓后使用下方入库单完成实际收货。</p></div><el-button :loading="loading" @click="load">刷新任务</el-button></div>
    <p class="scope-hint">当前仓库：{{ tenant?.currentWarehouse.name || '未选择' }}（{{ tenant?.currentWarehouse.code || '-' }}） · 货主：{{ tenant?.currentOwner.name || '未选择' }}。更换目的仓请先使用页面顶部的仓库切换。</p>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="task-error" />
    <el-table v-loading="loading" :data="tasks" row-key="taskId" stripe :empty-text="error ? '任务尚未加载，请重试' : '当前范围没有调度到货任务'">
      <el-table-column type="expand"><template #default="{ row }">
        <div class="line-detail"><p>计划：{{ row.planContext?.planBatchNo || row.planId }} · 工单：{{ row.workOrderId }} · 已生成回执序号：{{ row.lastSequence }}</p>
          <p v-if="row.planContext">车次：{{ row.planContext.trainNo }} · 股道：{{ row.planContext.trackNo }}</p>
          <template v-if="row.arrangement">
            <p>负责人 {{ row.arrangement.leaderName }} · 作业人员 {{ row.arrangement.members.join('、') || '未另行指定' }} · 安排人 {{ row.arrangement.arrangedBy }} · {{ new Date(row.arrangement.arrangedAt).toLocaleString('zh-CN') }}</p>
            <p v-if="row.arrangement.note">作业备注 {{ row.arrangement.note }}</p>
          </template>
          <el-table :data="row.lines" size="small"><el-table-column prop="lineId" label="行号" width="65" /><el-table-column prop="goodName" label="货品名称" min-width="165" /><el-table-column prop="specification" label="规格" /><el-table-column prop="goodCode" label="物料编码" /><el-table-column prop="batchCode" label="批次" /><el-table-column prop="supplierCode" label="供应商" /><el-table-column prop="unit" label="单位" width="80" /><el-table-column prop="plannedQty" label="计划" /><el-table-column v-if="row.arrangement" label="计划库位" min-width="140"><template #default="line">{{ row.arrangement.locations.find((location: { lineId: string }) => location.lineId === line.row.lineId)?.locationCode || '—' }}</template></el-table-column><el-table-column prop="receivedQty" label="累计实收" /><el-table-column prop="remainingQty" label="剩余" /></el-table>
          <el-alert v-if="row.deliveryError" :title="row.deliveryError" type="warning" :closable="false" class="task-error" />
        </div>
      </template></el-table-column>
      <el-table-column prop="taskId" label="调度任务号" min-width="180" />
      <el-table-column label="计划批次 / 车次" min-width="160"><template #default="{ row }">{{ row.planContext ? `${row.planContext.planBatchNo} / ${row.planContext.trainNo}` : '—' }}</template></el-table-column>
      <el-table-column prop="workOrderId" label="PSMS 工单" min-width="160" />
      <el-table-column label="预计到达" min-width="165"><template #default="{ row }">{{ new Date(row.expectedArrivalAt).toLocaleString('zh-CN', { hour12:false }) }}</template></el-table-column>
      <el-table-column label="状态" min-width="115"><template #default="{ row }"><el-tag :type="row.status === 'FULLY_RECEIVED' ? 'success' : row.status === 'EXCEPTION' ? 'danger' : 'primary'">{{ statuses[row.status] || row.status }}</el-tag></template></el-table-column>
      <el-table-column prop="warehouseCode" label="目的仓" min-width="100" /><el-table-column prop="wmsOrderCode" label="WMS 入库单" min-width="155" />
      <el-table-column label="回传" min-width="110"><template #default="{ row }">{{ deliveries[row.deliveryState] || row.deliveryState }}</template></el-table-column>
      <el-table-column label="操作" min-width="200" fixed="right"><template #default="{ row }">
        <el-button v-if="row.status === 'WAITING_WAREHOUSE'" link type="primary" :disabled="!canConfirm(row) || !!busy" @click="openArrangement(row)">分配并确认</el-button>
        <el-button v-if="row.wmsOrderId" link type="primary" @click="emit('openOrder', row.wmsOrderId)">入库单 / 收货</el-button>
        <el-button v-if="row.deliveryState === 'BLOCKED'" link type="warning" :disabled="!auth.canAction('WMS:stockin','EDIT','stockin:write') || !!busy" @click="retry(row)">重试回执</el-button>
      </template></el-table-column>
    </el-table>
    <el-dialog :model-value="!!arranging" title="安排到货作业" width="min(760px, 96vw)"
      :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy"
      @update:model-value="(visible: boolean) => { if (!visible && !busy) closeArrangement() }">
      <div v-if="arranging" v-loading="optionLoading">
        <p>{{ tenant?.currentWarehouse.name }} · {{ tenant?.currentOwner.name }}</p>
        <el-alert v-if="arrangementError" :title="arrangementError" type="error" :closable="false" show-icon />
        <el-alert v-else-if="options && (!options.staff.length || !options.locationCodes.length)"
          title="当前仓没有可选人员或启用库位，请核对仓库人员授权和基础资料" type="warning" :closable="false" />
        <el-form v-if="options" label-position="top" :disabled="!!busy" class="arrangement-form">
          <el-form-item label="负责人" required>
            <el-select v-model="leaderId" aria-label="负责人" filterable placeholder="选择负责人"
              @change="memberIds = memberIds.filter(id => id !== leaderId)">
              <el-option v-for="person in options.staff" :key="person.id" :value="person.id" :label="person.name + ' · ' + person.username" />
            </el-select>
          </el-form-item>
          <el-form-item label="作业人员">
            <el-select v-model="memberIds" aria-label="作业人员" multiple filterable clearable :multiple-limit="30" placeholder="可指定多名作业人员">
              <el-option v-for="person in options.staff" :key="person.id" :value="person.id" :label="person.name + ' · ' + person.username" :disabled="person.id === leaderId" />
            </el-select>
          </el-form-item>
          <el-form-item v-for="line in arranging.lines" :key="line.lineId" :label="`计划库位 · ${line.lineId} ${line.goodName || line.goodCode} · ${line.plannedQty} ${line.unit}`" required>
            <el-select v-model="locations[line.lineId]" :aria-label="'计划库位 ' + line.lineId" filterable placeholder="选择当前仓库的库位">
              <el-option v-for="code in options.locationCodes" :key="code" :value="code" :label="code" />
            </el-select>
          </el-form-item>
          <el-form-item label="作业备注">
            <el-input v-model="note" aria-label="作业备注" type="textarea" maxlength="256" show-word-limit />
          </el-form-item>
        </el-form>
        <p class="scope-hint">确认后生成待收货单。库存按实际收货库位入账。</p>
      </div>
      <template #footer>
        <el-button :disabled="!!busy" @click="closeArrangement">取消</el-button>
        <el-button v-if="arranging && !options && !optionLoading" @click="openArrangement(arranging)">重试</el-button>
        <el-button type="primary" :loading="!!busy" :disabled="!ready" @click="confirm">保存并确认仓库</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.psms-heading{display:flex;align-items:center;justify-content:space-between;gap:20px}.psms-heading h2{font-size:18px;margin:0 0 8px}.psms-heading p,.scope-hint,.line-detail>p{font-size:13px;color:var(--el-text-color-secondary)}.scope-hint{padding:12px;background:var(--app-surface-secondary);border-radius:8px}.line-detail{padding:12px 24px}.task-error{margin:12px 0}.psms-tasks{padding:20px}
.arrangement-form { margin-top: 16px; }
.arrangement-form .el-select { width: 100%; }
</style>
