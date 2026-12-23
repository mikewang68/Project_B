import type { State } from './workflow';
import type { Data } from './routes';
import { safety } from './catalog';

export type SafetyCommand = {
  task: string;
  action: 'enable' | 'disable' | 'request' | 'lookup' | 'review' | 'reviews' | 'inspection' | 'retry';
  params?: Data;
};
export type Binding = {
  template: string;
  station: string;
  deviceId: string;
  areaCode: string;
  workPosition: string;
  handover?: string;
  destination?: string;
};
export type Permit = {
  permitId: string;
  permitRevision: number;
  requestId: string;
  taskVersion: number;
  action: string;
  stage: string;
  validUntil: string;
  assessedAt: string;
  verifierRole: string;
  evidenceRefs: string[];
  risk: string;
  fences: string[];
};
export type SafetyState = {
  binding?: Binding;
  enabled?: boolean;
  permit?: Permit;
  revokedAt?: string;
  reviewed?: boolean;
  reviewUntil?: string;
  reviewRequestId?: string;
  missing?: boolean;
  indoor?: boolean;
  revokedEvent?: string;
  status?: string;
  reason?: string;
  error?: string;
  pending?: { action: 'request' | 'review' | 'enable' | 'disable'; body: Record<string, unknown> };
  reviewId?: string;
  revokedId?: string;
};
export const latestSafety = (s: State) => s.history.filter((e) => e.scs).at(-1)?.scs;
export const handover = (s: State) => s.current?.title === '库内桥机接手';
export const safetyNode = (s: State) => s.current?.system === safety || handover(s);
export const reviewed = (x: SafetyState) => !!x.reviewed && Date.parse(x.reviewUntil || '') > Date.now();
export const needsCheck = (s: State, action: string) =>
  (safetyNode(s) && ['协同回执', '补记原结果'].includes(action)) ||
  (s.current?.page === 'devices' &&
    s.current.dispatch &&
    ['派发子任务', '子系统接单', '设备运行'].includes(action)) ||
  (action === '复核恢复' && !!(s.facts.许可号 || latestSafety(s)?.permit || latestSafety(s)?.revokedAt));
export function safetyFields(s: State, action: string): Data {
  if (!needsCheck(s, action)) return {};
  const x = latestSafety(s);
  const p = x?.permit;
  if (
    !p ||
    !x.enabled ||
    x.error ||
    x.pending ||
    x.revokedAt ||
    x.status !== 'VALID' ||
    Date.parse(p.validUntil) <= Date.now()
  )
    return {};
  if (action === '派发子任务' || action === '设备运行')
    return { 设备编号: x.binding!.deviceId, ...(action === '派发子任务' ? { 许可号: p.permitId } : {}) };
  if (action === '子系统接单') return {};
  const station = x.binding!.station;
  if (handover(s) && action !== '复核恢复') return {};
  if (action === '复核恢复')
    return s.facts.许可号
      ? {
          许可号: p.permitId,
          许可状态: '有效',
          许可到期: p.validUntil,
          许可区域: s.facts.许可区域 || station,
          清场结论: '通过',
        }
      : {};
  const receipt = {
    来源事件号: p.requestId + '-' + s.current!.title,
    发生时间: p.assessedAt,
    原始凭据: p.evidenceRefs[0],
    核验人: p.verifierRole,
  };
  return s.current!.title === '区域清场'
    ? { ...receipt, 作业区域: station, 清场范围: p.fences.join('、'), 核验岗位: p.verifierRole, 清场结论: '通过' }
    : {
        ...receipt,
        关联工单: s.facts.关联工单,
        许可号: p.permitId,
        许可到期: p.validUntil,
        许可状态: '有效',
        许可区域: station,
      };
}
