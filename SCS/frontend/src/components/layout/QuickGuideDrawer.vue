<script setup lang="ts">
import { computed, getCurrentInstance, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Close, Compass, Document, Guide, InfoFilled, WarningFilled } from '@element-plus/icons-vue'
import { ElDrawer } from 'element-plus/es'
import { useAuthStore } from '@/stores/auth'

const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const auth = useAuthStore()
const hasRouter = Boolean(getCurrentInstance()?.appContext.config.globalProperties.$router)
const router = hasRouter ? useRouter() : null
const route = hasRouter ? useRoute() : null

const canOverview = computed(() => auth.canPage('/overview'))
const canAlarms = computed(() => auth.canPage('/alarms'))
const canAi = computed(() => auth.canPage('/ai'))
const canTaskReview = computed(() => auth.canPage('/operations/task-review'))

const moduleCompareRows = [
  {
    pair: '安全态势 vs 安全大屏',
    first: '日常值班操作台：支持点击 KPI、点选 2.5D/2D 地图对象并直接下钻处置。',
    second: '独立全屏展示墙：面向大屏投影的只读大字看板，适合集中值守巡视。',
  },
  {
    pair: '告警中心 vs AI违规识别',
    first: '全源已立案告警处置台：覆盖人员、设备、AI 与系统告警的确认/派单/复核闭环。',
    second: '视频抓拍初筛池：专做摄像头 AI 识别结果的人工复核，确认违规后再转告警。',
  },
  {
    pair: '电子围栏 vs 六层联锁监视',
    first: '空间禁区与隔离带管理：绘制区域边界、设置缓冲距离及动态设备联锁区。',
    second: '联锁节点健康监视：只读查看六层联锁节点在线状态、异常告警与放行留痕。',
  },
] as const

const mapShortcuts = [
  { action: '平移视角', keys: '左键拖拽', detail: '2D 平面图与 2.5D 立体图通用' },
  { action: '旋转 / 俯仰', keys: '右键拖拽', detail: '2.5D 模式下自由调整俯视角与方位角' },
  { action: '缩放 / 一键复位', keys: '滚轮 / 全图', detail: '滚轮放大缩小，点击「全图」居中还原' },
  { action: '自由漫游与点选', keys: 'WASD / 单击', detail: '自由视角按 WASD 漫游；单击 3D 人员、货车、龙门吊查详情' },
] as const

const glossaryItems = [
  {
    term: 'TTC（预计碰撞时间）',
    desc: '两台设备保持当前相对速度持续靠近时，预计多少秒后可能接触；秒数越小越需立即预警避让。',
  },
  {
    term: '高空错层',
    desc: '龙门吊吊具高度明显高于下方车辆顶部（垂直净空充足），属于立体安全通行，系统自动抑制误报。',
  },
  {
    term: '平行错车',
    desc: '两台设备在相邻平行车道行驶（横向偏距大于安全阈值），轨迹无交叉冲突，不按迎面碰撞告警。',
  },
  {
    term: '离线自治',
    desc: '云边网络临时中断时，边缘节点继续按已下发规则本地监测告警并缓存记录，恢复后自动补传对账。',
  },
] as const

function closeDrawer(): void {
  emit('update:modelValue', false)
}

if (route) {
  watch(
    () => route.fullPath,
    (next, prev) => {
      if (next !== prev && props.modelValue) {
        closeDrawer()
      }
    },
  )
}

function go(path: string): void {
  if (!auth.canPage(path)) return
  closeDrawer()
  if (router) void router.push(path)
}
</script>

<template>
  <ElDrawer
    :model-value="modelValue"
    direction="rtl"
    size="min(560px, 94vw)"
    :with-header="false"
    append-to-body
    class="quick-guide-drawer"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="qg-shell" data-testid="quick-guide-drawer">
      <header class="qg-header">
        <div class="qg-header__copy">
          <span>NEWCOMER QUICK GUIDE</span>
          <h2>值班上手指引</h2>
          <p>3 分钟熟悉日常闭环动线、模块分工、2.5D 地图操作与核心术语</p>
        </div>
        <button type="button" class="qg-close" aria-label="关闭使用指引" @click="closeDrawer">
          <el-icon><Close /></el-icon>
        </button>
      </header>

      <div class="qg-body">
        <!-- ① 值班 3 步闭环动线 -->
        <section class="qg-section" aria-label="值班三步闭环动线">
          <div class="qg-section__head">
            <el-icon><Guide /></el-icon>
            <h3>一、值班 3 步闭环动线</h3>
          </div>

          <ol class="qg-steps">
            <li class="qg-step">
              <span class="qg-step__num">1</span>
              <div class="qg-step__content">
                <div class="qg-step__top">
                  <strong>态势发现</strong>
                  <button
                    v-if="canOverview"
                    type="button"
                    class="qg-go-btn"
                    data-testid="guide-go-overview"
                    @click="go('/overview')"
                  >
                    立即前往 ↗
                  </button>
                </div>
                <p>从首页顶部 KPI 与站场地图快速发现越界人员、设备防碰撞接近或 AI 待复核提醒。</p>
              </div>
            </li>

            <li class="qg-step">
              <span class="qg-step__num">2</span>
              <div class="qg-step__content">
                <div class="qg-step__top">
                  <strong>告警 / AI 处置</strong>
                  <div class="qg-step__btns">
                    <button
                      v-if="canAlarms"
                      type="button"
                      class="qg-go-btn"
                      data-testid="guide-go-alarms"
                      @click="go('/alarms')"
                    >
                      告警中心 ↗
                    </button>
                    <button
                      v-if="canAi"
                      type="button"
                      class="qg-go-btn"
                      data-testid="guide-go-ai"
                      @click="go('/ai')"
                    >
                      AI 复核 ↗
                    </button>
                  </div>
                </div>
                <p>核实证据后完成确认、派单、现场处置登记与安全复核关闭；AI 误报可在识别页直接驳回。</p>
              </div>
            </li>

            <li class="qg-step">
              <span class="qg-step__num">3</span>
              <div class="qg-step__content">
                <div class="qg-step__top">
                  <strong>工单复盘取证</strong>
                  <button
                    v-if="canTaskReview"
                    type="button"
                    class="qg-go-btn"
                    data-testid="guide-go-task-review"
                    @click="go('/operations/task-review')"
                  >
                    立即前往 ↗
                  </button>
                </div>
                <p>在「任务主线复盘」点选最近关联工单，只读回放工序、告警与审计留痕，并调取三维复现或视频。</p>
              </div>
            </li>
          </ol>

          <div class="qg-boundary-note" role="note">
            <el-icon><WarningFilled /></el-icon>
            <span>
              <b>★1.3.1 安全边界说明：</b>本系统仅负责业务监测、风险提醒与处置留痕，<b>不下发任何设备驱动、控制寄存器写入或安全停机指令</b>。
            </span>
          </div>
        </section>

        <!-- ② 容易混淆的模块一表分清 -->
        <section class="qg-section" aria-label="容易混淆的模块对照">
          <div class="qg-section__head">
            <el-icon><Document /></el-icon>
            <h3>二、容易混淆的模块一表分清</h3>
          </div>
          <div class="qg-table-wrap">
            <table class="qg-table">
              <thead>
                <tr>
                  <th>易混模块</th>
                  <th>前者定位</th>
                  <th>后者定位</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in moduleCompareRows" :key="row.pair">
                  <td class="qg-table__pair">{{ row.pair }}</td>
                  <td>{{ row.first }}</td>
                  <td>{{ row.second }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <!-- ③ 2.5D 地图快捷操作小抄 -->
        <section class="qg-section" aria-label="2.5D 地图快捷操作">
          <div class="qg-section__head">
            <el-icon><Compass /></el-icon>
            <h3>三、2.5D 地图快捷操作小抄</h3>
          </div>
          <div class="qg-shortcut-grid">
            <div v-for="item in mapShortcuts" :key="item.action" class="qg-shortcut-card">
              <div class="qg-shortcut-card__head">
                <strong>{{ item.action }}</strong>
                <kbd>{{ item.keys }}</kbd>
              </div>
              <p>{{ item.detail }}</p>
            </div>
          </div>
        </section>

        <!-- ④ 常见术语人话速查 -->
        <section class="qg-section" aria-label="常见术语速查">
          <div class="qg-section__head">
            <el-icon><InfoFilled /></el-icon>
            <h3>四、常见术语人话速查</h3>
          </div>
          <dl class="qg-glossary">
            <div v-for="item in glossaryItems" :key="item.term" class="qg-glossary__item">
              <dt>{{ item.term }}</dt>
              <dd>{{ item.desc }}</dd>
            </div>
          </dl>
        </section>
      </div>
    </div>
  </ElDrawer>
</template>

<style scoped>
.qg-shell {
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--app-surface);
  color: var(--app-text-primary);
}
.qg-header {
  flex: none;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 18px 11px;
  border-bottom: 1px solid var(--app-divider-color);
  background: var(--app-surface-secondary);
}
.qg-header__copy span {
  display: block;
  color: var(--app-color-primary);
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.12em;
}
.qg-header__copy h2 {
  margin: 2px 0 0;
  color: var(--app-text-title);
  font-size: 17px;
  font-weight: 700;
}
.qg-header__copy p {
  margin: 3px 0 0;
  color: var(--app-text-secondary);
  font-size: 12px;
}
.qg-close {
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  flex: none;
  border: 1px solid var(--app-border-light);
  border-radius: 8px;
  background: #fff;
  color: var(--app-text-secondary);
  cursor: pointer;
  transition: border-color var(--app-transition), color var(--app-transition), background-color var(--app-transition);
}
.qg-close:hover {
  border-color: var(--app-clickable-hover-border);
  color: var(--app-color-primary);
  background: var(--app-color-primary-light);
}
.qg-close:focus-visible {
  outline: 2px solid var(--app-color-primary);
  outline-offset: 2px;
}

.qg-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 12px 18px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.qg-section {
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.qg-section__head {
  display: flex;
  align-items: center;
  gap: 7px;
  color: var(--app-text-title);
}
.qg-section__head .el-icon {
  color: var(--app-color-primary);
  font-size: 14px;
}
.qg-section__head h3 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 700;
}

.qg-steps {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.qg-step {
  display: grid;
  grid-template-columns: 24px minmax(0, 1fr);
  gap: 9px;
  padding: 8px 10px;
  border: 1px solid var(--app-border-light);
  border-radius: 9px;
  background: #fff;
}
.qg-step__num {
  width: 24px;
  height: 24px;
  display: grid;
  place-items: center;
  border-radius: 999px;
  background: var(--app-color-primary-light);
  color: var(--app-color-primary);
  font-size: 12.5px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.qg-step__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.qg-step__top strong {
  font-size: 13.5px;
  color: var(--app-text-title);
}
.qg-step__btns {
  display: flex;
  align-items: center;
  gap: 6px;
}
.qg-step__content p {
  margin: 5px 0 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--app-text-regular);
}
.qg-go-btn {
  height: 26px;
  padding: 0 9px;
  border: 1px solid var(--app-clickable-hover-border);
  border-radius: 6px;
  background: var(--app-color-primary-light);
  color: var(--app-color-primary-active);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color var(--app-transition), border-color var(--app-transition), color var(--app-transition);
}
.qg-go-btn:hover {
  border-color: var(--app-color-primary);
  background: var(--app-color-primary);
  color: #fff;
}
.qg-go-btn:focus-visible {
  outline: 2px solid var(--app-color-primary);
  outline-offset: 2px;
}

.qg-boundary-note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid #f5dab1;
  border-radius: 10px;
  background: var(--app-color-warning-light);
  color: #8c5a0f;
  font-size: 12px;
  line-height: 1.55;
}
.qg-boundary-note .el-icon {
  margin-top: 2px;
  flex: none;
  color: var(--app-color-warning);
  font-size: 14px;
}

.qg-table-wrap {
  border: 1px solid var(--app-border-light);
  border-radius: 10px;
  overflow: hidden;
}
.qg-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.qg-table th,
.qg-table td {
  padding: 6px 9px;
  text-align: left;
  vertical-align: top;
  line-height: 1.4;
  border-bottom: 1px solid var(--app-divider-color);
}
.qg-table tbody tr:last-child td {
  border-bottom: 0;
}
.qg-table th {
  background: var(--app-surface-secondary);
  color: var(--app-text-secondary);
  font-weight: 650;
  white-space: nowrap;
}
.qg-table__pair {
  font-weight: 650;
  color: var(--app-text-title);
  white-space: nowrap;
}

.qg-shortcut-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.qg-shortcut-card {
  padding: 8px 10px;
  border: 1px solid var(--app-border-light);
  border-radius: 9px;
  background: var(--app-surface-secondary);
}
.qg-shortcut-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.qg-shortcut-card__head strong {
  font-size: 12.5px;
  color: var(--app-text-title);
}
.qg-shortcut-card__head kbd {
  padding: 2px 7px;
  border: 1px solid var(--app-border-color);
  border-radius: 5px;
  background: #fff;
  color: var(--app-color-primary-active);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  font-weight: 650;
  white-space: nowrap;
}
.qg-shortcut-card p {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.45;
  color: var(--app-text-regular);
}

.qg-glossary {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.qg-glossary__item {
  padding: 9px 12px;
  border: 1px solid var(--app-border-light);
  border-radius: 9px;
  background: #fff;
}
.qg-glossary__item dt {
  font-size: 12.5px;
  font-weight: 700;
  color: var(--app-text-title);
}
.qg-glossary__item dd {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--app-text-regular);
}

@media (max-width: 560px) {
  .qg-shortcut-grid {
    grid-template-columns: 1fr;
  }
}
</style>
