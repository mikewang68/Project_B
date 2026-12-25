<script setup lang="ts">
import { computed, onMounted, shallowRef } from 'vue'
import { ElMessage } from 'element-plus/es'
import { auditLogApi, type AuditIntegrityReport, type AuditLogQueryResult } from '@/api/auditLogs'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const actor = shallowRef('')
const device = shallowRef('')
const action = shallowRef('')
const origin = shallowRef('')
const taskId = shallowRef('')
const from = shallowRef('')
const to = shallowRef('')
const page = shallowRef(1)
const pageSize = shallowRef(20)

const result = shallowRef<AuditLogQueryResult>()
const integrity = shallowRef<AuditIntegrityReport>()
const loading = shallowRef(false)
const exporting = shallowRef(false)
const checking = shallowRef(false)
const error = shallowRef('')

const canExport = computed(() => {
  if (auth.can('safety:module:ops:export')) return true
  const current = auth.user
  if (!current || current.role !== 'ADMIN' || current.readOnly) return false
  const opsActions = current.menuOperations?.['SCS:operations']
  return current.menuOperations == null
    || opsActions?.includes('EXPORT') === true
    || opsActions?.includes('VIEW') === true
})

function buildFilter() {
  return {
    actor: actor.value || undefined,
    device: device.value || undefined,
    action: action.value || undefined,
    origin: origin.value || undefined,
    taskId: taskId.value || undefined,
    from: from.value ? new Date(from.value).toISOString() : undefined,
    to: to.value ? new Date(to.value).toISOString() : undefined,
    page: page.value,
    pageSize: pageSize.value,
  }
}

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  try {
    result.value = await auditLogApi.list(buildFilter())
  } catch (cause) {
    error.value = cause instanceof ApiError ? cause.message : '审计日志加载失败'
  } finally {
    loading.value = false
  }
}

function search(): void {
  page.value = 1
  void load()
}

function resetFilters(): void {
  actor.value = ''; device.value = ''; action.value = ''; origin.value = ''; taskId.value = ''; from.value = ''; to.value = ''
  page.value = 1
  void load()
}

async function exportCsv(): Promise<void> {
  exporting.value = true
  try {
    await auditLogApi.exportCsv(buildFilter())
    ElMessage.success('CSV 已导出（导出操作已自动写入防篡改审计台账）')
  } catch (cause) {
    ElMessage.error(cause instanceof ApiError ? cause.message : '导出失败，请检查导出权限')
  } finally {
    exporting.value = false
  }
}

async function verifyIntegrity(): Promise<void> {
  checking.value = true
  try {
    integrity.value = await auditLogApi.integrity()
    if (integrity.value.valid && integrity.value.truncated) ElMessage.warning(`窗口核验通过（已截断）：已核验 ${integrity.value.checkedCount} 条业务审计`)
    else if (integrity.value.valid) ElMessage.success(`哈希链完整：已核验 ${integrity.value.checkedCount} 条业务审计`)
    else ElMessage.error(`完整性异常：${integrity.value.detail}`)
  } catch (cause) {
    ElMessage.error(cause instanceof ApiError ? cause.message : '完整性核验失败')
  } finally {
    checking.value = false
  }
}

function formatTime(iso: string): string {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleString('zh-CN', { hour12: false })
}

onMounted(() => { void load() })
</script>

<template>
  <section class="page-content audit-page">
    <div class="dashboard-card au-header">
      <div>
        <strong>审计与操作日志台账</strong>
        <p>按操作人、设备、时间段检索业务审计与运维事件；业务审计写入防篡改哈希链，日志仅追加不可修改。</p>
      </div>
      <div class="au-actions">
        <RouterLink to="/operations">返回运维监控 ↗</RouterLink>
        <el-button size="small" :loading="checking" @click="verifyIntegrity">校验哈希链完整性</el-button>
        <el-button v-if="canExport" size="small" type="primary" :loading="exporting" @click="exportCsv">导出 CSV</el-button>
      </div>
    </div>

    <div v-if="integrity" class="dashboard-card au-integrity" :class="integrity.valid ? (integrity.truncated ? 'is-warn' : 'is-ok') : 'is-bad'">
      <strong>{{ integrity.valid ? (integrity.truncated ? '! 窗口核验通过（已截断）' : '✓ 完整性核验通过') : '✗ 完整性核验异常' }}</strong>
      <span>{{ integrity.detail }} · 核验条数 {{ integrity.checkedCount }} · {{ integrity.verifiedAt }}</span>
    </div>

    <form class="dashboard-card au-filter" @submit.prevent="search">
      <label>操作人 / 主体 <input v-model="actor" placeholder="请输入操作人姓名或账号" /></label>
      <label>设备 / 节点编号 <input v-model="device" placeholder="请输入设备或节点编号" /></label>
      <label>操作类型 <input v-model="action" placeholder="如 CONFIRM / PUBLISH" /></label>
      <label>工单号 <input v-model="taskId" placeholder="请输入工单号（TaskID）" /></label>
      <label>来源
        <select v-model="origin">
          <option value="">全部来源</option>
          <option value="BUSINESS">业务操作审计</option>
          <option value="OPS">运维/设备事件</option>
        </select>
      </label>
      <label>开始时间 <input v-model="from" type="datetime-local" /></label>
      <label>结束时间 <input v-model="to" type="datetime-local" /></label>
      <div class="au-filter-buttons">
        <el-button type="primary" native-type="submit" :loading="loading">查询</el-button>
        <el-button native-type="button" @click="resetFilters">重置</el-button>
      </div>
    </form>

    <p v-if="error" class="au-error" role="alert">{{ error }}</p>

    <div class="dashboard-card au-table-card">
      <div class="au-table-summary">
        <span>共 {{ result?.total ?? 0 }} 条记录（业务审计 {{ result?.sourceStats?.business ?? '0' }} 条 · 运维事件 {{ result?.sourceStats?.ops ?? '0' }} 条）</span>
      </div>
      <div class="au-table-scroll">
        <table>
          <thead>
            <tr>
              <th>时间</th><th>来源</th><th>操作人</th><th>操作类型</th><th>设备 / 对象</th><th>摘要</th><th>哈希摘要</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in result?.list ?? []" :key="row.id">
              <td class="nowrap">{{ formatTime(row.time) }}</td>
              <td>{{ row.origin === 'BUSINESS' ? '业务审计' : '运维事件' }}</td>
              <td class="nowrap">{{ row.actorId }}</td>
              <td><code>{{ row.actionCode }}</code></td>
              <td class="nowrap">{{ row.deviceCode || row.entityId }}</td>
              <td class="au-summary">{{ row.summary }}</td>
              <td class="au-hash">{{ row.eventHash ? row.eventHash.slice(0, 12) + '…' : '—' }}</td>
            </tr>
            <tr v-if="!loading && (result?.list.length ?? 0) === 0">
              <td colspan="7" class="au-empty">当前筛选条件下暂无审计记录</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="au-pager">
        <el-button size="small" :disabled="page <= 1 || loading" @click="page = Math.max(1, page - 1); load()">上一页</el-button>
        <span>第 {{ page }} 页</span>
        <el-button size="small" :disabled="!result || page * pageSize >= result.total || loading" @click="page++; load()">下一页</el-button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.audit-page { display: flex; flex-direction: column; gap: 14px; }
.au-header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 14px; padding: 14px 18px; }
.au-header strong { font-size: 15px; }
.au-header p { margin: 5px 0 0; font-size: 12.5px; color: var(--color-text-secondary); }
.au-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; font-size: 12.5px; }
.au-actions a { color: var(--color-primary); text-decoration: none; }
.au-integrity { display: flex; gap: 14px; align-items: center; padding: 11px 16px; font-size: 13px; flex-wrap: wrap; }
.au-integrity.is-ok { border-color: #b7eb8f; background: #f6ffed; color: #237804; }
.au-integrity.is-warn { border-color: #ffe58f; background: #fffbe6; color: #ad6800; }
.au-integrity.is-bad { border-color: #ffa39e; background: #fff1f0; color: #cf1322; }
.au-filter { display: grid; grid-template-columns: repeat(4, minmax(160px, 1fr)); gap: 12px; padding: 14px 16px; font-size: 12.5px; }
.au-filter label { display: flex; flex-direction: column; gap: 5px; color: var(--color-text-secondary); }
.au-filter input, .au-filter select { height: 34px; border: 1px solid var(--color-border); border-radius: 7px; padding: 0 9px; font-size: 12.5px; background: #fff; color: var(--color-text); }
.au-filter-buttons { display: flex; align-items: flex-end; gap: 8px; }
.au-error { margin: 0; padding: 10px 14px; border-radius: 10px; background: #fef0f0; color: #c43636; font-size: 13px; }
.au-table-card { padding: 12px 16px; }
.au-table-summary { font-size: 12.5px; color: var(--color-text-secondary); margin-bottom: 10px; }
.au-table-scroll { overflow-x: auto; }
.au-table-scroll table { width: 100%; border-collapse: collapse; font-size: 12.5px; }
.au-table-scroll th, .au-table-scroll td { text-align: left; padding: 9px 10px; border-bottom: 1px solid #eef2f6; vertical-align: top; }
.au-table-scroll th { background: #f8fafc; color: var(--color-text-secondary); font-weight: 600; white-space: nowrap; }
.nowrap { white-space: nowrap; }
.au-summary { min-width: 240px; }
.au-hash { font-family: monospace; color: var(--color-text-tertiary); white-space: nowrap; }
.au-empty { text-align: center; padding: 28px 0 !important; color: var(--color-text-tertiary); }
.au-pager { display: flex; justify-content: flex-end; align-items: center; gap: 10px; padding-top: 12px; font-size: 12.5px; }
@media (max-width: 1100px) { .au-filter { grid-template-columns: repeat(2, minmax(160px, 1fr)); } }
@media (max-width: 640px) { .au-filter { grid-template-columns: 1fr; } }
</style>
