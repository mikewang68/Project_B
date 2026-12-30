<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus/es'
import { ArrowLeft, Promotion } from '@element-plus/icons-vue'
import { useMapPositions } from '@/composables/useMapPositions'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import AlertEvidence from '@/components/alerts/AlertEvidence.vue'
import AlertTimeline from '@/components/alerts/AlertTimeline.vue'
import MobileTreatmentForm from './MobileTreatmentForm.vue'
import MobileEscalateDialog from './MobileEscalateDialog.vue'
import { useIncidentStore } from '@/stores/incident'
import { useAuthStore } from '@/stores/auth'
import type { OverviewMapDto } from '@/types/overview'
import type { AlertRisk } from '@/types/alert'
import type { IncidentStatus } from '@/types/incident'
import { mobileApi } from '@/api/mobile'
import { overviewApi } from '@/api/overview'
import { mapFences } from '@/adapters/overview'
import { missingAlertLocation, resolveAlertLocation } from '@/adapters/alertLocation'

const route = useRoute()
const router = useRouter()
const store = useIncidentStore()
const auth = useAuthStore()
const detailId = computed(() => String(route.params.id))
const acting = ref(false)

const incident = computed(() => store.byId(detailId.value))
const waitingForDispatch = computed(() => incident.value && ['待确认', '待派单', '已确认'].includes(incident.value.alertStatus))
/** 未接联动设备的紧急告警只在模拟开启、或已有联动记录时展示联动状态。 */
const showScriptedLinkage = computed(() => incident.value?.risk === '紧急'
  && (auth.simulatorEnabled || !!incident.value.linkage?.requested || !!incident.value.linkage?.takeover))
const showForm = ref(false)
const escalateOpen = ref(false)

const stepText: Record<IncidentStatus, string> = {
  待接单: '等待班组接单', 已接单: '等待确认到场', 已到场: '等待开始现场处理',
  处理中: '现场处置与填报结果', 待复核: '等待安监复核', 已关闭: '处置已办结',
}
const currentStep = computed(() => {
  const current = incident.value
  if (!current) return ''
  if (current.alertStatus === '待确认') return '等待确认告警'
  if (waitingForDispatch.value) return '等待调度派单'
  return stepText[current.status]
})

const mapOpen = ref(true)
const map = shallowRef<OverviewMapDto>()
const mapLoading = ref(false)
const locateRequest = ref(0)
const fences = computed(() => mapFences(map.value))
const mapPeople = useMapPositions(() => map.value?.people ?? [])
const location = computed(() => incident.value && resolveAlertLocation(incident.value, {
  people: mapPeople.value, equipment: map.value?.equipment ?? [], fences: fences.value,
}, locateRequest.value))
const locationMessage = computed(() => {
  if (location.value || mapLoading.value) return ''
  return map.value ? missingAlertLocation : '地图数据暂不可用，无法定位该告警。'
})

watch(detailId, id => {
  showForm.value = false
  escalateOpen.value = false
  mapOpen.value = true
  void store.loadDetail(id).catch((cause: unknown) => {
    if (id === detailId.value) ElMessage.error(cause instanceof Error ? cause.message : '详情加载失败')
  })
}, { immediate: true })

watch([detailId, mapOpen], async ([, open], _, onCleanup) => {
  map.value = undefined
  if (!open) return
  locateRequest.value++
  let active = true
  onCleanup(() => { active = false })
  mapLoading.value = true
  try {
    const data = await overviewApi.getMap()
    if (active) map.value = data
  } catch {
    // 获取当前地图失败时，仍可单独显示告警记录点。
  } finally {
    if (active) mapLoading.value = false
  }
}, { immediate: true })

function toggleMap(event: Event) {
  mapOpen.value = (event.currentTarget as HTMLDetailsElement).open
}

async function runAction(work: () => Promise<void>, success: string): Promise<void> {
  acting.value = true
  try {
    await work()
    ElMessage.success(success)
  } catch (cause) {
    // 409 STATE_CONFLICT 等：直接展示后端 message，状态不变
    ElMessage.error(cause instanceof Error ? cause.message : '操作失败，请稍后重试')
  } finally {
    acting.value = false
  }
}

function accept(): void {
  if (!incident.value) return
  void runAction(() => store.accept(incident.value!.id), '已接单')
}
function arrive(): void {
  if (!incident.value) return
  void runAction(() => store.arrive(incident.value!.id), '已记录现场到达时间')
}
function startHandle(): void {
  if (!incident.value) return
  void runAction(async () => {
    await store.startHandle(incident.value!.id)
    showForm.value = true
  }, '已开始现场处置')
}
function requestLinkage(): void {
  if (!incident.value) return
  void runAction(() => store.requestLinkage(incident.value!.id, 'success'), '紧急联动请求已发送')
}
function onEscalate(payload: { reason: string; level: AlertRisk; targets: string }): void {
  if (!incident.value) return
  void runAction(() => store.escalate(incident.value!.id, payload), `已升级为${payload.level}，已通知${payload.targets}`)
}
function reviewClose(): void {
  if (!incident.value) return
  void runAction(() => store.reviewClose(incident.value!.id), '复核通过，事件已关闭')
}
function confirm(): void {
  void runAction(async () => {
    const id = detailId.value
    await mobileApi.confirm(id)
    await store.loadDetail(id)
  }, '告警已确认，等待派单')
}
async function onSubmitted(): Promise<void> {
  showForm.value = false
  if (incident.value) await store.loadDetail(incident.value.id).catch(() => undefined)
}
</script>

<template>
  <div v-if="incident" class="m-detail">
    <header class="m-detail__head">
      <button type="button" class="m-back" aria-label="返回" @click="router.back()"><el-icon><ArrowLeft /></el-icon></button>
      <div>
        <h2>{{ incident.title }}</h2>
        <p>
          <span class="m-risk-tag" :data-risk="incident.risk">{{ incident.risk }}</span>
          <span class="m-status-tag" :data-tone="incident.status">{{ waitingForDispatch ? incident.alertStatus : incident.status }}</span>
          <span class="m-source">{{ incident.source }}</span>
        </p>
      </div>
    </header>

    <section class="m-info-card m-current-stage">
      <h3>当前步骤</h3>
      <p>{{ currentStep }}</p>
      <dl>
        <div><dt>责任人</dt><dd>{{ incident.assignee }}</dd></div>
        <div><dt>区域</dt><dd>{{ incident.area }}</dd></div>
      </dl>
    </section>

    <section v-if="incident.photos.length" class="m-info-card m-result-card">
      <h4>现场照片</h4>
      <div class="m-upload__list">
        <div v-for="photo in incident.photos" :key="photo.id" class="m-upload__item">
          <a :href="photo.thumb" target="_blank" rel="noopener" :aria-label="'查看原图 ' + photo.name">
            <img :src="photo.thumb" :alt="photo.name" width="96" height="72" loading="lazy" />
          </a>
          <div><b>{{ photo.name }}</b><small v-if="photo.uploadedBy">{{ photo.uploadedBy }} · {{ photo.time }}</small></div>
        </div>
      </div>
    </section>

    <!-- 处置中：处置表单 -->
    <MobileTreatmentForm
      v-if="incident.status === '处理中' && showForm"
      :incident-id="incident.id"
      @submitted="onSubmitted"
    />

    <section v-if="incident.status === '待复核' || (incident.status === '已关闭' && incident.submitTime)" class="m-info-card m-result-card">
      <h4>已提交处置结果</h4>
      <p><b>处置措施：</b>{{ incident.measures.length ? incident.measures.join('、') : '—' }}</p>
      <p><b>处置结果：</b>{{ incident.siteNote || '—' }}</p>
      <p v-if="incident.note"><b>备注：</b>{{ incident.note }}</p>
      <button
        v-if="incident.status === '待复核'"
        v-permission="{ permission: 'safety:module:alert:approve', menu: 'SCS:mobile-alerts', action: 'CONFIRM' }"
        type="button"
        class="m-btn m-btn--primary m-btn--block"
        :disabled="acting"
        @click="reviewClose"
      >复核通过并关闭</button>
    </section>

    <section class="m-info-card">
      <h4>事件信息</h4>
      <dl>
        <div><dt>事件编号</dt><dd class="mono">{{ incident.id }}</dd></div>
        <div><dt>发生时间</dt><dd>{{ incident.time }}</dd></div>
        <div><dt>对象</dt><dd>{{ incident.target }}</dd></div>
        <div v-if="incident.acceptTime"><dt>接单时间</dt><dd>{{ incident.acceptTime }}</dd></div>
        <div v-if="incident.arriveTime"><dt>到场时间</dt><dd>{{ incident.arriveTime }}</dd></div>
      </dl>
      <RouterLink v-if="auth.canPage('/alarms')" class="m-console-link"
        :to="{ path: '/alarms', query: { eventId: incident.id } }">在管理后台查看该告警 →</RouterLink>
    </section>

    <section class="m-info-card">
      <h4>事件证据</h4>
      <AlertEvidence :evidence="incident.evidence" />
    </section>

    <section v-if="incident.linkage?.soundLightOnly" class="m-info-card m-linkage-card">
      <h4>现场声光示警</h4>
      <ul>
        <li :data-state="incident.linkage.soundLight === 'done' ? 'done' : incident.linkage.soundLight === 'failed' ? 'fail' : 'wait'">
          {{ incident.linkage.soundLightDetail || '等待设备回读' }}
        </li>
        <li v-if="incident.linkage.takeover" data-state="done">已记录人工现场确认</li>
      </ul>
    </section>
    <section v-else-if="showScriptedLinkage" class="m-info-card m-linkage-card">
      <h4>紧急联动状态（只读）</h4>
      <ul>
        <li :data-state="incident.linkage?.soundLight === 'done' ? 'done' : incident.linkage?.soundLight === 'failed' ? 'fail' : 'wait'">现场声光提醒</li>
        <li :data-state="incident.linkage?.shutdown === 'done' ? 'done' : incident.linkage?.shutdown === 'failed' ? 'fail' : 'wait'">推送紧急防护告警通知（非停机指令）</li>
        <li :data-state="incident.linkage?.plc === 'done' ? 'done' : incident.linkage?.plc === 'running' ? 'run' : incident.linkage?.plc === 'failed' ? 'fail' : 'wait'">
          等待本地 PLC 本体保护回执{{ incident.linkage?.plc === 'running' ? '（确认中）' : incident.linkage?.plc === 'failed' ? '（超时，需现场确认）' : '' }}
        </li>
      </ul>
      <button
        v-if="auth.simulatorEnabled"
        v-permission="{ permission: 'safety:module:alert:handle', menu: 'SCS:mobile-alerts', action: 'CONFIRM' }"
        type="button"
        class="m-btn m-btn--danger m-btn--block"
        :disabled="acting || incident.linkage?.requested"
        @click="requestLinkage"
      >
        <el-icon><Promotion /></el-icon>{{ incident.linkage?.requested ? '防护告警通知已推送' : '推送紧急防护告警通知' }}
      </button>
      <p class="m-linkage-note">系统严守业务管控层边界，仅推送紧急防护告警通知（非停机指令），本体保护由本地 PLC 独立执行并等待回执。</p>
    </section>

    <details class="m-info-card m-disclosure">
      <summary>事件时间线</summary>
      <AlertTimeline :nodes="incident.timeline" />
    </details>

    <details class="m-info-card m-disclosure" :open="mapOpen" @toggle="toggleMap">
      <summary>事件位置</summary>
      <p role="status">{{ locationMessage || location?.label }}</p>
      <div v-if="mapOpen && location" class="m-mini-map">
        <SafetyMapCanvas :location="location" :fences="fences" />
      </div>
    </details>

    <!-- 底部固定操作栏 -->
    <footer v-if="incident.alertStatus === '待确认'" class="m-action-bar">
      <button v-permission="{permission:'safety:module:alert:handle',menu:'SCS:mobile-alerts',action:'CONFIRM'}"
        type="button" class="m-btn m-btn--primary m-btn--block" :disabled="acting" @click="confirm">确认告警</button>
    </footer>
    <footer class="m-action-bar" v-else-if="!waitingForDispatch && ['待接单','已接单','已到场'].includes(incident.status)">
      <button
        v-if="incident.status !== '待接单'"
        v-permission="{ permission: 'safety:module:alert:handle', menu: 'SCS:mobile-alerts', action: 'FAULT_ALARM' }"
        type="button"
        class="m-btn m-btn--ghost"
        @click="escalateOpen = true"
      >升级事件</button>
      <button v-if="incident.status === '待接单'" v-permission="{ permission: 'safety:mobile:execute', menu: 'SCS:mobile-alerts', action: 'CONFIRM' }" type="button" class="m-btn m-btn--primary m-btn--block" :disabled="acting" @click="accept">接单</button>
      <button v-if="incident.status === '已接单'" v-permission="{ permission: 'safety:mobile:execute', menu: 'SCS:mobile-alerts', action: 'CONFIRM' }" type="button" class="m-btn m-btn--primary m-btn--block" :disabled="acting" @click="arrive">确认到场</button>
      <button v-if="incident.status === '已到场'" v-permission="{ permission: 'safety:module:alert:handle', menu: 'SCS:mobile-alerts', action: 'EDIT' }" type="button" class="m-btn m-btn--primary m-btn--block" :disabled="acting" @click="startHandle">开始处理</button>
    </footer>

    <footer class="m-action-bar" v-else-if="incident.status === '处理中' && !showForm">
      <button v-permission="{ permission: 'safety:module:alert:handle', menu: 'SCS:mobile-alerts', action: 'FAULT_ALARM' }" type="button" class="m-btn m-btn--ghost" @click="escalateOpen = true">升级事件</button>
      <button v-permission="{ permission: 'safety:module:alert:handle', menu: 'SCS:mobile-alerts', action: 'EDIT' }" type="button" class="m-btn m-btn--primary m-btn--block" @click="showForm = true">继续现场处置</button>
    </footer>

    <MobileEscalateDialog v-model="escalateOpen" :current-risk="incident.risk" @confirm="onEscalate" />
  </div>
  <div v-else class="m-detail m-detail--missing">
    <p>正在加载告警详情，或该告警已同步清除。</p>
    <button type="button" class="m-btn m-btn--primary" @click="router.push('/mobile/alerts')">返回告警列表</button>
  </div>
</template>
