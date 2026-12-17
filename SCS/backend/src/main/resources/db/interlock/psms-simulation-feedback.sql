-- Additional signals for the loopback scenarios, including already-initialized pilot databases.
INSERT INTO physical_asset (asset_id, site_id, asset_code, asset_type, asset_name, authority_system, authority_object_id)
SELECT code, 'SITE-ZSB-01', code, 'CRANE', name, 'SIMULATION', external_id
FROM (VALUES ('SIM-BRIDGE-07', '模拟 07 跨桥机', 'SIM-BRIDGE-07'),
             ('EQ-CRANE-02', '模拟 2# 钢材门吊', 'CR-02')) AS a(code, name, external_id)
WHERE NOT EXISTS (SELECT 1 FROM physical_asset WHERE asset_id = a.code);

INSERT INTO signal_definition (signal_definition_id, site_id, signal_key, object_id, signal_version,
                               value_type, value_schema, max_age_ms, authority_source_id, quality_policy, positive_evidence_required)
SELECT CAST('9bed5d00-8f29-4377-aad0-6000000000' || id_suffix AS uuid), 'SITE-ZSB-01', signal_key,
       asset_id, 'psms-sim-v1', value_kind, '{}', max_age_ms, 'svc-psms-facility-sim', '{}', true
FROM (VALUES
    ('06', 'bridge.stopped', 'SIM-BRIDGE-07', 'BOOLEAN', 3000),
    ('07', 'crane.state.estop_active', 'EQ-CRANE-02', 'BOOLEAN', 3000),
    ('08', 'crane.state.protection_ok', 'EQ-CRANE-02', 'BOOLEAN', 3000),
    ('09', 'crane.state.movement_inhibited', 'EQ-CRANE-02', 'BOOLEAN', 3000),
    ('10', 'crane.state.travel_limit_ok', 'EQ-CRANE-02', 'BOOLEAN', 3000),
    ('11', 'crane.state.hoist_limit_ok', 'EQ-CRANE-02', 'BOOLEAN', 3000),
    ('12', 'crane.state.anti_collision_ok', 'EQ-CRANE-02', 'BOOLEAN', 3000),
    ('13', 'crane.state.mode', 'EQ-CRANE-02', 'ENUM', 5000),
    ('14', 'crane.state.ready', 'EQ-CRANE-02', 'BOOLEAN', 5000),
    ('15', 'crane.state.brake_engaged', 'EQ-CRANE-02', 'BOOLEAN', 5000),
    ('16', 'crane.state.stopped', 'EQ-CRANE-02', 'BOOLEAN', 5000)
) AS s(id_suffix, signal_key, asset_id, value_kind, max_age_ms)
WHERE NOT EXISTS (SELECT 1 FROM signal_definition d WHERE d.site_id = 'SITE-ZSB-01'
    AND d.signal_key = s.signal_key AND d.object_id = s.asset_id AND d.signal_version = 'psms-sim-v1');
