import { apiFetch } from './http'

export interface StockinLine {
  id:number; lineNo:number; goodCode:string; goodName:string; barcode:string; plannedQty:number; receivedQty:number
  remainingQty:number; preferredLocationCode?:string; supplierCode:string; qualityType:string; productDate?:string
  expireDate?:string; batchCode:string; unitPrice:number; remark?:string
}
export interface StockinOrderSummary {
  id:number; orderCode:string; externalOrderCode?:string; inboundType:string; source:string; state:string
  partnerCode?:string; partnerName?:string; plannedDate?:string; plannedQty:number; receivedQty:number
  totalAmount:number; createdAt:string; finishedAt?:string
}
export interface StockinOrderDetail extends StockinOrderSummary { relatedOrderCode?:string; remark?:string; lines:StockinLine[] }
export interface StockinReceipt {
  id:number; operationCode:string; lineNo:number; goodCode:string; goodName:string; locationCode:string
  quantity:number; batchCode:string; qualityType:string; lpn:string; serialCount:number; operatorName:string
  remark?:string; createdAt:string
}
export interface ReceiveResult { operationCode:string; order:StockinOrderDetail; receiptCount:number; receivedQuantity:number }

async function mutate<T>(path:string,data:unknown):Promise<T>{
  const csrf=await apiFetch<{headerName:string;token:string}>('/api/v1/auth/csrf')
  return apiFetch(path,{method:'POST',data,headers:{[csrf.headerName]:csrf.token}})
}
export const listStockinOrders=():Promise<StockinOrderSummary[]>=>apiFetch('/api/v1/stockin')
export const getStockinOrder=(id:number):Promise<StockinOrderDetail>=>apiFetch(`/api/v1/stockin/${id}`)
export const listStockinReceipts=(id:number):Promise<StockinReceipt[]>=>apiFetch(`/api/v1/stockin/${id}/receipts`)
export const createStockinOrder=(data:unknown):Promise<StockinOrderDetail>=>mutate('/api/v1/stockin',data)
export const receiveStockin=(id:number,data:unknown):Promise<ReceiveResult>=>mutate(`/api/v1/stockin/${id}/receipts`,data)
export const completeStockin=(id:number,data:unknown):Promise<StockinOrderDetail>=>mutate(`/api/v1/stockin/${id}/complete`,data)
export const cancelStockin=(id:number,data:unknown):Promise<StockinOrderDetail>=>mutate(`/api/v1/stockin/${id}/cancel`,data)
export const quickStockin=(data:unknown):Promise<ReceiveResult>=>mutate('/api/v1/stockin/quick',data)


export interface DeviceReceiptPosting {
  eventId: string
  operationCode: string
  scaleEventId: string | null
}
export interface DeviceReceiptPreview {
  eventId: string
  label: string
  reviewReason: string | null
  matches: StockinLine[]
  scale: { eventId: string; grossKg: number; tareKg: number; netTonnes: number } | null
  posting: DeviceReceiptPosting | null
}

export interface DeviceInboundCandidate {
  orderId: number; orderCode: string; lineId: number; lineNo: number
  goodName: string; unit: string; batchCode: string; remainingQty: number; preferredLocationCode: string | null
}
export interface DeviceInboundItem {
  eventId: string; label: string | null; observedAt: string
  status: 'WAITING_MATCH' | 'WAITING_CONFIRMATION' | 'RECEIVED' | 'REVIEW'
  reason: string | null; candidates: DeviceInboundCandidate[]; scale: DeviceReceiptPreview['scale']
  orderId: number | null; orderCode: string | null; operationCode: string | null
}
export interface DeviceInboundPage { deviceId: string | null; items: DeviceInboundItem[]; hasMore: boolean }

export const listDeviceInbound = (page: number, signal: AbortSignal): Promise<DeviceInboundPage> =>
  apiFetch('/api/v1/stockin/device-scans', { params: { page }, signal })
export const listDeviceScans = (orderId: number): Promise<DeviceReceiptPreview[]> =>
  apiFetch('/api/v1/stockin/' + orderId + '/device-scan/recent')
export const confirmDeviceScan = (orderId: number, data: {
  eventId: string; lineId: number; locationCode: string
}): Promise<DeviceReceiptPosting> => mutate('/api/v1/stockin/' + orderId + '/device-scan', data)
