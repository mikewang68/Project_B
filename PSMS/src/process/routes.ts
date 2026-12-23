export type Step = { title: string; role: string; action: string; receipt: string };
function step(title: string, role: string, action: string, receipt: string): Step {
  return { title, role, action, receipt };
}

const definitions = [
  {
    id: 'TL-1201',
    route: '粉煤灰铁路卸车入仓',
    detail: '货1道 · 车厢 C01 · 箱 F01 · 灰批 A01',
    source: '铁路到达作业单',
    steps: [
      step(
        '核对来料与收料仓',
        '仓储协调岗',
        '按车厢、箱号和批次核对来料，确认目标筒仓与可收余量。',
        '收料仓确认单',
      ),
      step('核验卸车条件', '现场工艺员', '核对卸料线路、设备状态、清场许可及目标筒仓进料占用。', '卸车许可'),
      step(
        '卸料入仓',
        '卸料作业岗',
        '按放行单组织门机与散料岗位交接，登记实际入仓量。切仓时分段登记。',
        '分仓实绩单',
      ),
      step(
        '空箱复位与交车',
        '铁路交接岗',
        '核对清余料、卸料口关闭、回吊落位、车体检查和翻箱机复位记录，登记空车验收结果。',
        '铁路交回单',
      ),
      step('核销入仓实绩', '工艺核销岗', '将仓储入账回执和铁路交回凭据关联原卸车单。', '入仓结单回执'),
    ],
  },
  {
    id: 'FY-1202',
    route: '粉煤灰公路装车发运',
    detail: '罐车 G02 · 灰批 A02 · 需求 28 吨',
    source: '公路发运单',
    steps: [
      step('下达装车任务与配仓', '仓储协调岗', '按单车需求确认可整车供料的同一筒仓和装车工位。', '供料工位单'),
      step('车辆称空与对位', '装车引导岗', '关联本车空磅单，引导车辆到指定工位并确认对位。', '车辆对位单'),
      step(
        '核验许可并装车',
        '散料装车岗',
        '核对装料口对位、装车许可和除尘就绪，登记控制侧实装量及复位回执。',
        '实装回执',
      ),
      step(
        '复磅发运',
        '发运交接岗',
        '确认封盖或封签，核对空满磅与实装差异，收齐仓储记账及发运回执。',
        '发运交接单',
      ),
    ],
  },
  {
    id: 'TL-1203',
    route: '钢材铁路卸车入库',
    detail: '货3道 · 螺纹钢 Φ20 · 钢批 S03 · 12 捆',
    source: '铁路到达作业单',
    steps: [
      step('确认库位', '仓储协调岗', '按钢材批次、规格和捆数核对来料，取得目标库位。', '入库货位单'),
      step(
        '卸至转接区',
        '卸车交出岗',
        '核对设备和清场许可，按货物明细记录转接区位置、交出设备和捆数。',
        '转接区交接单',
      ),
      step(
        '接货并落位',
        '库内桥机岗',
        '在转接区逐项点收，登记桥机、实际库位和实收捆数，差异转核查。',
        '桥机落位回执',
      ),
      step('核对仓储入账', '仓库收货岗', '将实际货位、规格和数量与仓储入账回执逐行核对。', '入库签收单'),
      step('空车验收交回', '铁路交接岗', '核对车体检查、空车验收和摘挂发送凭据，反馈上游原单。', '空车交回回执'),
    ],
  },
  {
    id: 'FY-1204',
    route: '钢材公路装车发运',
    detail: '货车 G04 · 螺纹钢 Φ16 · 钢批 S04 · 8 捆',
    source: '公路发运单',
    steps: [
      step(
        '出库指令与取货明细',
        '仓库发料岗',
        '逐行核对出库单的批次、规格和数量，取得仓储确认的取货位。',
        '取货明细单',
      ),
      step('核对车辆与工位', '现场工艺员', '关联车辆、空磅单和装货工位，核验装车许可。', '装车放行单'),
      step('取货与装车', '库内桥机岗', '按取货明细装车，逐行登记实际货位及实发件数或捆数。', '逐行装车实绩单'),
      step(
        '复核出库发运',
        '发运交接岗',
        '复核规格、单位和实发数量，有差异时暂缓交接。关联扣账凭据、出库单及满磅单。',
        '出库发运回执',
      ),
    ],
  },
];

export type Data = Record<string, string>;
export type Intake = { id: string; template: string; quantity: number; detail: string; info?: Data };
const defaults: Data[] = [
  { 车组: 'G01', 车厢: 'C01', 股道: '货1道', 箱号: 'F01', 料种: '粉煤灰', 批次: 'A01' },
  { 车牌: 'G02', 料种: '粉煤灰', 批次: 'A02' },
  { 车组: 'G03', 车厢: 'C03', 股道: '货3道', 钢种: '钢筋', 规格: 'Φ20', 批次: 'S03', 件料: 'S03-01' },
  { 车牌: 'G04', 钢种: '钢筋', 规格: 'Φ16', 批次: 'S04', 件料: 'S04-01' },
];
export const templates = definitions.map((t, index) => ({
  ...t,
  template: t.id,
  quantity: [20, 28, 12, 8][index],
  unit: index < 2 ? '吨' : '捆',
  info: {
    来源系统: 'PSMS',
    原单号: t.id,
    版本: '1',
    明细号: '01',
    变更类型: '下达',
    开始时间: '2026-12-17T08:00',
    结束时间: '2026-12-17T18:00',
    ...defaults[index],
  } as Data,
}));
export type Task = (typeof templates)[number] & { wms?: import('./warehouse').WarehouseOptions };
export const tasks: Task[] = [...templates];
export function withWarehouse(rows: Task[], wms?: import('./warehouse').WarehouseOptions) {
  return rows.map((t) => ({ ...t, wms }));
}
export function createTask(input: Intake): Task {
  const base = templates.find((t) => t.id === input.template);
  if (!base) throw Error('未知工艺路线');
  const info = input.info ?? { ...base.info, 原单号: input.id };
  return {
    ...base,
    info,
    id: input.info ? input.id : base.id.slice(0, 3) + input.id,
    source: info.来源系统,
    quantity: input.quantity,
    unit: info.单位 || base.unit,
    detail: input.detail,
  };
}
export const sameLine = (a: Data, b: Data) => ['来源系统', '原单号', '明细号'].every((k) => a[k] === b[k]);
export function intakeFields(template: string) {
  return [
    '来源系统',
    '原单号',
    '版本',
    '明细号',
    '变更类型',
    '开始时间',
    '结束时间',
    '计划量',
    '单位',
    ...(template.startsWith('TL') ? ['车组', '车厢', '股道'] : ['车牌']),
    ...(template === 'TL-1201' ? ['箱号'] : []),
    ...(['TL-1203', 'FY-1204'].includes(template) ? ['钢种', '规格', '件料'] : ['料种']),
    '批次',
  ];
}
export function prepareIntake(input: Intake, seq: number) {
  const base = templates.find((t) => t.id === input.template);
  if (!base || !input.info) throw Error('缺少上游原单明细');
  const fields = intakeFields(input.template);
  const d: Data = Object.fromEntries(fields.map((k) => [k, input.info![k]?.trim() || '']));
  const missing = fields.find((k) => !d[k] && !(k === '车牌' && base.id === 'FY-1202'));
  if (missing) throw Error('请填写' + missing);
  const q = Number(d.计划量);
  if (!(Date.parse(d.开始时间) < Date.parse(d.结束时间))) throw Error('时间窗结束时间应晚于开始时间');
  if (!/^[1-9]\d{0,8}$/.test(d.版本) || !['下达', '变更', '撤销'].includes(d.变更类型))
    throw Error('请核对版本和变更类型');
  if (
    !(q > 0 && Number.isSafeInteger(Math.round(q * 1000)) && +q.toFixed(3) === q) ||
    (base.unit === '吨' ? d.单位 !== '吨' : !['件', '捆'].includes(d.单位) || !Number.isInteger(q))
  )
    throw Error('请核对货类、计划量及单位');
  if (base.unit !== '吨' && !['钢筋', '卷材'].includes(d.钢种)) throw Error('请核对钢种');
  const lines = tasks.filter((t) => sameLine(t.info, d));
  const duplicate = lines.find(
    (t) =>
      base.id === t.template &&
      fields.every(
        (k) => String(t.info[k] ?? (k === '计划量' ? t.quantity : k === '单位' ? t.unit : '')) === d[k],
      ),
  );
  if (duplicate) return { duplicate };
  if (!lines.length && d.变更类型 !== '下达') throw Error('未匹配到原单和明细号');
  const detail = fields
    .slice(9)
    .map((k) => k + ' ' + (d[k] || '待绑定'))
    .join(' · ');
  return {
    source: {
      id: base.id.slice(0, 3) + 'GY' + String(seq).padStart(6, '0'),
      template: input.template,
      quantity: q,
      detail,
      info: d,
    },
  };
}
