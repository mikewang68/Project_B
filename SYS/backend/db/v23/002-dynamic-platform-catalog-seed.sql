-- ============================================================================
-- SYS V23.2 三级动态配置底座标准业务参数种子（openGauss 6.0.6 幂等，禁 ON CONFLICT）
-- 依据：《Project B 统一底座底层架构总纲与全阶段任务执行计划书》（2027-01-02）
-- 覆盖：
--   1. B 类 public.* 公共目录（货种/工位/设备品类/等待原因）+ audit.trust.* 上链事件清单；
--   2. C 类 wms.silo.* 有状态筒仓期望态（总数 40 座 + 分区容量 JSON）及高低料位/堆垛层数；
--   3. A 类 PSMS / EHMS / SCS / DTS 运行阈值、提示词、渲染画质与默认图层显隐。
-- 安全与兼容红线：
--   - 全部 owner_app_code='SYS'，保证 SYS 管理页 ResourceScope 完整可见；
--   - 幂等 WHERE NOT EXISTS，绝不覆盖现场已有配置值（例如保留现网 wms.steel.spanCount）；
--   - 严禁写入任何密码、API Key、Token 或裸 rtsp:// 账密。
-- ============================================================================

SET default_transaction_read_only = off;

INSERT INTO sys.sys_config
    (id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, editable, owner_app_code, scope_kind, project_id, region_id, subsystem_code, created_at, updated_at)
SELECT v.id, v.config_key, v.config_name, v.config_value, v.config_type, v.config_group, v.options_json, v.unit, v.remark, v.sort_order, 1, v.owner_app_code, 'GLOBAL', NULL, NULL, NULL, CURRENT_TIMESTAMP AT TIME ZONE 'UTC', CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
FROM (VALUES
-- 1. B 类公共目录（public.* + audit.trust.*）
('cfg-biz-036-pub', 'public.cargo.typesJson', '全站货种标准目录 (JSON)',
 '[{"cargoCode":"REBAR","nameZh":"定尺螺纹钢","nameEn":"Deformed Steel Rebar","bizDomain":"STEEL","defaultUnit":"吨","densityTonPerM3":7.85,"enabled":true},{"cargoCode":"WIRE_ROD","nameZh":"盘螺/热轧卷钢","nameEn":"Wire Rod / Hot Rolled Coil","bizDomain":"STEEL","defaultUnit":"吨","densityTonPerM3":7.85,"enabled":true},{"cargoCode":"FLY_ASH","nameZh":"散装粉煤灰","nameEn":"Bulk Fly Ash","bizDomain":"BULK","defaultUnit":"吨","densityTonPerM3":0.95,"enabled":true},{"cargoCode":"CEMENT","nameZh":"散装水泥","nameEn":"Bulk Cement","bizDomain":"BULK","defaultUnit":"吨","densityTonPerM3":1.35,"enabled":true}]',
 'textarea', '公共目录(PUBLIC)', NULL, NULL, 'B类公共目录（≤32000字，禁单子系统拆裂覆盖，禁物理删历史编码仅设 enabled=false）；支撑 ★2.4.1 零改码新增货种', 5, 'SYS'),

('cfg-biz-037-pub', 'public.workstation.catalogJson', '场站股道与作业工位标准目录 (JSON)',
 '[{"stationCode":"TRACK-H3","nameZh":"货3股道（钢材辅线）","areaCode":"REBAR_HANDOVER","bizDomain":"STEEL","trackNo":"货3","allowedEquipmentPrefixes":["CR"],"enabled":true},{"stationCode":"TRACK-H4","nameZh":"货4股道（钢材主卸车线）","areaCode":"REBAR_HANDOVER","bizDomain":"STEEL","trackNo":"货4","allowedEquipmentPrefixes":["CR","WB"],"enabled":true},{"stationCode":"STEEL-UNLOAD-ZONE","nameZh":"钢材门吊联吊卸车区","areaCode":"REBAR_HANDOVER","bizDomain":"STEEL","trackNo":"货4","allowedEquipmentPrefixes":["CR"],"enabled":true},{"stationCode":"STEEL-APRON-NORTH","nameZh":"钢筋库北侧连贯转接月台","areaCode":"REBAR_HANDOVER","bizDomain":"STEEL","trackNo":"月台","allowedEquipmentPrefixes":["CR","BC"],"enabled":true},{"stationCode":"BULK-TIPPER-BAY","nameZh":"散料移动翻箱卸料工位（货1/货2）","areaCode":"TIPPER_WORKZONE","bizDomain":"BULK","trackNo":"货2","allowedEquipmentPrefixes":["CR-BULK","TIPPER","ELV"],"enabled":true},{"stationCode":"EAST-GATE-WEIGH","nameZh":"东大门双向计量通道（WB-01/02）","areaCode":"EAST_GATE","bizDomain":"COMMON","trackNo":"东门","allowedEquipmentPrefixes":["WB"],"enabled":true}]',
 'textarea', '公共目录(PUBLIC)', NULL, NULL, 'B类公共目录（≤32000字）；统一场站股道与作业工位编码，终结硬编码工位占位', 6, 'SYS'),

('cfg-biz-038-pub', 'public.equipment.typesJson', '接入设备品类与编码前缀标准 (JSON)',
 '[{"typeCode":"CR","nameZh":"40t 轨道式门式起重机","prefix":"CR-","bizDomain":"STEEL","glbTemplateKey":"gantry_crane_40t","enabled":true},{"typeCode":"BC","nameZh":"钢筋库室内桥式起重机","prefix":"BC-","bizDomain":"STEEL","glbTemplateKey":"bridge_crane_20t","enabled":true},{"typeCode":"TIPPER","nameZh":"移动式集装箱翻箱机","prefix":"TIPPER-","bizDomain":"BULK","glbTemplateKey":"mobile_tipper_75deg","enabled":true},{"typeCode":"ELV","nameZh":"40m 垂直斗式提升机","prefix":"ELV-","bizDomain":"BULK","glbTemplateKey":"bucket_elevator_40m","enabled":true},{"typeCode":"SILO","nameZh":"3000T 散料钢板筒仓","prefix":"SILO-","bizDomain":"BULK","glbTemplateKey":"silo_3000t","enabled":true},{"typeCode":"LOADER","nameZh":"库底定量散装机","prefix":"LOADER-","bizDomain":"BULK","glbTemplateKey":"silo_loader","enabled":true},{"typeCode":"WB","nameZh":"100t 汽车衡/轨道衡","prefix":"WB-","bizDomain":"COMMON","glbTemplateKey":"weighbridge_100t","enabled":true}]',
 'textarea', '公共目录(PUBLIC)', NULL, NULL, 'B类公共目录（≤32000字）；统一设备品类前缀与三维 GLB 模板键名，支撑新增设备品类零改码识别', 7, 'SYS'),

('cfg-biz-039-pub', 'public.waitReason.catalogJson', '作业等待原因标准字典 (JSON)',
 '[{"reasonCode":"CRANE_WAIT_CONTAINER","nameZh":"吊等箱（门吊等待集装箱/平车对位）","category":"HANDOVER","enabled":true},{"reasonCode":"CONTAINER_WAIT_STATION","nameZh":"箱等工位（翻箱工位/月台占用）","category":"HANDOVER","enabled":true},{"reasonCode":"SILO_OR_BAY_FULL","nameZh":"仓位已满（高料位/满库阻断）","category":"STORAGE","enabled":true},{"reasonCode":"EQUIPMENT_FAULT","nameZh":"设备故障或计划检修封锁","category":"EQUIPMENT","enabled":true},{"reasonCode":"LANE_OCCUPIED","nameZh":"股道或场内通道占用等待","category":"TRAFFIC","enabled":true}]',
 'textarea', '公共目录(PUBLIC)', NULL, NULL, 'B类公共目录（≤32000字）；对应规格书 3.7 ≥5 类作业等待原因统计口径，支持现场动态扩增', 8, 'SYS'),

('cfg-biz-058-trust', 'audit.trust.enabledEventTypesJson', 'TRUST 区块链国密存证事件清单 (JSON)',
 '[{"eventType":"WORKORDER_CANCEL_OR_REASSIGN","nameZh":"工艺工单撤销/改派","subsystemScope":"PSMS","requireReceipt":true,"enabled":true},{"eventType":"INVENTORY_STOCKTAKE_ADJUST","nameZh":"仓储库存盘点/账实调整","subsystemScope":"WMS","requireReceipt":true,"enabled":true},{"eventType":"STEEL_OR_SILO_LAYOUT_APPLY","nameZh":"钢材跨位/散料筒仓拓扑变更落库","subsystemScope":"WMS","requireReceipt":true,"enabled":true},{"eventType":"INTERLOCK_OVERRIDE_RELEASE","nameZh":"安全联锁越界放行/旁路审批","subsystemScope":"SCS","requireReceipt":true,"enabled":true},{"eventType":"SYS_CRITICAL_CONFIG_CHANGE","nameZh":"平台关键阈值/公共目录配置变更","subsystemScope":"SYS","requireReceipt":true,"enabled":true}]',
 'textarea', '公共目录(PUBLIC)', NULL, NULL, 'B类公共目录（≤32000字）；控制需自动提交 TRUST 国密存证（SM3/SM2/Fabric）的关键审计事件清单', 9, 'SYS'),

-- 2. WMS 散料筒仓动态期望态（C 类）与安全阈值（A 类）
('cfg-biz-040-wms', 'wms.silo.totalCount', '散料筒仓总座数（期望态）', '40', 'number', '仓储参数(WMS)', NULL, '座', 'C类两阶段落库（1~120座）；一期默认40座（SILO-01..40），变更由 WMS 差异预览并核查无货后事务安全落库，禁物理删有货仓', 13, 'SYS'),

('cfg-biz-041-wms', 'wms.silo.zonesJson', '散料筒仓分区与单仓额定容量 (JSON)',
 '[{"zoneCode":"CEMENT-ZONE-1","nameZh":"水泥筒仓区（1~8号仓）","startSiloNo":1,"endSiloNo":8,"cargoCode":"CEMENT","capacityTon":3000,"enabled":true},{"zoneCode":"FLYASH-ZONE-1","nameZh":"粉煤灰一区（9~24号仓）","startSiloNo":9,"endSiloNo":24,"cargoCode":"FLY_ASH","capacityTon":3000,"enabled":true},{"zoneCode":"FLYASH-ZONE-2","nameZh":"粉煤灰二区（25~40号仓）","startSiloNo":25,"endSiloNo":40,"cargoCode":"FLY_ASH","capacityTon":3000,"enabled":true}]',
 'textarea', '仓储参数(WMS)', NULL, NULL, 'C类两阶段落库（≤32000字）；定义水泥/粉煤灰筒仓号段、货种与单仓额定吨位，供 WMS 与 DTS 联动消费', 14, 'SYS'),

('cfg-biz-042-wms', 'wms.silo.highLevelAlertPct', '筒仓高料位满仓阻断预警线', '85', 'number', '仓储参数(WMS)', NULL, '%', 'A类热生效（1~99%，须大于 lowLevelAlertPct）；触发 WMS 预警、PSMS 避让与 DTS 3D 筒仓料位环红灯预警', 15, 'SYS'),

('cfg-biz-043-wms', 'wms.silo.lowLevelAlertPct', '筒仓低料位补料提醒线', '15', 'number', '仓储参数(WMS)', NULL, '%', 'A类热生效（1~99%，须小于 highLevelAlertPct）；低于该线触发补料提醒与 DTS 3D 料位环琥珀色提醒', 16, 'SYS'),

('cfg-biz-044-wms', 'wms.steel.maxStackLayers', '钢材单库位最大安全堆垛层数', '6', 'number', '仓储参数(WMS)', NULL, '层', 'A类热生效（1~12层）；默认6层，用于入库堆高核验与三维堆垛安全包络校验', 17, 'SYS'),

('cfg-biz-045-wms', 'wms.ai.systemPrompt', 'WMS 专属 AI 仓储智能体附加提示词（可选）', '', 'textarea', '仓储参数(WMS)', NULL, NULL, 'A类热生效（0~4000字，默认空代表无额外指引）；不反向覆盖只读/审批安全约束', 18, 'SYS'),

-- 3. PSMS 工艺冲突与回执阈值（A 类）
('cfg-biz-046-psms', 'psms.conflict.maxJudgeLatencyMs', '共享资源冲突裁决最大时限', '3000', 'number', '工艺参数(PSMS)', NULL, '毫秒', 'A类热生效（100~60000ms）；对应规格书 ★3.3 股道/门吊共享资源冲突裁决响应上限', 501, 'SYS'),

('cfg-biz-047-psms', 'psms.conflict.minWindowGapMin', '排程最小安全时间窗间隔', '10', 'number', '工艺参数(PSMS)', NULL, '分钟', 'A类热生效（1~180分钟）；同股道/同工位相邻作业任务最小缓冲时间间隔', 502, 'SYS'),

('cfg-biz-048-psms', 'psms.workorder.receiptTimeoutSec', '下发控制侧指令回执超时阈值', '30', 'number', '工艺参数(PSMS)', NULL, '秒', 'A类热生效（5~300秒）；对应规格书 3.2 控制侧指令回执超时告警线', 503, 'SYS'),

('cfg-biz-049-psms', 'psms.ai.systemPrompt', 'PSMS 专属 AI 工艺助手附加提示词（可选）', '', 'textarea', '工艺参数(PSMS)', NULL, NULL, 'A类热生效（0~4000字，默认空代表无额外指引）；供 psms-sso 工艺助手动态热同步', 504, 'SYS'),

-- 4. EHMS 设备健康分级与点检周期（A 类）
('cfg-biz-050-ehms', 'ehms.health.warningScore', '设备健康评分黄灯预警线', '75', 'number', '设备参数(EHMS)', NULL, '分', 'A类热生效（1~100分，须大于 criticalScore）；低于该分在 EHMS 与 DTS 3D 状态点亮琥珀色预警', 53, 'SYS'),

('cfg-biz-051-ehms', 'ehms.health.criticalScore', '设备健康评分红灯高危线', '50', 'number', '设备参数(EHMS)', NULL, '分', 'A类热生效（1~100分，须小于 warningScore）；低于该分亮红灯风险信标并建议 PSMS 禁派', 54, 'SYS'),

('cfg-biz-052-ehms', 'ehms.inspection.defaultCycleDays', '设备标准点检周期天数', '7', 'number', '设备参数(EHMS)', NULL, '天', 'A类热生效（1~365天）；默认 7 天一周期生成计划点检提醒', 55, 'SYS'),

-- 5. SCS AI 置信度与同轨门吊防撞真源（A 类）
('cfg-biz-053-scs', 'scs.ai.confidenceThreshold', 'SCS AI 视觉违章识别最低置信度', '0.75', 'number', '安全参数(SCS)', NULL, NULL, 'A类热生效（0.10~0.99）；低于该置信度的 AI 检出不直接触发强联锁告警', 261, 'SYS'),

('cfg-biz-054-scs', 'scs.gantry.minWarningSpacingM', '同轨门吊防撞预警间距阈值', '15.0', 'number', '安全参数(SCS)', NULL, '米', 'A类热生效（1.0~100.0m，须大于 minHardSpacingM）；SCS 与 DTS sceneGeometryGuard 共用真源', 262, 'SYS'),

('cfg-biz-055-scs', 'scs.gantry.minHardSpacingM', '同轨门吊防撞硬停机最小净距', '6.0', 'number', '安全参数(SCS)', NULL, '米', 'A类热生效（1.0~100.0m，须小于 minWarningSpacingM）；同轨 CR-01~03 / CR-BULK-01~03 最小硬净距', 263, 'SYS'),

-- 6. DTS 渲染画质与默认图层显隐（A 类）
('cfg-biz-056-dts', 'dts.render.qualityPreset', 'DTS 三维渲染画质档位', 'BALANCED', 'select', '孪生参数(DTS)', '["HIGH","BALANCED","PERFORMANCE"]', NULL, 'A类热生效；HIGH=高清晰(1.25x+FXAA) / BALANCED=均衡默认(1.0x+FXAA，144/36 FPS基线) / PERFORMANCE=极致流畅(0.75x 关FXAA)', 29, 'SYS'),

('cfg-biz-057-dts', 'dts.layer.defaultVisibilityJson', 'DTS 默认图层显隐配置 (JSON)',
 '{"storage":false,"health":true,"safety":false,"routeGuides":false,"plannedZones":true,"cadOverlay":false}',
 'textarea', '孪生参数(DTS)', NULL, NULL, 'A类热生效（≤32000字 JSON 对象）；控制 DTS 启动及热同步时的三维覆盖层显隐（storage/health/safety/routeGuides/plannedZones/cadOverlay）', 291, 'SYS')
) AS v(id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, sort_order, owner_app_code)
WHERE NOT EXISTS (
    SELECT 1 FROM sys.sys_config c
    WHERE c.config_key = v.config_key AND c.scope_kind = 'GLOBAL' AND c.project_id IS NULL AND c.region_id IS NULL
);

-- 自检：查看新增 23 项标准参数落地情况
SELECT config_key, config_type, config_group, owner_app_code, left(config_value, 60) AS val_preview
FROM sys.sys_config
WHERE id LIKE 'cfg-biz-03%' OR id LIKE 'cfg-biz-04%' OR id LIKE 'cfg-biz-05%'
ORDER BY sort_order, config_key;
