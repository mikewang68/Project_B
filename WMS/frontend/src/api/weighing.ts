import { apiFetch } from './http'

export type WeighingModule = 'stockin' | 'stockout'

export interface WeighingTicket {
  sourceCode: string
  ticketNo: string
  vehicleRef: string
  measuredAt: string
  grossKg: number
  tareKg: number
  lineId: number
  locationCode: string
}

export interface WeighingPosting extends WeighingTicket {
  netTonnes: number
  operationCode: string
  confirmedAt: string
}

export interface OrderWeighing {
  authorizedSources: string[]
  postings: WeighingPosting[]
}

const endpoint = (module: WeighingModule, order: number) => `/api/v1/${module}/${order}/weighing`

export function loadOrderWeighing(module: WeighingModule, order: number): Promise<OrderWeighing> {
  return apiFetch(endpoint(module, order))
}

export async function confirmWeighing(module: WeighingModule, order: number, data: WeighingTicket): Promise<WeighingPosting> {
  const csrf = await apiFetch<{ headerName: string; token: string }>('/api/v1/auth/csrf')
  return apiFetch(endpoint(module, order), { method: 'POST', data, headers: { [csrf.headerName]: csrf.token } })
}
