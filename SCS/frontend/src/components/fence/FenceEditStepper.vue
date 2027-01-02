<script setup lang="ts">
import { computed } from 'vue'
import { Check } from '@element-plus/icons-vue'
import type { FenceDraft } from '@/types/fence'

const props = defineProps<{
  isEditingExisting?: boolean
  cadRiskSelected?: boolean
  pointCount: number
  boundaryValid: boolean
  areaText: string
  draft: FenceDraft
}>()

const step1Done = computed(() => props.pointCount >= 3 && props.boundaryValid)
const step1Invalid = computed(() => props.pointCount >= 3 && !props.boundaryValid)

const nameFilled = computed(() => Boolean(props.draft.name.trim()))
const bufferValid = computed(() => {
  const b = props.draft.bufferDistance
  return b != null && Number.isFinite(b) && b >= 1 && b <= 30
})
const teamsFilled = computed(() => Boolean(props.draft.teams.trim()))
const scheduleFilled = computed(() => Boolean(props.draft.startsAt.trim() && props.draft.endsAt.trim()))
const audienceValid = computed(() => {
  if (props.cadRiskSelected) return teamsFilled.value
  return props.draft.kind === '设备区域'
    ? teamsFilled.value || (props.draft.linkedDeviceIds?.length ?? 0) > 0
    : teamsFilled.value
})
const step2Done = computed(() =>
  nameFilled.value
  && bufferValid.value
  && audienceValid.value
  && (!props.cadRiskSelected || scheduleFilled.value),
)

const step2Detail = computed(() => {
  if (step2Done.value) {
    return `已完善「${props.draft.name.trim()}」· 隔离带 ${props.draft.bufferDistance}m`
  }
  if (!nameFilled.value) return '请在右侧填写围栏名称'
  if (props.cadRiskSelected) {
    const missing: string[] = []
    if (!teamsFilled.value) missing.push('适用班组')
    if (!scheduleFilled.value) missing.push('生效/失效时间')
    if (!bufferValid.value) missing.push('缓冲距离（1~30m）')
    return `CAD 参考轮廓须人工核定：${missing.join('、')}`
  }
  if (!bufferValid.value) return '请核定 1~30 米缓冲隔离带距离'
  return props.draft.kind === '设备区域' ? '请填写适用班组或关联设备' : '请填写适用班组'
})

const currentStep = computed<1 | 2 | 3>(() => {
  if (!step1Done.value) return 1
  if (!step2Done.value) return 2
  return 3
})

const steps = computed(() => [
  {
    index: 1,
    title: '① 地图选点画边界（至少 3 点闭合）',
    status: step1Done.value ? 'done' : currentStep.value === 1 ? 'active' : 'pending',
    detail: step1Done.value
      ? `已闭合 ${props.pointCount} 点 · 面积 ${props.areaText}`
      : step1Invalid.value
        ? `已选 ${props.pointCount} 点，存在重合或自交，请调整顶点`
        : `当前已选 ${props.pointCount} / 3 点，请在中间地图单击描点`,
  },
  {
    index: 2,
    title: '② 填写名称、缓冲距离与班组/设备',
    status: step2Done.value ? 'done' : currentStep.value === 2 ? 'active' : 'pending',
    detail: step2Detail.value,
  },
  {
    index: 3,
    title: '③ 校验面积并发布',
    status: currentStep.value === 3 ? 'active' : 'pending',
    detail: currentStep.value === 3
      ? `校验通过（面积 ${props.areaText}），可点击右下角「${props.isEditingExisting ? '保存并提交' : '提交评审'}」进入发布`
      : '完成前两步后自动校验面积并提交评审/发布',
  },
] as const)
</script>

<template>
  <nav class="dashboard-card fence-wizard" aria-label="电子围栏编辑向导" data-testid="fence-edit-wizard">
    <ol class="fence-wizard__list">
      <li
        v-for="step in steps"
        :key="step.index"
        class="fence-wizard__step"
        :class="[`is-${step.status}`]"
        :data-step="step.index"
        :data-state="step.status"
      >
        <span class="fence-wizard__badge" aria-hidden="true">
          <el-icon v-if="step.status === 'done'"><Check /></el-icon>
          <i v-else class="fence-wizard__dot"></i>
        </span>
        <div class="fence-wizard__copy">
          <strong>{{ step.title }}</strong>
          <small>{{ step.detail }}</small>
        </div>
      </li>
    </ol>
  </nav>
</template>

<style scoped>
.fence-wizard {
  margin-bottom: 10px;
  padding: 8px 12px;
  background: #fff;
}
.fence-wizard__list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
.fence-wizard__step {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  padding: 8px 11px;
  border: 1px solid var(--color-divider);
  border-radius: 10px;
  background: var(--app-surface-secondary);
  transition: border-color var(--app-transition), background-color var(--app-transition);
}
.fence-wizard__step.is-active {
  border-color: var(--app-clickable-hover-border);
  background: var(--color-primary-faint);
}
.fence-wizard__step.is-done {
  border-color: #c2e7b0;
  background: var(--color-success-soft);
}
.fence-wizard__badge {
  width: 22px;
  height: 22px;
  flex: none;
  display: grid;
  place-items: center;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 700;
  background: #e5e7eb;
  color: var(--app-text-secondary);
}
.fence-wizard__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--app-text-disabled);
}
.fence-wizard__step.is-active .fence-wizard__badge {
  background: var(--color-primary-soft);
  border: 1.5px solid var(--color-primary);
}
.fence-wizard__step.is-active .fence-wizard__dot {
  background: var(--color-primary);
}
.fence-wizard__step.is-done .fence-wizard__badge {
  background: var(--color-success);
  color: #fff;
}
.fence-wizard__copy {
  min-width: 0;
  flex: 1;
}
.fence-wizard__copy strong,
.fence-wizard__copy small {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fence-wizard__copy strong {
  font-size: 12.5px;
  font-weight: 650;
  color: var(--app-text-title);
}
.fence-wizard__step.is-done .fence-wizard__copy strong {
  color: #2f7d19;
}
.fence-wizard__step.is-active .fence-wizard__copy strong {
  color: var(--app-color-primary-active);
}
.fence-wizard__copy small {
  margin-top: 2px;
  font-size: 11.5px;
  color: var(--color-text-tertiary);
}

@media (max-width: 1024px) {
  .fence-wizard__list {
    grid-template-columns: 1fr;
  }
}
</style>
