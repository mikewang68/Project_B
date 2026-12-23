import { supported, issueBlocked } from './exchange';
import { warehouseEvidence } from './warehouse';
import { isLoad, isMachine, progress, round, type State, type Entry } from './workflow';
import { choices, lastPosition, numeric, oldLine, operations, original, times } from './actions';
import { flows } from './catalog';
import { type Data, type Task, tasks, sameLine } from './routes';

export type Request = { task: string; index: number; node: number; action: string; system: string; data: Data };
function assert(ok: unknown, message: string): asserts ok {
  if (!ok) throw Error(message);
}
const time = () => new Date().toISOString();
export function receive(t: Task, entries: Entry[]): Entry[] {
  const prior = tasks.find((x) => sameLine(t.info, x.info) && !progress(x, entries).closed);
  const e = { task: t.id, time: time(), index: 0, system: t.info.来源系统 };
  if (!prior) return [{ ...e, action: '接收原单', note: '待受理 · ' + t.detail }];
  const s = progress(prior, entries);
  assert(!s.pendingChange && !oldLine(prior, entries), '该明细尚有未回复的变更，请先完成核对');
  const note =
    (+prior.info.版本 >= +t.info.版本 ? '同版冲突或旧版本' : '上游改撤') +
    ' · 待核对 ' +
    prior.id +
    '，已完成 ' +
    s.amount +
    prior.unit;
  return [
    { ...e, action: '待核对', note, origin: prior.id },
    { ...e, task: prior.id, index: s.index, action: '核对变更', note, origin: t.id },
  ];
}
function fail(e: Entry, s: State, why: string, entries: Entry[]) {
  e.incident = 'YC-' + e.task + '-' + (entries.length + 1);
  e.fault = why;
  e.note = why + ' · ' + e.note;
  e.data!.最后位置 = lastPosition(s);
  e.data!.影响对象 ||= s.facts.车牌 || s.facts.车厢 || e.task;
  e.data!.责任岗位 ||= tasks.find((t) => t.id === e.task)?.steps[s.index]?.role || '工艺核实岗';
  e.data!.影响范围 =
    tasks
      .find((t) => t.id === e.task)
      ?.steps.slice(s.index)
      .map((v) => v.title)
      .join(' → ') || '结果反馈';
  return [e];
}
// 一个现场事件只登记一次。按已确认的设备、区域或库位关联其他在途明细。
function affected(t: Task, s: State, e: Entry, why: string, entries: Entry[]) {
  const rows = fail(e, s, why, entries);
  const data = e.data!;
  const slots = (data.影响库位 || '')
    .split(/[、，,]/)
    .map((x) => x.trim())
    .filter(Boolean);
  for (const task of tasks) {
    if (task.id === t.id) continue;
    const other = progress(task, entries);
    if (!other.active || other.held || other.remaining === 0) continue;
    const matchAsset = e.action === '故障通知' && other.facts.设备编号 === data.设备编号;
    const matchSlot =
      e.action === '巡检登记' &&
      other.matched.some((r) =>
        [r.data!.货位, r.data!.筒仓, r.data!.库位, r.data!.库位 && r.data!.库位 + '号库位 / ' + r.data!.货位].some(
          (item) => item && slots.includes(item),
        ),
      );
    const matchArea = why === '侵入告警' && s.facts.许可区域 && other.facts.许可区域 === s.facts.许可区域;
    if (!matchAsset && !matchSlot && !matchArea) continue;
    const linked: Entry = {
      ...e,
      task: task.id,
      index: other.index,
      node: other.received,
      action: '关联异常',
      origin: t.id,
      data: {
        原事件号: data.来源事件号,
        原始凭据: data.原始凭据,
        发生时间: data.发生时间,
        原指令: original(other),
      },
      note: '关联 ' + t.id + ' · ' + data.来源事件号,
    };
    rows.push(...fail(linked, other, why, entries));
  }
  return rows;
}
export function netWeight(s: State) {
  const weight = (code: string) => {
    const d = s.history.find((e) => e.code === code && !e.fault && e.advance)?.data;
    return d ? Number(d.重量) / (d.称重单位 === '千克' ? 1000 : 1) : NaN;
  };
  return round(weight('满车复磅') - weight('空车过磅'));
}
function discrepancy(t: Task, s: State, e: Entry, entries: Entry[]) {
  const d = e.data!,
    f = s.facts,
    title = e.code!;
  const matching = e.action === '仓储确认';
  const expected: Data = {
    ...f,
    单位: t.unit,
    关联工单: t.id,
    原卸车单: t.info.原单号,
    许可区域: f.作业区域 || f.目标工位,
    吊具: f.钢种 === '卷材' ? 'C型吊具' : '磁吸吊具',
  };
  for (const key of [
    '关联工单',
    '原卸车单',
    '车组',
    '车厢',
    '股道',
    '箱号',
    '车牌',
    '料种',
    '批次',
    '件料',
    '规格',
    '钢种',
    '单位',
    '出库单',
    '明细号',
    '许可区域',
    '吊具',
    '正式调车单',
    '转接区',
  ]) {
    if (
      d[key] &&
      expected[key] &&
      d[key] !== expected[key] &&
      !(key === '股道' && ['摘挂与编组', '空车发送或返回'].includes(title))
    )
      return key + '不符';
  }
  for (const key of Object.keys(d)) {
    if (choices[key]?.[0] === '通过' && d[key] !== '通过') return key + '未通过';
  }
  if (matching) {
    if (d.线路状态 === '不可用') return '线路或工位不可用';
    if (!s.exchange && +d.可用量 < +d.分配量) return '无可用仓或可拣量不足';
    if (s.matched.some((r) => r.data!.货位 === d.货位 || r.data!.确认号 === d.确认号))
      return '重复分配或确认号冲突';
    if (s.matched.length && f.目标工位 !== d.目标工位) return '装货工位不一致';
  }
  if (title === '区域清场' && d.作业区域 !== f.目标工位) return '清场区域与工位不符';
  if (title === '发送工位与引导确认' && d.目标工位 !== f.目标工位) return '引导工位与确认工位不符';
  if (d.许可状态 && d.许可状态 !== '有效') return '许可' + d.许可状态;
  if (d.除尘状态 === '未就绪') return '除尘未就绪';
  if (d.受理结果 && d.受理结果 !== '受理') return '仓储' + d.受理结果;
  if (
    title === '设备可用状态' &&
    ['在线状态', '故障状态', '占用状态', '检修限制', '数据质量'].some((k) => d[k] !== choices[k][0])
  )
    return '设备故障或状态不可用';
  if (d.筒仓 && !matching && d.筒仓 !== f.筒仓) return '筒仓不符';
  if (d.实际位置 === '未知' || d.实际位置 === '不明') return '位置不明';
  if ((title === '进入装货工位' && d.实际位置 !== f.目标工位) || (title === '仓储实收' && d.实际位置 !== f.货位))
    return '实际位置不符';
  if (isMachine(s.current) && d.实际位置 && d.实际位置 !== s.sent?.data?.目的地) return '实际落位与指令目的地不符';
  if (title === '桥机取货与摆放' && d.货位 !== s.sent?.data?.起点) return '取货位不符';
  if (title === '空车发送或返回' && d.实际车组 !== f.实际车组) return '编组变化待核实';
  if (d.重量 && +d.重量 <= 0) return '磅单重量无效';
  if (d.磅单号 && s.history.some((r) => r.advance && r.data?.磅单号 === d.磅单号)) return '空满磅单号重复';
  if (title === '计量确认') {
    const net = netWeight(s);
    d.原磅净重 = String(net);
    d.实装差额 = String(round(+d.计量净重 - s.amount));
    if (
      !Number.isFinite(net) ||
      net <= 0 ||
      d.差异结论 === '待复核' ||
      ((net !== +d.计量净重 || +d.实装差额 !== 0) && d.差异结论 !== '已复核确认')
    )
      return '计量差异待复核';
    if (d.差异结论 === '已复核确认')
      assert(
        s.history.some((r) => r.fault === '计量差异待复核' && r.index === e.index),
        '请先登记差异并取得复核结论',
      );
  }
  if (d.记账凭据) {
    if (d.出库单 && d.出库单 !== d.仓储单号) return '出库单与记账单不符';
    const prev = entries.find((r) => r.advance && r.data?.仓储单号 === d.仓储单号 && r.data?.记账行 === d.记账行);
    if (prev) return '仓储记账行冲突';
  }
  if (title === '仓储实发' && s.exchange) {
    if (!s.loaded.length || s.loaded.some((r) => r.data?.货位 !== d.货位) || s.amount !== +d.数量)
      return '实发累计与本单货位、装车量不符';
    d.装车事件 = s.loaded.map((e) => e.data?.来源事件号).join(',');
  } else if (title === '仓储实发') {
    const line = s.loaded.find(
      (r) =>
        r.data?.货位 === d.货位 &&
        r.quantity === +d.数量 &&
        !s.books.some((b) => b.data?.装车事件 === r.data?.来源事件号),
    );
    if (!line) return '实发行与装车明细不符';
    d.装车事件 = line.data!.来源事件号;
  } else if (d.数量 || d.实装量) {
    const target = isLoad(s.current)
      ? Number(s.sent?.data?.授权量)
      : title === '库外门机交出'
        ? s.remaining
        : t.quantity;
    const q = Number(d.数量 || d.实装量);
    if (q > 0 && q < target && isLoad(s.current) && e.action === '补记原结果' && s.alarm === undefined) {
      const difference = s.history
        .filter((r) => r.index === e.index && r.node === e.node && r.fault === '短装或实收实发不足')
        .at(-1);
      if (
        difference &&
        Number(difference.data?.实装量 || difference.data?.数量) === q &&
        difference.data?.原指令 === d.原指令
      )
        return '';
    }
    if (q !== target) return q > target ? '多装或实收实发超量' : '短装或实收实发不足';
  }
  return '';
}
function sameData(a: Data, b: Data) {
  return Object.keys(a).every((k) => a[k] === b[k]);
}
export function decide(t: Task, entries: Entry[], req: Request): Entry[] {
  const s = progress(t, entries),
    f = s.facts,
    n = s.current;
  const { action, index, node, system } = req;
  const d = { ...req.data };
  const eventSystem = ['暂停核查', '迟到事件', '追加更正'].includes(action) ? d.来源系统 : system;
  const e: Entry = {
    task: t.id,
    index,
    node,
    action,
    system: eventSystem,
    time: time(),
    data: d,
    note: action,
    voucher: d.原始凭据,
    operator: d.核验人,
  };
  assert(req.task === t.id, '工单号不符');
  if (['协同回执', '补记原结果', '仓储确认'].includes(action)) {
    for (const [field, value] of Object.entries(warehouseEvidence(s)))
      assert(d[field] === value, field === '转接区' ? '转接区与本次仓储模拟跨位不符' : '请使用仓储原始回执，不能改写' + field);
  }
  if (d.来源事件号) {
    const prior = entries.find((r) => r.system === eventSystem && r.data?.来源事件号 === d.来源事件号);
    if (prior) {
      if (
        prior.task === e.task &&
        prior.index === index &&
        prior.node === node &&
        prior.action === action &&
        sameData(d, prior.data!)
      )
        return [];
      assert(!s.held && !s.closed, '原事件已记录，请在核查后更正');
      e.origin = prior.task;
      d.原凭据 = prior.voucher || '';
      e.index = s.index;
      e.node = s.received;
      return fail(e, s, '同来源事件内容冲突', entries);
    }
  }
  if (
    d.记账凭据 &&
    entries.some(
      (r) =>
        r.task === t.id &&
        r.advance &&
        r.data?.记账凭据 === d.记账凭据 &&
        r.data.仓储单号 === d.仓储单号 &&
        r.data.记账行 === d.记账行 &&
        Object.keys(d)
          .filter((k) => !['来源事件号', '发生时间', '核验人', '原始凭据'].includes(k))
          .every((k) => d[k] === r.data![k]),
    )
  )
    return [];
  assert(s.index === index && s.received === node, '工序已变化，请查看最新记录');
  const op = operations(t, entries, s).find((a) => a.action === action && a.system === system);
  assert(op, s.expiry || '请先核对当前工序、前置条件及异常状态');
  assert(
    Object.keys(d).every((k) => op.fields.includes(k)),
    '含无关字段，请刷新后再提交',
  );
  for (const field of op.fields) {
    const v = d[field];
    assert(v?.trim(), '请填写' + field);
    if (choices[field]) assert(choices[field].includes(v), '请核对' + field);
    if (numeric.includes(field))
      assert(
        Number.isFinite(+v) &&
          +v >= 0 &&
          round(+v) === +v &&
          (!['分配量', '数量', '授权量', '已完成量', '剩余量'].includes(field) ||
            t.unit === '吨' ||
            Number.isInteger(+v)),
        '请核对' + field + '的数值和单位',
      );
    if (times.includes(field)) {
      const ms = Date.parse(v);
      assert(Number.isFinite(ms) && (!field.endsWith('到期') || ms > Date.now()), field + '无效或已过期');
      if (field === '采集时间' || field === '发生时间')
        assert(ms <= Date.now() + 1000, field + '不能晚于接收时间');
    }
  }
  e.note =
    op.label +
    ' · ' +
    Object.entries(d)
      .map(([k, v]) => k + ' ' + v)
      .join(' · ');
  if (s.expiry) {
    const hold = fail(
      { ...e, data: {}, action: '暂停核查', note: s.expiry, system: '工艺管理系统', voucher: undefined },
      s,
      s.expiry,
      entries,
    );
    return [...hold, ...decide(t, [...entries, ...hold], req)];
  }
  if (!s.accepted) {
    const prior = oldLine(t, entries);
    if (t.wms?.exchangeWarehouse && supported(t) && ['受理任务', '受理变更'].includes(action))
      e.exchangeWarehouse = t.wms.exchangeWarehouse;
    if (!prior) return [e];
    const ps = progress(prior, entries);
    assert(+d.已完成量 === ps.amount, '已完成范围与原工单不符');
    const reject = action === '拒绝任务',
      cancel = action === '确认撤销';
    if (!reject) {
      assert(
        !ps.exchange?.pending &&
          !ps.exchange?.order?.wmsOrderCode &&
          !['BOUND', 'HELD'].includes(ps.exchange?.hold?.state || ''),
        '仓储预留或出库指令未结清，请先核对原单',
      );
      assert(
        !ps.wms || ps.wms.status === 'REJECTED',
        '仓储任务已派发。当前仓储接口不支持直接改撤，须先与仓储核对原单。',
      );
      assert(!ps.held && !ps.finished && !ps.sent, '原单存在挂起、在途指令或已归档，请先拒绝本次变更并核实原单');
      assert(
        cancel || (t.quantity > ps.amount && (!ps.amount || prior.unit === t.unit)),
        '新计划必须覆盖已完成量，核对变更单位或撤销剩余量',
      );
      if (!cancel) e.quantity = ps.amount;
    }
    e.origin = prior.id;
    return [
      e,
      {
        task: prior.id,
        index: ps.index,
        origin: t.id,
        time: e.time,
        action: reject ? '保留原单' : cancel ? '已撤销' : '已被替代',
        note: t.id + ' · ' + e.note,
      },
    ];
  }
  if (action === '派发仓储入库' || action === '重试仓储派发') return [e];
  if (action === '暂停核查') assert(d.原指令 === original(s), '请核对原指令或原单号');
  if (action === '追加更正')
    assert(
      s.history.some((r) => r.data?.来源事件号 === d.原事件号 && r.system === eventSystem),
      '未匹配到同来源原事件',
    );
  if (['追加更正', '迟到事件'].includes(action)) return [e];
  if (action === '巡检登记') return d.巡检结论 === '需整改' ? affected(t, s, e, '巡检隐患', entries) : [e];
  if (action === '故障通知' || action === '暂停核查') {
    if (action === '故障通知') d.接收结果 = '已接收，待核查';
    if (d.异常类型 === '侵入告警' || d.异常类型 === '许可撤销') d.原许可 = f.许可号 || '尚未取得';
    return affected(t, s, e, d.异常类型 || '设备故障', entries);
  }
  if (action === '绑定车牌') return [e];
  e.incident = s.alarm?.incident;
  if (action === '查询原单' || action === '处置确认') {
    if (action === '查询原单') assert(d.原指令 === original(s), '请按原指令查询');
    return [e];
  }
  if (action === '重新匹配') {
    assert(+d.已完成量 === s.amount && d.原确认号 === f.确认号, '请核对原申请及已完成量');
    d.原指令 = original(s);
    return [e];
  }
  if (action === '复核恢复') {
    if (s.exchange)
      assert(
        !issueBlocked(s.exchange) &&
          !s.exchange.pending &&
          !s.exchange.error &&
          (!s.matched.length || s.exchange.hold?.state === 'BOUND'),
        '请先复查仓储异常和预留状态',
      );
    assert(!s.rematch, '请先补齐剩余数量的仓储预留');
    assert(
      d.原指令 === original(s) &&
        d.原指令状态 !== '结果未知' &&
        !['未知', '不明', '待现场核实'].includes(d.实物位置),
      '原指令或位置尚未核实',
    );
    assert(
      +d.已完成量 === s.amount && +d.剩余量 === s.remaining && +d.授权量 === s.remaining,
      '只能恢复该明细已核实的剩余范围',
    );
    if (d.转接区)
      assert(d.转接区 === f.转接区 && d.件料 === f.件料 && d.实物位置 === f.转接区, '请先核对转接区件料位置');
    if (d.确认号)
      assert(
        d.确认号 === f.确认号 && s.matched.every((r) => Date.parse(r.data!.预留到期) > Date.now()),
        '预留失效，请先在异常处置改配剩余量',
      );
    if (d.许可号)
      assert(
        d.许可状态 === '有效' &&
          d.清场结论 === '通过' &&
          d.许可区域 === f.许可区域 &&
          (!/许可|侵入/.test(s.alarm?.fault || '') || d.许可号 !== f.许可号),
        '请核对区域清场并取得当前有效许可',
      );
    if (d.设备编号) assert(d.设备编号 === f.设备编号 && d.数据质量 === '有效', '需提供原设备有效复测证据');
    if (d.恢复方式 === '补记原结果')
      assert(n && (!n.dispatch || s.sent) && d.原指令状态 === '已完成', '补记必须关联已完成的原指令或单行');
    else assert(d.原指令状态 !== '已完成', '已完成的动作只能补记，禁止重复派发');
    e.restart = d.恢复方式 === '重派剩余量';
    if (e.restart)
      assert(
        (s.sent || s.history.some((r) => r.action === '重新匹配' && r.incident === s.alarm?.incident)) &&
          s.remaining > 0,
        '没有可重派的剩余指令',
      );
    d.恢复前 = '挂起';
    d.恢复后 = d.恢复方式;
    return [e];
  }
  if (action === '反馈并归档') {
    assert(!n && s.amount === t.quantity, '请先完成各行实绩核对');
    Object.assign(d, {
      原单号: f.原单号,
      明细号: f.明细号,
      实际数量: String(s.amount),
      单位: t.unit,
      实际去向: f.实际去向 || f.实际位置,
      正式调车单: f.正式调车单 || '',
      原车厢: f.车厢 || '',
      实际车组: f.实际车组 || '',
      状态: '已核对',
      交回时间: s.history.find((r) => r.advance && r.code === '空车发送或返回')?.data?.发生时间 || '',
      交回凭据: s.history.find((r) => r.advance && r.code === '空车发送或返回')?.voucher || '',
    });
    return [e];
  }
  assert(n, '请核对当前工序');
  if (action === '派发子任务') {
    assert(
      !entries.some((r) => r.action === action && r.data?.指令号 === d.指令号),
      '指令号已使用，请关联原单或填写新指令号',
    );
    if (isMachine(n)) {
      const dest =
        n.title === '库外门机交出'
          ? f.转接区
          : n.title === '桥机实际入库'
            ? f.货位
            : n.title === '翻箱卸料入仓'
              ? f.筒仓
              : f.目标工位;
      assert(f.许可号 && d.许可号 === f.许可号 && d.目的地 === dest, '请核对当前许可及指令目的地 ' + dest);
      const limit = t.template === 'FY-1204' ? s.available.find((r) => r.slot === d.起点)?.left : s.remaining;
      assert(limit && +d.授权量 > 0 && +d.授权量 <= limit, '指令只能覆盖该货位已确认的剩余量');
      if (!isLoad(n)) assert(+d.授权量 === s.remaining, '前序吊运量需与本次明细一致');
      if (n.title === '桥机实际入库') assert(d.起点 === f.转接区, '请核对转接区');
      if (n.title === '门机吊箱落位') Object.assign(d, { 车厢: f.车厢, 箱号: f.箱号 });
      if (n.title === '桥机取货与摆放')
        Object.assign(d, { 吊具: f.钢种 === '卷材' ? 'C型吊具' : '磁吸吊具', 车牌: f.车牌 });
    }
    Object.assign(d, {
      明细号: t.info.明细号,
      原单号: t.info.原单号,
      单位: t.unit,
      批次: f.批次,
      计划量: d.授权量 || String(s.remaining),
    });
    e.assignment = { stage: index, node, system, staff: d.执行岗位, method: d.交接方式, duty: d.作业内容 };
    e.origin = s.history.filter((r) => r.action === '复核恢复' || r.action === '重新匹配').at(-1)?.data?.原指令;
    return [e];
  }
  if (d.原指令) assert(d.原指令 === s.sent?.data?.指令号, '请关联当前原指令');
  if (action === '子系统接单') return [e];
  if (action === '设备运行') {
    assert(d.设备编号 === s.sent?.data?.设备编号, '请核对指令中的设备编号');
    return [e];
  }
  e.code = action === '仓储确认' ? flows[t.template][0].find((v) => v.page === 'split')!.title : n.title;
  const fault = discrepancy(t, s, e, entries);
  if (fault) return fail(e, s, fault, entries);
  e.advance = true;
  if (action === '仓储确认') {
    const total = round(s.allocation + +d.分配量);
    assert(
      +d.分配量 > 0 && total <= s.remaining && (t.template === 'FY-1204' || total === s.remaining),
      '请按剩余量匹配，只有钢材出库可分多个货位',
    );
    d.配齐 = total === s.remaining ? '是' : '否';
    e.advance = (!s.rematch || n.page === 'split') && d.配齐 === '是';
  } else if (isLoad(n)) {
    e.quantity = Number(d.实装量 || d.数量);
    e.advance = e.quantity === s.remaining;
  } else if (n.title === '仓储实发') e.advance = !!s.exchange || s.books.length + 1 === s.loaded.length;
  return [e];
}
