import { useEffect, useState, useSyncExternalStore } from 'react';
import { Alert, Button, Descriptions, Drawer, Select, Space } from 'antd';
import { useSearchParams } from 'react-router-dom';
import WorkOrderConsultation from '../features/ai-assistant/WorkOrderConsultation';
import { tasks } from './routes';
import { getJournal, subscribe } from './journal';
import { workSummary } from './planning';
import { processConsultation } from './consultation';

function Consultation({ currentId }: { currentId: string | null }) {
  const { entries, revision } = useSyncExternalStore(subscribe, getJournal);
  const [selected, setSelected] = useState(currentId);
  const [, refresh] = useState(0);
  useEffect(() => {
    const timer = window.setInterval(() => refresh((v) => v + 1), 5000);
    return () => window.clearInterval(timer);
  }, []);
  if (revision < 0) return <Alert type="info" title="正在读取工单台账" />;
  const task =
    tasks.find((t) => t.id === selected) ??
    tasks.map((t) => workSummary(t, entries)).sort((a, b) => a.rank - b.rank)[0].task;
  const { order, where, instruction, assignment, assignmentLabel, help } = processConsultation(task, entries);
  return (
    <Space orientation="vertical" style={{ width: '100%' }} size="middle">
      <Select
        aria-label="咨询来源单"
        value={task.id}
        onChange={setSelected}
        style={{ width: '100%' }}
        options={tasks.map((t) => ({ value: t.id, label: t.id + ' · ' + t.route }))}
      />
      <Descriptions
        column={1}
        size="small"
        items={[
          { key: 's', label: '当前工序', children: where },
          { key: 'n', label: '办理建议', children: instruction },
          ...(assignment
            ? [
                { key: 'r', label: assignmentLabel, children: assignment.system + ' · ' + assignment.staff },
                { key: 'd', label: '子任务要求', children: assignment.duty },
                { key: 'm', label: '办理方式', children: assignment.method },
              ]
            : []),
        ]}
      />
      <WorkOrderConsultation key={task.id} order={order} processHelp={help} />
    </Space>
  );
}

export default function ProcessAssistant() {
  const [params] = useSearchParams();
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button type="primary" onClick={() => setOpen(true)}>
        AI 工艺助手
      </Button>
      <Drawer title="AI 工艺助手" open={open} onClose={() => setOpen(false)} size={560}>
        {open && <Consultation key={params.get('task')} currentId={params.get('task')} />}
      </Drawer>
    </>
  );
}
