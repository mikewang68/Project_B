import { describe, expect, it } from 'vitest'
import {
  NODE_STATUS_LABEL,
  onlineCount,
  toCloudLink,
  toDeviceCategories,
  toEdgeNode,
  toLocalEvents,
  toOpsEvents,
  toOpsInterfaces,
  toRecoverySteps,
} from './operations'
import type {
  BackendEdgeNode,
  BackendOpsDevice,
  BackendOpsEvent,
  BackendOpsInterface,
  BackendPendingEvent,
  BackendRecoveryPhase,
} from '@/api/operations'

function baseNode(over: Partial<BackendEdgeNode> = {}): BackendEdgeNode {
  return {
    id: 'EDGE-03',
    name: '3 号边缘节点 · 翻箱机区',
    area: '翻箱机区',
    ip: '10.24.1.13',
    status: 'ONLINE',
    cloudConnected: true,
    autonomyActive: false,
    lastHeartbeat: '2026-09-10T12:00:00+08:00',
    latencyMs: 57,
    cpuUsage: 44,
    memoryUsage: 58,
    diskUsage: 68,
    temperature: 28,
    queueDepth: 0,
    cachedEventCount: 1512,
    activeRuleVersion: 'v3.3',
    expectedRuleVersion: 'v3.3',
    activeFenceVersion: 'v3.3',
    expectedFenceVersion: 'v3.3',
    clockOffsetMs: 32,
    agentVersion: 'edge-agent 1.4.2',
    uptimeSec: 100,
    cacheParts: [],
    ...over,
  }
}

describe('operations adapter', () => {
  it('maps node status to centralized Chinese labels', () => {
    expect(NODE_STATUS_LABEL.ONLINE).toBe('正常')
    expect(NODE_STATUS_LABEL.DEGRADED).toBe('降级')
    expect(NODE_STATUS_LABEL.OFFLINE).toBe('离线')
    expect(NODE_STATUS_LABEL.RECOVERING).toBe('恢复中')
    expect(NODE_STATUS_LABEL.ERROR).toBe('异常')
  })

  it('maps online node: online=true, small clock offset hidden as normal', () => {
    const n = toEdgeNode(baseNode({ clockOffsetMs: 120 }))
    expect(n.online).toBe(true)
    expect(n.autonomy).toBe(false)
    expect(n.ruleVersion).toBe('v3.3')
    expect(n.platformVersion).toBe('v3.3')
    expect(n.timeOffsetMs).toBeNull()
    expect(n.lastHeartbeat).toBe('2026-09-10T12:00:00+08:00')
    expect(n).toMatchObject({ state: 'normal', statusLabel: '正常', cloudConnected: true, latencyMs: 57 })
    expect(n.currentIssue).toBe('缓存占用偏高')
  })

  it('maps offline autonomous node: frozen heartbeat, autonomy on, drift shown', () => {
    const n = toEdgeNode(baseNode({
      status: 'OFFLINE',
      cloudConnected: false,
      autonomyActive: true,
      activeRuleVersion: 'v3.2',
      clockOffsetMs: 2800,
      queueDepth: 3,
    }))
    expect(n.online).toBe(false)
    expect(n.autonomy).toBe(true)
    expect(n.timeOffsetMs).toBe(2800)
    expect(n.cacheEvents).toBe(3)
    expect(n.lastHeartbeat).toBe('2026-09-10T12:00:00+08:00')
    // 同时存在的异常全部列出，不只报第一条
    expect(n.currentIssue).toBe('云连接中断，边缘本地自治运行；时间偏差 2800ms；规则版本与平台不一致；缓存占用偏高')
  })

  it('maps RECOVERING node as online-ish with mismatch issue', () => {
    const n = toEdgeNode(baseNode({
      status: 'RECOVERING',
      cloudConnected: true,
      activeRuleVersion: 'v3.2',
      expectedRuleVersion: 'v3.3',
      clockOffsetMs: 120,
    }))
    expect(n.online).toBe(true)
    expect(n.currentIssue).toContain('云边链路恢复中；规则版本与平台不一致')
  })

  it('never claims a node is fine: reports ERROR / DEGRADED and reported errors, stays empty when nothing is recorded', () => {
    const issue = (over: Partial<BackendEdgeNode>) => toEdgeNode(baseNode({ diskUsage: 40, ...over })).currentIssue
    expect(issue({})).toBe('')
    expect(issue({ status: 'ERROR' })).toBe('节点状态异常')
    expect(toEdgeNode(baseNode({ status: 'ERROR' }))).toMatchObject({ online: false, state: 'fault', statusLabel: '异常' })
    expect(issue({ status: 'DEGRADED' })).toBe('节点状态降级')
    expect(issue({ lastError: 'disk io timeout' })).toBe('节点上报错误：disk io timeout')
    expect(issue({ cloudConnected: false, lastError: 'CLOUD_LINK_LOST' })).toBe('云连接中断')
  })

  it('warns only when a node shown as online has had no heartbeat for more than 5 minutes', () => {
    const readAt = new Date('2026-12-30T10:00:00+08:00')
    const warning = (over: Partial<BackendEdgeNode>) => toEdgeNode(baseNode(over), readAt).heartbeatWarning
    expect(warning({ lastHeartbeat: '2026-12-30T09:55:00+08:00' })).toBe('')
    expect(warning({ lastHeartbeat: '2026-12-30T09:54:59+08:00' })).toBe('心跳已 5 分 1 秒没有更新，在线状态可能不准')
    expect(warning({ lastHeartbeat: '2026-11-20T08:00:00+08:00', status: 'DEGRADED' })).toBe('心跳已 40 天 2 小时没有更新，在线状态可能不准')
    expect(warning({ lastHeartbeat: null })).toBe('没有心跳记录，在线状态可能不准')
    // 边缘时钟快于浏览器不算超时
    expect(warning({ lastHeartbeat: '2026-12-30T10:20:00+08:00' })).toBe('')
    // 已离线 / 已断开 / 异常的节点本来就不在线，不重复提醒
    const old = '2026-11-20T08:00:00+08:00'
    expect(warning({ lastHeartbeat: old, status: 'OFFLINE' })).toBe('')
    expect(warning({ lastHeartbeat: old, cloudConnected: false })).toBe('')
    expect(warning({ lastHeartbeat: old, status: 'ERROR' })).toBe('')
  })

  it('does not change the online state of an overdue node', () => {
    const fresh = toEdgeNode(baseNode({ lastHeartbeat: '2026-12-30T10:00:00+08:00' }), new Date('2026-12-30T10:00:00+08:00'))
    const overdue = toEdgeNode(baseNode({ lastHeartbeat: '2026-11-20T08:00:00+08:00' }), new Date('2026-12-30T10:00:00+08:00'))
    expect(overdue).toEqual({ ...fresh, lastHeartbeat: overdue.lastHeartbeat, heartbeatWarning: overdue.heartbeatWarning })
  })

  it('keeps unreported fields empty (the backend omits null fields)', () => {
    const { lastHeartbeat, latencyMs, cpuUsage, memoryUsage, diskUsage, clockOffsetMs, activeRuleVersion, ...rest } = baseNode()
    void [lastHeartbeat, latencyMs, cpuUsage, memoryUsage, diskUsage, clockOffsetMs, activeRuleVersion]
    expect(toEdgeNode(rest)).toMatchObject({
      lastHeartbeat: null, latencyMs: null, cpu: null, memory: null, storage: null, clockOffsetMs: null, timeOffsetMs: null,
      ruleVersion: '', currentIssue: '',
    })
  })

  it('groups flat devices into five categories and maps health state', () => {
    const devices: BackendOpsDevice[] = [
      { id: 'CAM-01', name: '摄像头 1', type: '摄像头', category: '视频感知', area: 'A', edgeNodeId: 'EDGE-01', status: 'online' },
      { id: 'CAM-02', name: '摄像头 2', type: '摄像头', category: '视频感知', area: 'A', edgeNodeId: 'EDGE-01', status: 'fault', issue: '无响应' },
      { id: 'PLC-01', name: 'PLC 1', type: 'PLC 控制器', category: '设备控制', area: 'A', edgeNodeId: 'EDGE-01', status: 'offline' },
    ]
    const cats = toDeviceCategories(devices)
    expect(cats.map((c) => c.kind)).toEqual(['摄像头', '雷达', '定位基站', 'PLC接口', '声光设备'])
    const cam = cats.find((c) => c.kind === '摄像头')!
    expect(cam.total).toBe(2)
    expect(cam.devices[0]!.state).toBe('normal')
    expect(cam.devices[1]!.state).toBe('fault')
    const plc = cats.find((c) => c.kind === 'PLC接口')!
    expect(plc.devices[0]!.state).toBe('offline')
    expect(onlineCount(cam.devices)).toBe(1)
  })

  it('maps interfaces with cloud-side flag (IF-PLC stays local)', () => {
    const list: BackendOpsInterface[] = [
      { id: 'IF-SCHED', name: '规则下发', type: '规则引擎', status: 'normal', latencyMs: 36, successRate: 99.98 },
      { id: 'IF-PLC', name: 'PLC 控制', type: '设备控制', status: 'normal', latencyMs: 31, successRate: 99.99 },
      { id: 'IF-TWIN', name: '孪生', type: '孪生', status: 'degraded', latencyMs: 136, successRate: 98.7 },
    ]
    const mapped = toOpsInterfaces(list)
    expect(mapped[0]!.cloudSide).toBe(true)
    expect(mapped[1]!.cloudSide).toBe(false)
    expect(mapped[2]!.state).toBe('degraded')
  })

  it('maps production live projected devices and disabled interfaces honestly', () => {
    const liveDevices: BackendOpsDevice[] = [
      { id: 'CAM-01', name: '1号球机', type: '摄像头', category: '视频感知', area: '龙门吊作业区', edgeNodeId: 'EDGE-01', status: 'degraded', issue: '画面质量降级' },
      { id: 'CRANE-01', name: '1号龙门吊', type: '防碰撞监视设备', category: '防碰撞监视', area: '龙门吊作业区', edgeNodeId: 'EDGE-01', status: 'online' },
      { id: 'EDGE-01', name: '边缘节点1', type: '边缘采集节点', category: '边缘监视', area: '龙门吊作业区', edgeNodeId: 'EDGE-01', status: 'online' },
    ]
    const cats = toDeviceCategories(liveDevices)
    expect(cats.map((c) => c.kind)).toContain('防碰撞监视')
    expect(cats.map((c) => c.kind)).toContain('边缘节点')
    const cam = cats.find((c) => c.kind === '摄像头')!
    expect(cam.devices[0]!.state).toBe('degraded')

    const liveInterfaces: BackendOpsInterface[] = [
      { id: 'IF-DB', name: 'openGauss 业务台账数据库', type: '数据底座', status: 'normal', latencyMs: 3, successRate: 100.0, lastCheck: '2026-12-29T12:00:00+08:00', message: '探针正常' },
      { id: 'IF-PSMS', name: 'PSMS 工艺只读与许可联锁对接', type: '外部联调', status: 'disabled', latencyMs: null, successRate: null, message: '未启用' },
    ]
    const mapped = toOpsInterfaces(liveInterfaces)
    expect(mapped[0]!.state).toBe('normal')
    expect(mapped[0]!.latencyMs).toBe(3)
    expect(mapped[1]!.state).toBe('disabled')
    expect(mapped[1]!.latencyMs).toBeNull()
    expect(mapped[1]!.successRate).toBeNull()
    expect(mapped[0]).toMatchObject({ lastCheck: '2026-12-29T12:00:00+08:00', message: '探针正常' })
    // 后端没给的检查时间和说明保持为空，不补“刚刚”
    expect(mapped[1]!.lastCheck).toBeNull()
    expect(toOpsInterfaces([{ id: 'IF-WMS', name: 'WMS', type: '外部联调', status: 'normal' }])[0]!.message).toBe('')
  })

  it('maps ops event levels by type (offline/fault/degraded/warning/info)', () => {
    const events: BackendOpsEvent[] = [
      { id: '1', time: '12:00:00', nodeId: 'EDGE-03', level: 'error', type: 'NODE_OFFLINE', text: '断网' },
      { id: '2', time: '12:01:00', nodeId: 'CAM-1', level: 'error', type: 'DEVICE_FAULT', text: '故障' },
      { id: '3', time: '12:02:00', nodeId: 'EDGE-03', level: 'warning', type: 'RULE_MISMATCH', text: '版本不一致' },
      { id: '4', time: '12:03:00', nodeId: 'EDGE-03', level: 'warning', type: 'LOCAL_JUDGEMENT', text: '本地判定' },
      { id: '5', time: '12:04:00', nodeId: 'EDGE-03', level: 'info', type: 'NODE_ONLINE', text: '上线' },
    ]
    const mapped = toOpsEvents(events)
    expect(mapped.map((e) => e.level)).toEqual(['offline', 'fault', 'degraded', 'warning', 'info'])
    expect(mapped[0]!.target).toBe('EDGE-03')
  })

  it('maps queue status to Chinese labels and prefers payload title', () => {
    const events: BackendPendingEvent[] = [
      {
        eventId: 'E1', edgeNodeId: 'EDGE-03', eventType: 'person-intrusion', businessKey: 'k1',
        edgeOccurredAt: '2026-09-10T12:00:00+08:00', receivedAt: '2026-09-10T12:00:00+08:00',
        idempotencyKey: 'idem-1', clockOffsetAtOccurrence: 2800, ruleVersionUsed: 'v3.2', risk: '紧急',
        payloadSummary: { title: '人员进入危险围栏' },
        localLinkage: { alarm: true, screen: true, localVoice: true, localLight: true, plcStop: 'success', actions: ['现场声光报警', '推送紧急防护告警通知（非停机指令），已记录本地 PLC 本体保护回执'] },
        status: 'PENDING', retryCount: 0,
      },
      {
        eventId: 'E2', edgeNodeId: 'EDGE-03', eventType: 'collision-risk', businessKey: 'k2',
        edgeOccurredAt: '2026-09-10T12:01:00+08:00', receivedAt: '2026-09-10T12:01:00+08:00',
        idempotencyKey: 'idem-2', clockOffsetAtOccurrence: 2800, ruleVersionUsed: 'v3.2', risk: '严重',
        payloadSummary: {},
        localLinkage: { alarm: true, screen: false, localVoice: true, localLight: true, plcStop: 'success', actions: [] },
        status: 'SYNCED', retryCount: 0, linkedAlertId: 'ALM-1',
      },
      {
        eventId: 'E3', edgeNodeId: 'EDGE-03', eventType: 'ppe-violation', businessKey: 'k3',
        edgeOccurredAt: '2026-09-10T12:02:00+08:00', receivedAt: '2026-09-10T12:02:00+08:00',
        idempotencyKey: 'idem-3', clockOffsetAtOccurrence: 2800, ruleVersionUsed: 'v3.2', risk: '预警',
        payloadSummary: {}, localLinkage: { alarm: false, screen: true, localVoice: true, localLight: false, plcStop: 'skipped', actions: [] },
        status: 'DUPLICATE', retryCount: 0,
      },
    ]
    const mapped = toLocalEvents(events)
    expect(mapped.map((e) => e.status)).toEqual(['待补传', '已补传', '重复'])
    expect(mapped[0]!.type).toBe('人员进入危险围栏')
    expect(mapped[1]!.type).toBe('设备距离风险')
    expect(mapped[0]!.localActions).toHaveLength(2)
    expect(mapped[0]!.dedupKey).toBe('idem-1')
    expect(mapped[0]!.alertId).toBeUndefined()
    expect(mapped[1]!.alertId).toBe('ALM-1')
  })

  it('maps failed replay back to pending-looking status for retry', () => {
    const mapped = toLocalEvents([{
      eventId: 'E', edgeNodeId: 'EDGE-03', eventType: 'person-intrusion', businessKey: 'k',
      edgeOccurredAt: '2026-09-10T12:00:00+08:00', receivedAt: '2026-09-10T12:00:00+08:00',
      idempotencyKey: 'i', clockOffsetAtOccurrence: 0, ruleVersionUsed: 'v3.2', risk: '严重',
      payloadSummary: {}, localLinkage: { alarm: true, screen: true, localVoice: true, localLight: true, plcStop: 'success', actions: [] },
      status: 'FAILED', retryCount: 1, lastError: 'PLATFORM_TEMPORARILY_UNAVAILABLE',
    }])
    expect(mapped[0]!.status).toBe('待补传')
  })

  it('maps recovery phases to step states', () => {
    const phases: BackendRecoveryPhase[] = [
      { key: 'CONNECTIVITY', label: '恢复连接', status: 'DONE', message: '云边链路已恢复' },
      { key: 'CLOCK_RECONCILIATION', label: '时间对账', status: 'BLOCKED', message: '偏差 2800ms' },
      { key: 'RULE_RECONCILIATION', label: '规则版本对账', status: 'WAIT' },
      { key: 'EVENT_REPLAY', label: '缓存事件补传', status: 'RUNNING' },
      { key: 'FINAL_CHECK', label: '最终检查', status: 'FAILED' },
    ]
    const steps = toRecoverySteps(phases)
    expect(steps.map((s) => s.state)).toEqual(['done', 'fail', 'wait', 'running', 'fail'])
    expect(steps[1]!.detail).toBe('偏差 2800ms')
    expect(toRecoverySteps(undefined)).toEqual([])
  })

  it('maps backend cloud link states', () => {
    expect(toCloudLink('disconnected')).toBe('disconnected')
    expect(toCloudLink('recovering')).toBe('recovering')
    expect(toCloudLink('link-error')).toBe('link-error')
    expect(toCloudLink('online')).toBe('online')
    expect(toCloudLink(undefined)).toBe('online')
  })
})
