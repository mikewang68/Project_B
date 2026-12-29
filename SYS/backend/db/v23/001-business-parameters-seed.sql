-- ============================================================================
-- SYS 统一参数首批业务参数种子（openGauss 6.0.6 幂等，可直接插库）
-- 依据：第26次组会纪要 P43/P70（钢材跨数/每跨库位数、告警级别、大模型参数等统一入 SYS）
-- 说明：
--   1. 保留 owner_app_code='SYS'（防止 SYS 管理页 ResourceScope 按 owner 过滤后看不到）；
--      用 config_key 前缀区分业务归属（wms./scs./dts./ai.llm./video.）；
--   2. 所有 string 值均 <=450 字符、非空，select 值均在 options_json 内，与现有 ConfigService 校验兼容；
--   3. 幂等：已存在的 config_key + GLOBAL 行不覆盖（避免重复执行冲掉现场已改的值）；
--   4. 密码/API Key 本体严禁写入（本脚本只写 apiKeyRef 引用名）。
-- ============================================================================

SET default_transaction_read_only = off;

INSERT INTO sys.sys_config
    (id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, editable, owner_app_code, scope_kind, project_id, region_id, subsystem_code, created_at, updated_at)
SELECT v.id, v.config_key, v.config_name, v.config_value, v.config_type, v.config_group, v.options_json, v.unit, v.remark, v.sort_order, 1, v.owner_app_code, 'GLOBAL', NULL, NULL, NULL, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM (VALUES
('cfg-biz-001-wms', 'wms.steel.spanCount', '钢材跨数量（跨位数）', '13', 'number', '仓储参数(WMS)', NULL, '跨', '一期默认13跨（REBAR-BAY-01..13）；跨/库位主数据安全调整由WMS确认后执行，不自动物理删库位', 10, 'SYS'),
('cfg-biz-002-wms', 'wms.steel.slotsPerSpan', '每跨标准库位数量', '10', 'number', '仓储参数(WMS)', NULL, '个/跨', '默认每跨10个存储位；有库存或流水的库位只停用不物理删除', 11, 'SYS'),
('cfg-biz-003-wms', 'wms.inventory.alertExpireDays', '物料超期存放告警阈值天数', '30', 'number', '仓储参数(WMS)', NULL, '天', '钢材及散料库存超期预警阈值，对应规格书库存阈值告警', 12, 'SYS'),
('cfg-biz-004-scs', 'scs.alarm.pushMinLevel', 'SCS告警推送/联动最低级别', 'WARNING', 'select', '安全参数(SCS)', '["INFO","WARNING","SERIOUS","CRITICAL"]', NULL, '已与SCS确认映射：INFO=提示(low)/WARNING=一般(medium)/SERIOUS=重要(high)/CRITICAL=紧急(critical)；SCS消费端1:1兼容safety_alert的NORMAL/WARNING/SEVERE/URGENT', 20, 'SYS'),
('cfg-biz-005-scs', 'scs.dts.pushMinLevel', '推送DTS三维弹窗最低告警级别', 'WARNING', 'select', '安全参数(SCS)', '["INFO","WARNING","SERIOUS","CRITICAL"]', NULL, '低于该级别只记录列表不触发三维大屏强制弹窗', 21, 'SYS'),
('cfg-biz-026-scs', 'scs.collision.distance.warningThresholdM', '防碰撞预警距离阈值', '10.0', 'number', '安全参数(SCS)', NULL, '米', '范围 0.5~100m，须满足 urgent < severe <= warning', 22, 'SYS'),
('cfg-biz-027-scs', 'scs.collision.distance.severeThresholdM', '防碰撞严重距离阈值', '6.0', 'number', '安全参数(SCS)', NULL, '米', '范围 0.5~100m，须满足 urgent < severe <= warning', 23, 'SYS'),
('cfg-biz-028-scs', 'scs.collision.distance.urgentThresholdM', '防碰撞紧急距离阈值', '3.0', 'number', '安全参数(SCS)', NULL, '米', '范围 0.5~100m，须满足 urgent < severe <= warning', 24, 'SYS'),
('cfg-biz-029-scs', 'scs.collision.distance.severeAlertThresholdM', '防碰撞严重告警触发距离', '5.4', 'number', '安全参数(SCS)', NULL, '米', '范围 0.5~50m（支持小数）', 25, 'SYS'),
('cfg-biz-030-scs', 'scs.personnel.position.ttlSeconds', '人员定位状态有效时长 TTL', '30', 'number', '安全参数(SCS)', NULL, '秒', '范围 5~300s，超期判定定位点位失效/离线', 26, 'SYS'),
('cfg-biz-006-dts', 'dts.realtime.pollIntervalMs', 'DTS只读数据轮询间隔', '5000', 'number', '孪生参数(DTS)', NULL, '毫秒', '建议现场局域网5000ms；若启用WebSocket/SSE刷新可下调（≤2s指标需上游≤1s推送前提）', 28, 'SYS'),
('cfg-biz-007-ai', 'ai.llm.baseUrl', '本地AI大模型推理服务地址', 'http://llm.bpoc.internal:8000/v1', 'string', '大模型参数(AI)', NULL, NULL, '非密占位地址；上线后在 SYS 界面改为本地 AI 服务器实际 OpenAI 兼容内网端点（禁外网 API）', 30, 'SYS'),
('cfg-biz-008-ai', 'ai.llm.model', '本地AI大模型模型标识', 'qwen-local', 'string', '大模型参数(AI)', NULL, NULL, '模型名称/模型别名，具体值以本地推理服务注册名为准', 31, 'SYS'),
('cfg-biz-009-ai', 'ai.llm.temperature', '大模型采样温度 temperature', '0.2', 'number', '大模型参数(AI)', NULL, NULL, '范围 0.0~2.0，工业诊断建议偏低保证输出稳定', 32, 'SYS'),
('cfg-biz-010-ai', 'ai.llm.maxTokens', '大模型最大输出 Token 数', '1000', 'number', '大模型参数(AI)', NULL, 'tokens', '整数，建议 256~8192；调大时需同步放大超时', 33, 'SYS'),
('cfg-biz-011-ai', 'ai.llm.timeoutMs', '大模型调用超时时间', '60000', 'number', '大模型参数(AI)', NULL, '毫秒', '实测AI动态汇总/生成常需12~20s，超时须大于实测推理时间', 34, 'SYS'),
('cfg-biz-012-ai', 'ai.llm.apiKeyRef', '大模型密钥引用名（不存密钥本体）', 'ENV_AI_API_KEY', 'string', '大模型参数(AI)', NULL, NULL, '仅写环境变量名或K8s Secret键名；API Key本体留Secret/env，绝不写入本表明文', 35, 'SYS'),
('cfg-biz-013-ai', 'ai.llm.systemPrompt', 'AI辅助分析系统提示词模板', '你是铁路货运装卸作业辅助分析助手。仅依据系统提供的结构化数据作答，结论须注明依据的数据项；输出须包含候选原因、检查建议与置信说明，严禁直接生成或下发任何设备控制指令，最终结论由授权人员复核确认。', 'textarea', '大模型参数(AI)', NULL, NULL, '统一提示词模板真源（支持最长4000字长文本）；消费方拉取失败回退本地默认', 36, 'SYS'),
('cfg-biz-014-video', 'video.live.defaultGrid', '视频监控默认宫格数', '8', 'select', '视频监控参数(VIDEO)', '["1","4","8","9"]', '路', '大屏默认8路（4x2）同屏集中展示', 40, 'SYS'),
('cfg-biz-015-video', 'video.live.profile', '宫格预览默认码流档位', 'SUB', 'select', '视频监控参数(VIDEO)', '["SUB","MAIN"]', NULL, '宫格统一用子码流(SUB)，双击放大单路自动切主码流(MAIN)', 41, 'SYS'),
('cfg-biz-016-video', 'video.stream.preferProtocol', '视频拉流首选协议', 'WEBRTC', 'select', '视频监控参数(VIDEO)', '["WEBRTC","HTTP_FLV","HLS"]', NULL, '满足低延时(≤200ms/≤3s)首选WebRTC(H.264, GOP<=2s)，HLS作降级兜底', 42, 'SYS'),
('cfg-biz-017-video', 'video.stream.subBitrateMbps', '子码流建议码率(中等清晰度)', '2', 'number', '视频监控参数(VIDEO)', NULL, 'Mbps', '推荐720p H.264 1.5~2Mbps；32路连续录15天约10.37TB', 43, 'SYS'),
('cfg-biz-018-video', 'video.stream.mainBitrateMbps', '主码流建议码率(事件增强)', '4', 'number', '视频监控参数(VIDEO)', NULL, 'Mbps', '推荐1080p H.264 3~4Mbps', 44, 'SYS'),
('cfg-biz-019-video', 'video.stream.gopSec', '关键帧间隔 GOP 上限', '2', 'number', '视频监控参数(VIDEO)', NULL, '秒', 'GOP<=2s 保障低延迟切换与快速定位', 45, 'SYS'),
('cfg-biz-020-video', 'video.record.mode', '录像策略模式', 'SUB_CONT_MAIN_EVENT', 'select', '视频监控参数(VIDEO)', '["SUB_CONT_MAIN_EVENT","SUB_CONT_ONLY","MAIN_CONT_ONLY"]', NULL, '默认子码流连续录像+告警/事件时段主码流增强；录像物理写入由NVR/录像平台执行', 46, 'SYS'),
('cfg-biz-021-video', 'video.record.retentionDays', '录像建议留存天数', '15', 'number', '视频监控参数(VIDEO)', NULL, '天', '默认15天（可切30天）；落现场NVR监控盘，不存openGauss业务库', 47, 'SYS'),
('cfg-biz-022-video', 'video.record.preEventSec', '事件前录像回溯窗口', '15', 'number', '视频监控参数(VIDEO)', NULL, '秒', '复用SCS复盘窗口前15秒', 48, 'SYS'),
('cfg-biz-023-video', 'video.record.postEventSec', '事件后录像持续窗口', '30', 'number', '视频监控参数(VIDEO)', NULL, '秒', '复用SCS复盘窗口后30秒', 49, 'SYS'),
('cfg-biz-024-psms', 'psms.plan.defaultDispatchMode', '工艺任务默认派发模式', 'AUTO_SPLIT', 'select', '工艺参数(PSMS)', '["AUTO_SPLIT","MANUAL_CONFIRM"]', NULL, '默认工序分解派发方式（供 PSMS 后端按需拉取）', 50, 'SYS'),
('cfg-biz-025-ehms', 'ehms.monitor.offlineThresholdSec', '设备离线判定超时时间', '45', 'number', '设备参数(EHMS)', NULL, '秒', '设备心跳/最后上报状态时间戳超时阈值（仅作在线状态展示参考，不覆盖测点质量STALE/UNKNOWN判据或推导停机）', 51, 'SYS'),
('cfg-biz-031-ehms-prompt', 'ehms.ai.systemPrompt', 'EHMS 专属 AI 辅助分析提示词（可选附加指引）', '', 'textarea', '设备参数(EHMS)', NULL, NULL, '0~4000字，默认空（无额外指引）；不反向覆盖EHMS输出约束、证据要求与人工复核规则', 52, 'SYS')
) AS v(id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, owner_app_code)
WHERE NOT EXISTS (
    SELECT 1 FROM sys.sys_config c
    WHERE c.config_key = v.config_key AND c.scope_kind = 'GLOBAL' AND c.project_id IS NULL AND c.region_id IS NULL
);

-- 自检：查看本次预置业务参数（预期 31 行）
SELECT config_key, config_value, config_type, config_group FROM sys.sys_config
WHERE config_group IN ('仓储参数(WMS)', '安全参数(SCS)', '工艺参数(PSMS)', '设备参数(EHMS)', '孪生参数(DTS)', '大模型参数(AI)', '视频监控参数(VIDEO)')
ORDER BY sort_order, config_key;
