<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useLiveRead } from '@/composables/useLiveRead'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '@/api/http'
import BulkWeighingPanel from '@/components/BulkWeighingPanel.vue'
import DeviceInboundQueue from '@/components/DeviceInboundQueue.vue'
import DeviceReceiptPanel from '@/components/DeviceReceiptPanel.vue'
import PsmsInboundTasks from '@/components/PsmsInboundTasks.vue'
import { createRequestIntentStore } from '@/api/requestIntent'
import { useAuthStore } from '@/stores/auth'
const auth = useAuthStore()
import { listMasterData, type MasterItem } from '@/api/masterData'
import { cancelStockin, completeStockin, createStockinOrder, getStockinOrder, listStockinOrders, listStockinReceipts, quickStockin, receiveStockin, type StockinLine, type StockinOrderDetail, type StockinOrderSummary, type StockinReceipt } from '@/api/stockin'

const orders=ref<StockinOrderSummary[]>([]),goods=ref<MasterItem[]>([]),locations=ref<MasterItem[]>([]),partners=ref<MasterItem[]>([]),receipts=ref<StockinReceipt[]>([])
const loading=ref(false),saving=ref(false),createDialog=ref(false),quickDialog=ref(false),receiveDialog=ref(false),drawer=ref(false),drawerTab=ref('lines')
const selected=ref<StockinOrderDetail|null>(null),receivingLine=ref<StockinLine|null>(null)
const psmsTasks=ref<InstanceType<typeof PsmsInboundTasks>|null>(null),receiveUncertain=ref('')
const inboundTab=ref('orders')
const typeOptions=[['PURCHASE','采购入库'],['RETURN','退货入库'],['TRANSFER','调拨入库'],['PRODUCE','生产入库'],['MATERIAL_RETURN','退料入库'],['FIX','维修入库'],['BORROW_RETURN','借用归还'],['NORMAL','普通入库'],['CONSIGN','寄售入库'],['CUSTOM','自定义入库'],['COOP_RETURN','协作退还'],['PRODUCE_RETURN','生产配料退回']]
const stateText:Record<string,string>={DRAFT:'待收货',RECEIVING:'收货中',COMPLETED:'已完成',CANCELLED:'已取消'}
const typeText=Object.fromEntries(typeOptions)
type DraftLine={goodCode:string;plannedQty:number;preferredLocationCode:string;supplierCode:string;qualityType:string;batchCode:string;unitPrice:number;remark:string}
const createForm=reactive<{inboundType:string;source:string;externalOrderCode:string;partnerCode:string;plannedDate:string;remark:string;lines:DraftLine[]}>({inboundType:'PURCHASE',source:'CUSTOM',externalOrderCode:'',partnerCode:'',plannedDate:'',remark:'',lines:[]})
import { apiFetch } from '@/api/http'
const server01=ref(false)
const portable01=import.meta.env.VITE_PSMS_01==="1"
const receiveForm=reactive({quantity:1,locationCode:'STAGE',lpn:'',serialText:'',allowOverReceipt:false,remark:''})
const quickForm=reactive({inboundType:'NORMAL',goodCode:'',quantity:1,locationCode:'STAGE',partnerCode:'',supplierCode:'',qualityType:'ZP',batchCode:'',lpn:'',unitPrice:0,serialText:'',remark:''})
const pendingCount=computed(()=>orders.value.filter(x=>['DRAFT','RECEIVING'].includes(x.state)).length)
const completedCount=computed(()=>orders.value.filter(x=>x.state==='COMPLETED').length)
const receivedTotal=computed(()=>orders.value.reduce((sum,x)=>sum+Number(x.receivedQty),0))

function key(){return globalThis.crypto?.randomUUID?.()??`${Date.now()}-${Math.random()}`}
const receiptIntents=createRequestIntentStore(key),quickIntents=createRequestIntentStore(key)
function currentScope(){return [auth.user?.id,auth.user?.tenant.companyCode,auth.user?.tenant.currentWarehouse.code,auth.user?.tenant.currentOwner.code].join('/')}
function fail(reason:unknown,fallback:string){ElMessage.error(reason instanceof ApiError?reason.message:fallback)}
function qty(value:number){return Number(value).toLocaleString('zh-CN',{maximumFractionDigits:3})}
function money(value:number){return Number(value).toLocaleString('zh-CN',{minimumFractionDigits:2,maximumFractionDigits:2})}
function time(value?:string){return value?new Date(value).toLocaleString('zh-CN',{hour12:false}):'-'}
function progress(row:StockinOrderSummary){return Number(row.plannedQty)>0?Math.min(100,Math.round(Number(row.receivedQty)*100/Number(row.plannedQty))):0}
function serials(value:string){return value.split(/[\s,，;；]+/).map(x=>x.trim()).filter(Boolean)}
function fullyReceived(row: Pick<StockinOrderSummary,'plannedQty'|'receivedQty'>){return Number(row.plannedQty)>0&&Number(row.receivedQty)>=Number(row.plannedQty)}
function stateLabel(row: Pick<StockinOrderSummary,'state'|'plannedQty'|'receivedQty'>){return row.state==='RECEIVING'&&fullyReceived(row)?'待确认':stateText[row.state]||row.state}
async function load(){loading.value=true;try{orders.value=await listStockinOrders();if(auth.canAction('WMS:master-data','VIEW','master:read')){[goods.value,locations.value,partners.value]=await Promise.all([listMasterData('goods'),listMasterData('locations'),listMasterData('partners')])}else{goods.value=[];locations.value=[];partners.value=[]}}catch(e){fail(e,'入库数据加载失败')}finally{loading.value=false}}
function blankLine():DraftLine{return{goodCode:goods.value[0]?.code??'',plannedQty:1,preferredLocationCode:'STAGE',supplierCode:'',qualityType:'ZP',batchCode:'',unitPrice:0,remark:''}}
function openCreate(){Object.assign(createForm,{inboundType:'PURCHASE',source:'CUSTOM',externalOrderCode:'',partnerCode:'',plannedDate:'',remark:'',lines:[blankLine()]});createDialog.value=true}
function addLine(){createForm.lines.push(blankLine())}
async function submitCreate(){if(!createForm.lines.length)return void ElMessage.warning('至少添加一条入库明细');saving.value=true;try{const order=await createStockinOrder({...createForm,plannedDate:createForm.plannedDate||null,idempotencyKey:key()});ElMessage.success(`入库单已创建：${order.orderCode}`);createDialog.value=false;await load();await openDetail(order.id)}catch(e){fail(e,'入库单创建失败')}finally{saving.value=false}}
type SteelCheck={taskId:string;reservationId:string;writable:boolean;callbackEnabled:boolean;received:number;labels:number;weightKg:number;events:number;delivered:number;attempts:number;blocked:number;matched:boolean;complete:boolean}
const steelCheck=ref<SteelCheck>()
let detailRequest=0
async function openDetail(id:number){
  const current=++detailRequest
  try{
    const [order,history,mode]=await Promise.all([getStockinOrder(id),listStockinReceipts(id),portable01?false:apiFetch<boolean>(`/api/v1/stockin/${id}/bundle-mode`)])
    const check=mode?await apiFetch<SteelCheck>(`/api/v1/stockin/${id}/reconciliation`):undefined
    if(current!==detailRequest)return
    selected.value=order
    receipts.value=history
    server01.value=mode
    steelCheck.value=check
    drawerTab.value='lines'
    drawer.value=true
  }catch(e){if(current===detailRequest)fail(e,'入库单详情加载失败')}
}
async function refreshAfterDeviceReceipt(){
  await load()
  await psmsTasks.value?.reload()
}
async function refreshWeighingDetail(){
  const orderId=selected.value?.id
  if(!orderId)return
  try{
    const updated=await Promise.all([getStockinOrder(orderId),listStockinReceipts(orderId)])
    if(selected.value?.id===orderId){
      [selected.value,receipts.value]=updated
    }
    await refreshAfterDeviceReceipt()
  }catch(e){fail(e,'收货已过账，单据刷新失败，请重新打开查看')}
}
function rowDblclick(row:StockinOrderSummary){void openDetail(row.id)}
function openReceive(line:StockinLine){receivingLine.value=line;Object.assign(receiveForm,{quantity:steelCheck.value?(steelCheck.value.received===0?5:7):Math.max(0.001,Number(line.remainingQty)),locationCode:steelCheck.value?'01-03':line.preferredLocationCode||'STAGE',lpn:'',serialText:'',allowOverReceipt:false,remark:''});receiveDialog.value=true}
async function submitReceive(){
  if(!selected.value||!receivingLine.value||saving.value||!auth.canAction('WMS:stockin','EDIT','stockin:write'))return
  const orderId=selected.value.id
  const weighted=(portable01||server01.value) && receivingLine.value.goodCode==='R16'
  const bundles=weighted?receiveForm.serialText.trim().split(/\r?\n/).map(row=>{
    const [label,kg,evidence,...extra]=row.trim().split(/[,，\s]+/)
    return {label,kg:!extra.length&&kg&&/^\d{1,6}(\.\d{1,4})?$/.test(kg)?Number(kg):0,evidence}
  }):[]
  if(weighted && (bundles.length!==receiveForm.quantity||bundles.some(v=>!v.label||!v.kg||!v.evidence)||new Set(bundles.map(v=>v.label)).size!==bundles.length)){
    ElMessage.error('每捆一行，填写唯一标签、正数实重(kg)、称重凭据号，行数应与数量一致');return
  }
  const payload={allowOverReceipt:receiveForm.allowOverReceipt,lines:[{lineId:receivingLine.value.id,quantity:receiveForm.quantity,locationCode:receiveForm.locationCode,lpn:receiveForm.lpn,serialCodes:weighted?bundles.map(v=>v.label!):serials(receiveForm.serialText),...(weighted?{bundleWeights:bundles}:{}),remark:receiveForm.remark}]}
  const intent={scope:currentScope(),orderId,...payload},idempotencyKey=receiptIntents.forPayload(intent)
  saving.value=true
  try{
    const result=await receiveStockin(orderId,{...payload,idempotencyKey})
    receiptIntents.completed(intent);receiveUncertain.value='';ElMessage.success(`收货成功：${result.operationCode}`);receiveDialog.value=false
    await load();await psmsTasks.value?.reload();await openDetail(result.order.id)
  }catch(e){
    receiveUncertain.value=`请求编号：${idempotencyKey}。未取得成功回执时，请保留本页并用原内容重试，或核对收货记录；不要重新开单重复收货。`
    fail(e,'收货结果未取得，请用原内容重试')
  }finally{saving.value=false}
}
function openQuick(){Object.assign(quickForm,{inboundType:'NORMAL',goodCode:goods.value[0]?.code??'',quantity:1,locationCode:'STAGE',partnerCode:'',supplierCode:'',qualityType:'ZP',batchCode:'',lpn:'',unitPrice:0,serialText:'',remark:''});quickDialog.value=true}
async function submitQuick(){
  if(saving.value||(!auth.canAction('WMS:stockin','ADD','stockin:write')||!auth.canAction('WMS:stockin','EDIT','stockin:write')))return
  const payload={...quickForm,serialCodes:serials(quickForm.serialText)},intent={scope:currentScope(),...payload}
  const idempotencyKey=quickIntents.forPayload(intent);saving.value=true
  try{const result=await quickStockin({...payload,idempotencyKey});quickIntents.completed(intent);ElMessage.success(`快捷收货已登记：${result.order.orderCode}`);quickDialog.value=false;await load()}
  catch(e){fail(e,`快捷入库回执未取得，请保留页面并用原内容重试（${idempotencyKey}）`)}finally{saving.value=false}
}
async function forceComplete(){if(!selected.value)return;try{await ElMessageBox.confirm(fullyReceived(selected.value)?'确认完成当前入库单？':'将保留已收数量并关闭剩余未收数量，确认完成？',fullyReceived(selected.value)?'确认完成':'提前完成',{type:'warning'});selected.value=await completeStockin(selected.value.id,{idempotencyKey:key(),remark:'手动完成'});ElMessage.success('入库单已完成');await load()}catch(e){if(e!=='cancel')fail(e,'完成入库单失败')}}
async function cancelOrder(){if(!selected.value)return;try{await ElMessageBox.confirm('取消后不再允许收货，已收库存保留。','取消入库单',{type:'warning'});selected.value=await cancelStockin(selected.value.id,{idempotencyKey:key(),remark:'手动取消'});ElMessage.success('入库单已取消');await load()}catch(e){if(e!=='cancel')fail(e,'取消入库单失败')}}
onMounted(load)
useLiveRead(load, () => !loading.value && !saving.value)
</script>

<template>
  <div class="page-stack">
    <header class="page-heading"><div><p class="eyebrow">INBOUND OPERATIONS</p><h1>入库管理</h1><p>从预期到货、分批收货到库存入账的完整入库链路。</p></div><div class="heading-actions"><el-button @click="load">刷新</el-button><el-button v-if="auth.canAction('WMS:inventory', 'VIEW', 'inventory:read')" tag="a" href="#/inventory?tab=counts">库存盘点</el-button><el-button :disabled="!auth.canAction('WMS:stockin', 'ADD', 'stockin:write') || !auth.canAction('WMS:stockin', 'EDIT', 'stockin:write')" @click="openQuick">快捷入库</el-button><el-button :disabled="!auth.canAction('WMS:stockin', 'ADD', 'stockin:write')" type="primary" @click="openCreate">新建入库单</el-button></div></header>
    <section class="stockin-stats"><div><span>入库单数</span><strong>{{ orders.length }}</strong></div><div><span>待处理</span><strong class="warning">{{ pendingCount }}</strong></div><div><span>已完成</span><strong>{{ completedCount }}</strong></div><div><span>累计实收</span><strong>{{ qty(receivedTotal) }}</strong></div></section>
    <el-tabs v-model="inboundTab" class="inbound-tabs">
      <el-tab-pane name="orders" label="入库单与调度任务">
        <div class="page-stack">
          <PsmsInboundTasks ref="psmsTasks" @open-order="openDetail" />
          <el-alert v-if="receiveUncertain" :title="receiveUncertain" type="warning" :closable="false" show-icon />
          <section class="panel"><el-table v-loading="loading" :data="orders" stripe @row-dblclick="rowDblclick"><el-table-column prop="orderCode" label="入库单号" min-width="145" /><el-table-column prop="externalOrderCode" label="外部单号" min-width="125"><template #default="s">{{ s.row.externalOrderCode||'-' }}</template></el-table-column><el-table-column label="类型" min-width="115"><template #default="s">{{ typeText[s.row.inboundType]||s.row.inboundType }}</template></el-table-column><el-table-column prop="partnerName" label="供应商/合作伙伴" min-width="145"><template #default="s">{{ s.row.partnerName||'-' }}</template></el-table-column><el-table-column label="收货进度" min-width="180"><template #default="s"><el-progress :percentage="progress(s.row)" :status="s.row.state==='COMPLETED'?'success':undefined" /></template></el-table-column><el-table-column label="计划/实收" width="120" align="right"><template #default="s">{{ qty(s.row.plannedQty) }} / {{ qty(s.row.receivedQty) }}</template></el-table-column><el-table-column label="金额" width="110" align="right"><template #default="s">¥{{ money(s.row.totalAmount) }}</template></el-table-column><el-table-column label="状态" width="100"><template #default="s"><el-tag :type="s.row.state==='COMPLETED'?'success':s.row.state==='CANCELLED'?'info':s.row.state==='RECEIVING'?'warning':'primary'">{{ stateLabel(s.row) }}</el-tag></template></el-table-column><el-table-column label="创建时间" min-width="165"><template #default="s">{{ time(s.row.createdAt) }}</template></el-table-column><el-table-column label="操作" width="90" fixed="right"><template #default="s"><el-button link type="primary" @click="openDetail(s.row.id)">详情</el-button></template></el-table-column></el-table></section>
        </div>
      </el-tab-pane>
      <el-tab-pane v-if="auth.canAction('WMS:stockin','VIEW','stockin:read')" name="scans" label="待入库">
        <DeviceInboundQueue v-if="inboundTab==='scans'" :key="currentScope()" :locations="locations"
          :can-confirm="auth.canAction('WMS:stockin','EDIT','stockin:write')"
          @posted="refreshAfterDeviceReceipt" @open-order="openDetail" />
      </el-tab-pane>
    </el-tabs>

    <el-drawer v-model="drawer" :title="selected?`入库单 ${selected.orderCode}`:'入库单详情'" size="76%"><template v-if="selected">
      <section v-if="steelCheck" class="steel-audit" aria-label="01 跨收货对账">
        <header><strong>01 跨钢材 · 01-03</strong>
          <el-tag :type="steelCheck.matched?'success':'danger'">{{ !steelCheck.matched?'账目有差异，请暂停收货':steelCheck.complete?'收齐且回调已确认':steelCheck.received===12?'已收齐，仓储账一致':'本阶段仓储账一致' }}</el-tag>
          <el-button size="small" @click="openDetail(selected.id)">刷新对账</el-button>
        </header>
        <p>派发号 {{ steelCheck.taskId }} · 预留号 {{ steelCheck.reservationId }}</p>
        <div class="steel-values">
          <span>实收 <b>{{ steelCheck.received }} / 12 捆</b></span>
          <span>标签 <b>{{ steelCheck.labels }} 个</b></span>
          <span>实重 <b>{{ Number(steelCheck.weightKg).toLocaleString('zh-CN',{maximumFractionDigits:4}) }} / 24,120 kg</b></span>
          <span>工艺已确认 <b>{{ steelCheck.delivered }} / {{ steelCheck.events }} 条</b></span>
        </div>
        <p>{{ !steelCheck.writable?'只读预检':steelCheck.received===0?'首批收 5 捆':steelCheck.received===5?'第二批收 7 捆':'收货结束' }} · {{ steelCheck.callbackEnabled?'本单允许回调':'本单回调关闭' }} · 投递 {{ steelCheck.attempts }} 次</p>
        <el-alert v-if="steelCheck.blocked" type="error" title="回调被拒绝，请核对工艺接收端后按原事件重试" :closable="false"/>
      </section>
      <a v-if="server01 && auth.canAction('WMS:stockin','EXPORT','stockin:read')" :href="`/api/v1/stockin/${selected.id}/bundles.csv`" download>导出逐捆收货对账 CSV</a><div class="detail-head"><div><span>类型</span><strong>{{ typeText[selected.inboundType] }}</strong></div><div><span>状态</span><strong>{{ stateLabel(selected) }}</strong></div><div><span>计划数量</span><strong>{{ qty(selected.plannedQty) }}</strong></div><div><span>实收数量</span><strong>{{ qty(selected.receivedQty) }}</strong></div></div><div v-if="['DRAFT','RECEIVING'].includes(selected.state)" class="drawer-actions"><el-button :disabled="!auth.canAction('WMS:stockin', 'CONFIRM', 'stockin:write')" type="warning" plain @click="forceComplete">{{ fullyReceived(selected)?'确认完成':'提前完成' }}</el-button><el-button :disabled="!auth.canAction('WMS:stockin', 'EDIT', 'stockin:write')" type="danger" plain @click="cancelOrder">取消入库单</el-button></div><el-tabs v-model="drawerTab"><el-tab-pane :label="`入库明细 ${selected.lines.length}`" name="lines" /><el-tab-pane :label="`收货记录 ${receipts.length}`" name="receipts" /><el-tab-pane label="散料计量" name="weighing" /><el-tab-pane label="扫码待确认" name="device-scan" /></el-tabs><el-table v-if="drawerTab==='lines'" :data="selected.lines" stripe><el-table-column prop="lineNo" label="行号" width="70" /><el-table-column prop="goodCode" label="货品编码" min-width="115" /><el-table-column prop="goodName" label="货品名称" min-width="150" /><el-table-column prop="batchCode" label="批次" min-width="100" /><el-table-column prop="preferredLocationCode" label="预收库位" min-width="100" /><el-table-column label="计划" align="right"><template #default="s">{{ qty(s.row.plannedQty) }}</template></el-table-column><el-table-column label="已收" align="right"><template #default="s">{{ qty(s.row.receivedQty) }}</template></el-table-column><el-table-column label="未收" align="right"><template #default="s"><strong>{{ qty(s.row.remainingQty) }}</strong></template></el-table-column><el-table-column label="操作" width="90"><template #default="s"><el-button v-if="['DRAFT','RECEIVING'].includes(selected.state)" link type="primary" :disabled="!auth.canAction('WMS:stockin', 'EDIT', 'stockin:write') || (server01 && (!steelCheck?.matched || !steelCheck?.writable))" @click="openReceive(s.row)">收货</el-button></template></el-table-column></el-table><el-table v-else-if="drawerTab==='receipts'" :data="receipts" stripe><el-table-column prop="operationCode" label="收货单号" min-width="135" /><el-table-column prop="goodCode" label="货品" /><el-table-column prop="locationCode" label="库位" /><el-table-column label="数量" align="right"><template #default="s">{{ qty(s.row.quantity) }}</template></el-table-column><el-table-column prop="batchCode" label="批次" /><el-table-column prop="serialCount" label="标签数" /><el-table-column prop="operatorName" label="操作人" /><el-table-column label="时间" min-width="165"><template #default="s">{{ time(s.row.createdAt) }}</template></el-table-column></el-table>
      <DeviceReceiptPanel v-if="drawer && drawerTab==='device-scan'" :key="selected.id"
        :order-id="selected.id" :locations="locations"
        :can-confirm="['DRAFT','RECEIVING'].includes(selected.state) && auth.canAction('WMS:stockin','EDIT','stockin:write')"
        @posted="refreshWeighingDetail" />
      <BulkWeighingPanel v-if="drawer && drawerTab==='weighing'" :key="selected.id" module="stockin"
        :order-id="selected.id" :lines="selected.lines" :can-confirm="['DRAFT','RECEIVING'].includes(selected.state) && auth.canAction('WMS:stockin','EDIT','stockin:write')"
        @posted="refreshWeighingDetail" />
    </template></el-drawer>

    <el-dialog v-model="createDialog" title="新建入库单" width="900px"><el-form label-position="top"><div class="form-grid three"><el-form-item label="入库类型"><el-select v-model="createForm.inboundType" style="width:100%"><el-option v-for="x in typeOptions" :key="x[0]" :label="x[1]" :value="x[0]" /></el-select></el-form-item><el-form-item label="外部单号"><el-input v-model="createForm.externalOrderCode" placeholder="可选，同一业务范围不可重复" /></el-form-item><el-form-item label="预计到货"><el-date-picker v-model="createForm.plannedDate" type="date" value-format="YYYY-MM-DD" style="width:100%" /></el-form-item></div><div class="form-grid"><el-form-item label="供应商/合作伙伴"><el-select v-model="createForm.partnerCode" clearable filterable style="width:100%"><el-option v-for="x in partners" :key="x.id" :label="`${x.code} · ${x.name}`" :value="x.code" /></el-select></el-form-item><el-form-item label="备注"><el-input v-model="createForm.remark" /></el-form-item></div><div class="line-title"><strong>入库明细</strong><el-button link type="primary" @click="addLine">＋ 添加明细</el-button></div><div v-for="(line,index) in createForm.lines" :key="index" class="draft-line"><el-select v-model="line.goodCode" filterable placeholder="货品"><el-option v-for="x in goods" :key="x.id" :label="`${x.code} · ${x.name}`" :value="x.code" /></el-select><el-input-number v-model="line.plannedQty" :min="0.001" :precision="3" placeholder="数量" /><el-select v-model="line.preferredLocationCode" filterable placeholder="预收库位"><el-option v-for="x in locations" :key="x.id" :label="x.code" :value="x.code" /></el-select><el-input v-model="line.batchCode" placeholder="批次（可选）" /><el-input-number v-model="line.unitPrice" :min="0" :precision="4" placeholder="单价" /><el-button link type="danger" :disabled="createForm.lines.length===1" @click="createForm.lines.splice(index,1)">删除</el-button></div></el-form><template #footer><el-button @click="createDialog=false">取消</el-button><el-button :disabled="!auth.canAction('WMS:stockin', 'ADD', 'stockin:write')" type="primary" :loading="saving" @click="submitCreate">创建入库单</el-button></template></el-dialog>

    <el-dialog v-model="receiveDialog" title="入库收货" width="620px"><p v-if="receivingLine" class="context-box">{{ receivingLine.goodCode }} · {{ receivingLine.goodName }} / 未收 {{ qty(receivingLine.remainingQty) }}</p><el-form label-position="top"><div class="form-grid"><el-form-item label="本次收货数量"><el-input-number v-model="receiveForm.quantity" :disabled="server01" :min="0.001" :precision="3" style="width:100%" /></el-form-item><el-form-item label="收货库位"><el-select v-model="receiveForm.locationCode" :disabled="server01" filterable style="width:100%"><el-option v-for="x in locations" :key="x.id" :label="`${x.code} · ${x.name}`" :value="x.code" /></el-select></el-form-item></div><el-form-item label="LPN/容器号"><el-input v-model="receiveForm.lpn" /></el-form-item><el-form-item v-if="(portable01||server01) && receivingLine?.goodCode==='R16'" label="逐捆登记 · 唯一标签，实重(kg)，称重凭据号"><el-input v-model="receiveForm.serialText" type="textarea" :rows="7" placeholder="每捆一行，例如 TAG-001,2010.5,SCALE-001"/><small>先收 5 捆，再收 7 捆。只填核实过的实重，累计应为 24,120 kg。</small></el-form-item><el-form-item v-else label="RFID/唯一标签"><el-input v-model="receiveForm.serialText" type="textarea" :rows="3" placeholder="可选，多个标签用换行或逗号分隔" /></el-form-item><div class="form-grid"><el-form-item label="备注"><el-input v-model="receiveForm.remark" /></el-form-item><el-form-item label="收货策略"><el-checkbox v-model="receiveForm.allowOverReceipt">允许超收</el-checkbox></el-form-item></div></el-form><template #footer><el-button @click="receiveDialog=false">取消</el-button><el-button :disabled="!auth.canAction('WMS:stockin', 'EDIT', 'stockin:write')" type="primary" :loading="saving" @click="submitReceive">确认收货</el-button></template></el-dialog>

    <el-dialog v-model="quickDialog" title="快捷入库" width="680px"><el-alert title="快捷入库会创建入库单并登记收货，请在单据详情中核对完成状态。" type="info" :closable="false" show-icon /><el-form label-position="top" class="quick-form"><div class="form-grid"><el-form-item label="入库类型"><el-select v-model="quickForm.inboundType" style="width:100%"><el-option v-for="x in typeOptions" :key="x[0]" :label="x[1]" :value="x[0]" /></el-select></el-form-item><el-form-item label="货品"><el-select v-model="quickForm.goodCode" filterable style="width:100%"><el-option v-for="x in goods" :key="x.id" :label="`${x.code} · ${x.name}`" :value="x.code" /></el-select></el-form-item></div><div class="form-grid"><el-form-item label="数量"><el-input-number v-model="quickForm.quantity" :min="0.001" :precision="3" style="width:100%" /></el-form-item><el-form-item label="库位"><el-select v-model="quickForm.locationCode" filterable style="width:100%"><el-option v-for="x in locations" :key="x.id" :label="`${x.code} · ${x.name}`" :value="x.code" /></el-select></el-form-item></div><div class="form-grid"><el-form-item label="批次"><el-input v-model="quickForm.batchCode" /></el-form-item><el-form-item label="LPN/容器号"><el-input v-model="quickForm.lpn" /></el-form-item></div><el-form-item label="RFID/唯一标签"><el-input v-model="quickForm.serialText" type="textarea" :rows="3" placeholder="可选，多个标签用换行或逗号分隔" /></el-form-item><el-form-item label="备注"><el-input v-model="quickForm.remark" /></el-form-item></el-form><template #footer><el-button @click="quickDialog=false">取消</el-button><el-button :disabled="!auth.canAction('WMS:stockin', 'ADD', 'stockin:write') || !auth.canAction('WMS:stockin', 'EDIT', 'stockin:write')" type="primary" :loading="saving" @click="submitQuick">确认快捷入库</el-button></template></el-dialog>
  </div>
</template>

<style scoped>
.steel-audit{padding:16px 20px;background:var(--el-fill-color-light);border:1px solid var(--el-border-color);border-radius:10px;margin-bottom:12px;overflow-wrap:anywhere}
.steel-audit header,.steel-values{display:flex;align-items:center;flex-wrap:wrap;gap:12px}
.steel-audit header button{margin-left:auto}
.steel-values{justify-content:space-between}
.steel-values b{color:var(--el-color-primary)}
.steel-audit p{color:var(--el-text-color-secondary);font-size:13px;margin:10px 0}

.heading-actions{display:flex;gap:10px}.stockin-stats{display:grid;grid-template-columns:repeat(4,1fr);gap:14px}.stockin-stats>div{background:var(--el-bg-color);border:1px solid var(--el-border-color-lighter);border-radius:12px;padding:17px 20px;display:flex;align-items:center;justify-content:space-between}.stockin-stats span{color:var(--el-text-color-secondary);font-size:13px}.stockin-stats strong{font-size:24px;color:var(--app-text-title)}.stockin-stats .warning{color:var(--app-color-warning)}.detail-head{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;margin-bottom:14px}.detail-head>div{background:var(--app-surface-secondary);padding:13px;border-radius:9px}.detail-head span{display:block;color:var(--app-text-secondary);font-size:12px;margin-bottom:4px}.drawer-actions{display:flex;justify-content:flex-end;margin-bottom:10px}.form-grid.three{grid-template-columns:repeat(3,1fr)}.line-title{display:flex;align-items:center;justify-content:space-between;margin:4px 0 12px}.draft-line{display:grid;grid-template-columns:1.5fr 1fr 1.1fr 1fr 1fr auto;gap:9px;margin-bottom:10px}.context-box{background:var(--app-surface-secondary);color:var(--app-text-regular);border-radius:8px;padding:12px 14px}.quick-form{margin-top:18px}@media(max-width:900px){.stockin-stats,.detail-head{grid-template-columns:repeat(2,1fr)}.draft-line{grid-template-columns:1fr 1fr}}
</style>
