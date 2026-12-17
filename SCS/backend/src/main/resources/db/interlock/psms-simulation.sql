-- 这组场景数据只安装到独立的本机 PSMS 仿真库。
INSERT INTO authority_source (source_id, site_id, source_type, source_role, credential_ref)
VALUES ('svc-psms-dev', 'SITE-ZSB-01', 'PSMS', 'SIMULATION', 'psms-simulation:psms'),
       ('svc-psms-facility-sim', 'SITE-ZSB-01', 'FACILITY', 'SIMULATION', 'psms-simulation:facility'),
       ('svc-psms-bridge-sim', 'SITE-ZSB-01', 'DEVICE', 'SIMULATION', 'psms-simulation:bridge');

INSERT INTO physical_asset (asset_id, site_id, asset_code, asset_type, asset_name, authority_system, authority_object_id)
VALUES ('SIM-STEEL-DOOR-07', 'SITE-ZSB-01', 'SIM-STEEL-DOOR-07', 'DOOR', '模拟 07 跨库门', 'SIMULATION', 'SIM-STEEL-DOOR-07'),
       ('FENCE-REBAR-HANDOVER', 'SITE-ZSB-01', 'FENCE-REBAR-HANDOVER', 'FENCE', '模拟钢筋交接区', 'SIMULATION', 'FENCE-REBAR-HANDOVER');

INSERT INTO signal_definition (signal_definition_id, site_id, signal_key, object_id, signal_version,
                               value_type, value_schema, max_age_ms, authority_source_id, quality_policy, positive_evidence_required)
VALUES ('9bed5d00-8f29-4377-aad0-600000000001', 'SITE-ZSB-01', 'door.open_limit', 'SIM-STEEL-DOOR-07', 'psms-sim-v1',
        'BOOLEAN', '{"type":"boolean"}', 3000, 'svc-psms-facility-sim', '{}', true),
       ('9bed5d00-8f29-4377-aad0-600000000002', 'SITE-ZSB-01', 'zone.clear', 'FENCE-REBAR-HANDOVER', 'psms-sim-v1',
        'BOOLEAN', '{"type":"boolean"}', 3000, 'svc-psms-facility-sim', '{}', true);

INSERT INTO change_bundle (bundle_id, site_id, bundle_type, version_no, payload, payload_hash, validation_result, state_code)
VALUES ('psms-steel-rail-sim-v1', 'SITE-ZSB-01', 'PROCESS', 'steel-rail-v1', '{"simulated":true}',
        'psms-steel-rail-sim-v1', '{"scenario":"G-06"}', 'SIMULATED');

INSERT INTO process_template (process_template_id, site_id, process_code, process_version, chain_code, bundle_id, state_code)
VALUES ('9bed5d00-8f29-4377-aad0-600000000003', 'SITE-ZSB-01', 'PSMS_STEEL_RAIL_SIM', 'steel-rail-v1', 'G', 'psms-steel-rail-sim-v1', 'ACTIVE');

INSERT INTO step_definition (step_definition_id, process_template_id, step_code, step_name, sequence_no, completion_policy, resource_policy)
VALUES ('9bed5d00-8f29-4377-aad0-600000000004', '9bed5d00-8f29-4377-aad0-600000000003', 'G-06', '模拟桥机跨门准备', 1, '{}', '{}');

INSERT INTO action_definition (action_definition_id, step_definition_id, action_code, action_name, action_type, executor_type,
                               sequence_no, condition_template, completion_template, hold_condition_template, resource_template, action_timeout_ms)
VALUES ('9bed5d00-8f29-4377-aad0-600000000005', '9bed5d00-8f29-4377-aad0-600000000004', 'CROSS_DOOR',
        '模拟跨门许可', 'CROSS_DOOR', 'DEVICE', 1, '["FENCE_ENABLED", "DOOR_OPEN_LIMIT", "ZONE_CLEAR"]', '{}',
        '["DOOR_OPEN_LIMIT", "ZONE_CLEAR"]', '{}', 30000);
