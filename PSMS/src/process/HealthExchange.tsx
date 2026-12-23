import { useState } from 'react';
import { Alert, Button, Card, Input, Space, Tag } from 'antd';
import { syncJournal } from './journal';
import type { State, Task, Entry } from './workflow';

export function HealthExchange({ task, state, entries }: { task: Task; state: State; entries: Entry[] }) {
  const [device, setDevice] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function run(action: 'availability' | 'performance' | 'recheck', eventId?: string) {
    setBusy(true);
    setError('');
    try {
      await syncJournal({
        ehms: { task: task.id, action, eventId, device: device.trim() || state.facts.设备编号 || undefined },
      });
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const logs = state.history.filter((e) => e.ehms);
  const inbox = entries.filter((e) => !e.task && e.ehms);
  const last = logs.filter((e) => e.ehms?.check).at(-1);
  return (
    <Card size="small" title="设备健康核验" extra={<Tag>派发前重新查询</Tag>}>
      <Space orientation="vertical" style={{ width: '100%' }}>
        {state.active && (
          <Space wrap>
            <Input
              aria-label="工艺设备编号"
              placeholder="工艺设备编号"
              value={device || state.facts.设备编号 || ''}
              onChange={(e) => setDevice(e.target.value)}
            />
            <Button loading={busy} onClick={() => run('availability')}>
              查询设备状态
            </Button>
            {state.held && (
              <Button disabled={busy} onClick={() => run('recheck')}>
                复查设备故障
              </Button>
            )}
          </Space>
        )}
        {error && <Alert type="error" title={error} />}
        {last && !error && (
          <span>
            历史核对 · {last.ehms?.device} · {last.time} · 当时在线、空闲、无故障、无限制
          </span>
        )}
        {logs.map((e, i) => {
          const h = e.ehms!,
            p = h.report,
            n = h.notice;
          if (p && !h.receiptId) {
            const ack = logs.find((a) => a.ehms?.receiptId && a.ehms.report?.eventId === p.eventId);
            return (
              <Space wrap key={i}>
                <span>
                  {e.code} · {p.eventId} · {p.quantity} {p.unit}
                </span>
                {ack ? (
                  <Tag color="blue">接收号 {ack.ehms!.receiptId}</Tag>
                ) : (
                  <Button disabled={busy} onClick={() => run('performance', p.eventId)}>
                    提交设备实绩
                  </Button>
                )}
              </Space>
            );
          }
          if (n) {
            const pending =
              n.kind === 'review' &&
              (n.conclusion === 'PENDING_REVIEW' ||
                !n.validUntil ||
                Date.parse(n.validUntil) <= Date.now() ||
                Date.parse(n.validUntil) <= Date.parse(n.occurredAt) ||
                !n.evidenceRefs.length);
            return (
              <Alert
                key={i}
                type="warning"
                title={(pending ? n.assetCode + ' · 待核查' : e.note) + ' · ' + n.eventId}
                description={
                  '依据 ' +
                  (n.evidenceRefs.join('、') || '待核对') +
                  ' · 有效期 ' +
                  (n.validUntil || '待核对') +
                  (pending ? ' · 原始结论 ' + n.conclusion : '')
                }
              />
            );
          }
          if (h.recheck && !h.check)
            return (
              <div key={i}>
                {h.recheck.map((r) => (
                  <div key={r.faultId}>
                    <strong>
                      {Date.parse(r.validUntil) > Date.now() ? e.note : '历史复查已过期，请重新复查'}
                    </strong>
                    <div>
                      故障 {r.faultId} · 维修单 {r.workOrderNo} · 签核 {r.authorizationRef} · 截止 {r.validUntil}
                    </div>
                    <details>
                      <summary>复测记录（{r.retests.length}）</summary>
                      {r.retests.map((v) => (
                        <div key={v.retestId}>
                          {v.pointCode} · {v.retestId} · {v.testedAt} · {v.passed ? '通过' : '未通过'}
                          {r.selected?.some((p) => p.retestId === v.retestId) ? ' · 本次核对' : ''}
                        </div>
                      ))}
                    </details>
                  </div>
                ))}
              </div>
            );
          return null;
        })}
        {inbox.length > 0 && (
          <details>
            <summary>未匹配及冲突收件（{inbox.length}）</summary>
            {inbox.map((e, i) => (
              <div key={i}>
                {e.time} · {e.note} · {e.ehms?.notice?.eventId}
              </div>
            ))}
          </details>
        )}
      </Space>
    </Card>
  );
}
