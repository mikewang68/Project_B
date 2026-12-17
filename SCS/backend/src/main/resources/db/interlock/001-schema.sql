-- SCS 联锁模型，源自 2026-11-30 的 57 表基线。迁移入口负责事务和目标模式。
-- 1. 站场、对象、来源与几何配置
CREATE TABLE site (
    site_id varchar(64) PRIMARY KEY,
    project_id varchar(64) NOT NULL,
    region_id varchar(64) NOT NULL,
    site_code varchar(64) NOT NULL UNIQUE,
    site_name varchar(128) NOT NULL,
    status_code varchar(24) NOT NULL DEFAULT 'ACTIVE',
    current_writer_epoch bigint NOT NULL DEFAULT 1 CHECK (current_writer_epoch > 0),
    current_writer_id varchar(128),
    writer_lease_until timestamp with time zone,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    updated_at timestamp with time zone NOT NULL DEFAULT now()
);
COMMENT ON TABLE site IS '站场及当前写入代次；切换写者必须在事务内递增 current_writer_epoch。';

CREATE TABLE site_writer_lease (
    lease_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    writer_id varchar(128) NOT NULL,
    site_epoch bigint NOT NULL CHECK (site_epoch > 0),
    acquired_at timestamp with time zone NOT NULL,
    heartbeat_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    released_at timestamp with time zone,
    release_reason varchar(128),
    CHECK (expires_at > acquired_at),
    CHECK (heartbeat_at >= acquired_at)
);
CREATE UNIQUE INDEX uq_site_writer_epoch ON site_writer_lease(site_id, site_epoch);

CREATE TABLE site_geometry_version (
    geometry_version varchar(64) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    source_ref varchar(256) NOT NULL,
    source_hash varchar(128) NOT NULL,
    coordinate_system varchar(64) NOT NULL,
    unit_code varchar(16) NOT NULL DEFAULT 'm',
    origin_definition jsonb NOT NULL,
    status_code varchar(24) NOT NULL,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (site_id, geometry_version),
    CHECK (unit_code = 'm'),
    CHECK (status_code IN ('DRAFT','VALIDATED','ACTIVE','RETIRED'))
);

CREATE TABLE coordinate_calibration (
    calibration_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    geometry_version varchar(64) NOT NULL REFERENCES site_geometry_version(geometry_version),
    source_system varchar(32) NOT NULL,
    source_coordinate_ref varchar(128) NOT NULL,
    transform_definition jsonb NOT NULL,
    residual_m numeric(12,6),
    accuracy_m numeric(12,6),
    calibrated_at timestamp with time zone NOT NULL,
    valid_until timestamp with time zone,
    evidence_ref varchar(256),
    status_code varchar(24) NOT NULL DEFAULT 'ACTIVE',
    CHECK (residual_m IS NULL OR residual_m >= 0),
    CHECK (accuracy_m IS NULL OR accuracy_m > 0),
    CHECK (source_system IN ('CAD','UWB','ENCODER','RADAR','TWIN','MANUAL','OTHER')),
    CHECK (status_code IN ('ACTIVE','EXPIRED','REVOKED'))
);

CREATE TABLE physical_asset (
    asset_id varchar(64) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    asset_code varchar(96) NOT NULL,
    asset_type varchar(40) NOT NULL,
    asset_name varchar(128) NOT NULL,
    parent_asset_id varchar(64) REFERENCES physical_asset(asset_id),
    authority_system varchar(40) NOT NULL,
    authority_object_id varchar(128) NOT NULL,
    lifecycle_status varchar(24) NOT NULL DEFAULT 'ENABLED',
    capacity_value numeric(20,6),
    capacity_unit varchar(24),
    attributes jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    updated_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (site_id, asset_code),
    UNIQUE (authority_system, authority_object_id),
    CHECK (capacity_value IS NULL OR capacity_value >= 0)
);
COMMENT ON TABLE physical_asset IS '设备、车辆、吊具、库门、货位、筒仓、秤台及人员标签等注册对象；不代替权威主数据。';

CREATE TABLE spatial_object (
    spatial_object_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    geometry_version varchar(64) NOT NULL,
    zone_id varchar(64),
    asset_id varchar(64) REFERENCES physical_asset(asset_id),
    object_type varchar(32) NOT NULL,
    object_code varchar(96) NOT NULL,
    geometry_json jsonb NOT NULL,
    height_min_m numeric(12,4),
    height_max_m numeric(12,4),
    direction_code varchar(24),
    capacity integer CHECK (capacity IS NULL OR capacity > 0),
    calibration_required boolean NOT NULL DEFAULT true,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    FOREIGN KEY (site_id, geometry_version) REFERENCES site_geometry_version(site_id, geometry_version),
    UNIQUE (geometry_version, object_code),
    CHECK (height_max_m IS NULL OR height_min_m IS NULL OR height_max_m >= height_min_m)
);
COMMENT ON COLUMN spatial_object.geometry_json IS '米制点、线、面、路线、退出线、门扫掠及三维包络；不使用旧百分比坐标参与许可。';

CREATE TABLE physical_resource (
    resource_id varchar(64) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    resource_code varchar(96) NOT NULL,
    resource_type varchar(40) NOT NULL,
    mode_code varchar(24) NOT NULL,
    capacity integer NOT NULL DEFAULT 1 CHECK (capacity > 0),
    spatial_object_id uuid REFERENCES spatial_object(spatial_object_id),
    release_policy jsonb NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    UNIQUE (site_id, resource_code),
    CHECK (mode_code IN ('EXCLUSIVE','SHARED_CAPACITY','COMPATIBILITY_SET'))
);

CREATE TABLE resource_relation (
    resource_relation_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    resource_id varchar(64) NOT NULL REFERENCES physical_resource(resource_id),
    related_resource_id varchar(64) NOT NULL REFERENCES physical_resource(resource_id),
    relation_type varchar(32) NOT NULL,
    compatibility_code varchar(32),
    condition_expression jsonb,
    CHECK (resource_id <> related_resource_id),
    CHECK (relation_type IN ('INTERSECTS','CONFLICTS','DEPENDS_ON','SAME_SILO','SHARED_ROUTE','COMPATIBLE')),
    UNIQUE (resource_id, related_resource_id, relation_type)
);

CREATE TABLE authority_source (
    source_id varchar(128) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    source_type varchar(32) NOT NULL,
    source_role varchar(24) NOT NULL,
    credential_ref varchar(256) NOT NULL,
    status_code varchar(24) NOT NULL DEFAULT 'ACTIVE',
    allowed_object_types jsonb NOT NULL DEFAULT '[]'::jsonb,
    certificate_expires_at timestamp with time zone,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (source_role IN ('AUTHORITATIVE','CORROBORATING','SIMULATION','DISPLAY')),
    CHECK (status_code IN ('ACTIVE','SUSPENDED','REVOKED'))
);
COMMENT ON COLUMN authority_source.credential_ref IS '仅保存密钥管理系统引用，不保存 API Key、口令或私钥。';

-- 2. 点表、事实与质量
CREATE TABLE signal_definition (
    signal_definition_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    signal_key varchar(128) NOT NULL,
    object_id varchar(64) NOT NULL REFERENCES physical_asset(asset_id),
    signal_version varchar(64) NOT NULL,
    value_type varchar(24) NOT NULL,
    value_schema jsonb NOT NULL,
    unit_code varchar(24),
    allowed_units jsonb,
    range_min numeric(24,8),
    range_max numeric(24,8),
    required_dimensions jsonb,
    max_age_ms integer NOT NULL CHECK (max_age_ms > 0),
    sample_interval_ms integer CHECK (sample_interval_ms IS NULL OR sample_interval_ms > 0),
    authority_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    corroborating_sources jsonb NOT NULL DEFAULT '[]'::jsonb,
    quality_policy jsonb NOT NULL,
    positive_evidence_required boolean NOT NULL DEFAULT false,
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (site_id, signal_key, object_id, signal_version),
    CHECK (range_max IS NULL OR range_min IS NULL OR range_max >= range_min)
);

CREATE TABLE fact_inbox (
    event_id varchar(128) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    signal_definition_id uuid REFERENCES signal_definition(signal_definition_id),
    stream_id varchar(128) NOT NULL,
    source_session_id varchar(128) NOT NULL,
    seq bigint NOT NULL CHECK (seq > 0),
    object_id varchar(64) NOT NULL,
    signal_key varchar(128) NOT NULL,
    ts_event timestamp with time zone NOT NULL,
    ts_ingest timestamp with time zone NOT NULL DEFAULT now(),
    quality_code varchar(16) NOT NULL,
    cached boolean NOT NULL DEFAULT false,
    simulated boolean NOT NULL DEFAULT false,
    full_snapshot boolean NOT NULL DEFAULT false,
    value jsonb,
    raw_payload jsonb NOT NULL,
    request_hash varchar(128) NOT NULL,
    accept_status varchar(24) NOT NULL,
    reason_code varchar(96),
    trace_id varchar(128),
    CHECK (quality_code IN ('GOOD','UNCERTAIN','BAD','STALE')),
    CHECK (accept_status IN ('ACCEPTED','DUPLICATE','OUT_OF_ORDER','REJECTED','QUARANTINED')),
    UNIQUE (source_id, stream_id, source_session_id, seq)
);
COMMENT ON TABLE fact_inbox IS '原始事实接收记录，缓存补传只用于历史归档，不刷新许可当前态。';

CREATE TABLE current_fact (
    current_fact_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    signal_definition_id uuid NOT NULL REFERENCES signal_definition(signal_definition_id),
    object_id varchar(64) NOT NULL,
    signal_key varchar(128) NOT NULL,
    latest_event_id varchar(128) NOT NULL REFERENCES fact_inbox(event_id),
    stream_id varchar(128) NOT NULL,
    source_session_id varchar(128) NOT NULL,
    seq bigint NOT NULL,
    source_id varchar(128) NOT NULL,
    value jsonb NOT NULL,
    normalized_value jsonb NOT NULL,
    unit_code varchar(24),
    geometry_version varchar(64) REFERENCES site_geometry_version(geometry_version),
    calibration_id uuid REFERENCES coordinate_calibration(calibration_id),
    accuracy_m numeric(12,6),
    quality_code varchar(16) NOT NULL,
    usable boolean NOT NULL,
    ts_event timestamp with time zone NOT NULL,
    fresh_until timestamp with time zone NOT NULL,
    received_at timestamp with time zone NOT NULL,
    version_no bigint NOT NULL CHECK (version_no > 0),
    session_snapshot_complete boolean NOT NULL DEFAULT false,
    heartbeat_at timestamp with time zone,
    UNIQUE (signal_definition_id),
    CHECK (quality_code IN ('GOOD','UNCERTAIN','BAD','STALE')),
    CHECK (fresh_until >= ts_event)
);
CREATE INDEX ix_current_fact_object ON current_fact(site_id, object_id, signal_key);
CREATE INDEX ix_current_fact_expiry ON current_fact(fresh_until) WHERE usable;

CREATE TABLE source_stream_state (
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    stream_id varchar(128) NOT NULL,
    source_session_id varchar(128) NOT NULL,
    last_seq bigint NOT NULL CHECK (last_seq > 0),
    last_ts_event timestamp with time zone NOT NULL,
    snapshot_complete boolean NOT NULL DEFAULT false,
    heartbeat_at timestamp with time zone,
    state_code varchar(24) NOT NULL,
    updated_at timestamp with time zone NOT NULL DEFAULT now(),
    PRIMARY KEY (source_id, stream_id, source_session_id),
    CHECK (state_code IN ('STARTING','LIVE','STALE','RETIRED','REJECTED'))
);

CREATE TABLE fact_history_index (
    history_index_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    signal_definition_id uuid NOT NULL REFERENCES signal_definition(signal_definition_id),
    object_id varchar(64) NOT NULL,
    partition_start timestamp with time zone NOT NULL,
    partition_end timestamp with time zone NOT NULL,
    storage_uri varchar(512) NOT NULL,
    content_hash varchar(128) NOT NULL,
    record_count bigint NOT NULL CHECK (record_count >= 0),
    first_event_id varchar(128),
    last_event_id varchar(128),
    expires_at timestamp with time zone NOT NULL,
    archived_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (partition_end > partition_start)
);
-- 3. 配置、工艺模板和发布
CREATE TABLE change_bundle (
    bundle_id varchar(64) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    bundle_type varchar(32) NOT NULL,
    version_no varchar(64) NOT NULL,
    payload jsonb NOT NULL,
    payload_hash varchar(128) NOT NULL,
    validation_result jsonb NOT NULL,
    simulation_evidence_ref varchar(256),
    state_code varchar(24) NOT NULL DEFAULT 'DRAFT',
    submitted_by varchar(64),
    approved_by varchar(64),
    published_by varchar(64),
    approved_at timestamp with time zone,
    safety_approved_by varchar(64),
    admin_approved_by varchar(64),
    published_at timestamp with time zone,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (site_id, bundle_type, version_no),
    CHECK (bundle_type IN ('SITE','GEOMETRY','ASSET','SIGNAL','PROCESS','RULE','MODEL','PARAMETER','PERMISSION','RECOVERY')),
    CHECK (state_code IN ('DRAFT','VALIDATED','SIMULATED','PENDING_APPROVAL','APPROVED','REJECTED','PUBLISHED','RETIRED')),
    CHECK (approved_by IS NULL OR submitted_by IS NULL OR approved_by <> submitted_by),
    CHECK (published_by IS NULL OR approved_by IS NULL OR published_by <> approved_by),
    CHECK (safety_approved_by IS NULL OR admin_approved_by IS NULL OR safety_approved_by <> admin_approved_by)
);

CREATE TABLE parameter_definition (
    parameter_key varchar(128) PRIMARY KEY,
    value_type varchar(24) NOT NULL,
    unit_code varchar(24),
    range_min numeric(24,8),
    range_max numeric(24,8),
    bound_direction varchar(16),
    hard_limit boolean NOT NULL DEFAULT false,
    description text NOT NULL,
    CHECK (range_max IS NULL OR range_min IS NULL OR range_max >= range_min),
    CHECK (bound_direction IS NULL OR bound_direction IN ('MIN','MAX','EXACT'))
);

CREATE TABLE parameter_value (
    parameter_value_id uuid PRIMARY KEY,
    bundle_id varchar(64) NOT NULL REFERENCES change_bundle(bundle_id),
    parameter_key varchar(128) NOT NULL REFERENCES parameter_definition(parameter_key),
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    asset_id varchar(64) REFERENCES physical_asset(asset_id),
    spatial_object_id uuid REFERENCES spatial_object(spatial_object_id),
    value_json jsonb NOT NULL,
    numeric_value numeric(24,8),
    unit_code varchar(24)
);
CREATE UNIQUE INDEX uq_parameter_value_asset ON parameter_value(bundle_id, parameter_key, asset_id) WHERE asset_id IS NOT NULL;
CREATE UNIQUE INDEX uq_parameter_value_area ON parameter_value(bundle_id, parameter_key, spatial_object_id) WHERE spatial_object_id IS NOT NULL;
CREATE UNIQUE INDEX uq_parameter_value_site ON parameter_value(bundle_id, parameter_key, site_id) WHERE asset_id IS NULL AND spatial_object_id IS NULL;

CREATE TABLE config_activation (
    activation_id uuid PRIMARY KEY,
    bundle_id varchar(64) NOT NULL REFERENCES change_bundle(bundle_id),
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    site_epoch bigint NOT NULL,
    scope_definition jsonb NOT NULL,
    state_code varchar(24) NOT NULL,
    activated_at timestamp with time zone,
    scope_hash varchar(128) NOT NULL,
    superseded_by uuid REFERENCES config_activation(activation_id),
    rollback_of uuid REFERENCES config_activation(activation_id),
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (state_code IN ('PENDING','SYNCING','ACTIVE','PARTIAL_FAILED','FROZEN','ROLLED_BACK','RETIRED'))
);
CREATE INDEX ix_config_activation_bundle ON config_activation(site_id, bundle_id, activated_at DESC);

CREATE TABLE executor_config_ack (
    config_ack_id uuid PRIMARY KEY,
    activation_id uuid NOT NULL REFERENCES config_activation(activation_id),
    executor_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    expected_version varchar(64) NOT NULL,
    observed_version varchar(64),
    state_code varchar(24) NOT NULL,
    acknowledged_at timestamp with time zone,
    detail jsonb,
    UNIQUE (activation_id, executor_source_id),
    CHECK (state_code IN ('PENDING','ACKNOWLEDGED','MISMATCH','TIMEOUT','FAILED'))
);

CREATE TABLE process_template (
    process_template_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    process_code varchar(64) NOT NULL,
    process_version varchar(64) NOT NULL,
    chain_code varchar(8) NOT NULL,
    bundle_id varchar(64) NOT NULL REFERENCES change_bundle(bundle_id),
    state_code varchar(24) NOT NULL DEFAULT 'DRAFT',
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (site_id, process_code, process_version),
    CHECK (chain_code IN ('G','T','B','C','W')),
    CHECK (state_code IN ('DRAFT','VALIDATED','ACTIVE','RETIRED'))
);

CREATE TABLE step_definition (
    step_definition_id uuid PRIMARY KEY,
    process_template_id uuid NOT NULL REFERENCES process_template(process_template_id),
    step_code varchar(16) NOT NULL,
    step_name varchar(128) NOT NULL,
    sequence_no integer NOT NULL CHECK (sequence_no > 0),
    repeatable boolean NOT NULL DEFAULT false,
    occurrence_policy jsonb,
    branch_expression jsonb,
    applicable_expression jsonb,
    required boolean NOT NULL DEFAULT true,
    completion_policy jsonb NOT NULL,
    resource_policy jsonb NOT NULL,
    UNIQUE (process_template_id, step_code),
    UNIQUE (process_template_id, sequence_no)
);

CREATE TABLE action_definition (
    action_definition_id uuid PRIMARY KEY,
    step_definition_id uuid NOT NULL REFERENCES step_definition(step_definition_id),
    action_code varchar(96) NOT NULL,
    action_name varchar(128) NOT NULL,
    action_type varchar(48) NOT NULL,
    executor_type varchar(40) NOT NULL,
    sequence_no integer NOT NULL CHECK (sequence_no > 0),
    condition_template jsonb NOT NULL,
    completion_template jsonb NOT NULL,
    hold_condition_template jsonb NOT NULL,
    resource_template jsonb NOT NULL,
    action_timeout_ms integer NOT NULL CHECK (action_timeout_ms > 0),
    UNIQUE (step_definition_id, action_code),
    UNIQUE (step_definition_id, sequence_no)
);

CREATE TABLE step_predecessor (
    step_definition_id uuid NOT NULL REFERENCES step_definition(step_definition_id),
    predecessor_step_id uuid NOT NULL REFERENCES step_definition(step_definition_id),
    condition_expression jsonb,
    PRIMARY KEY (step_definition_id, predecessor_step_id),
    CHECK (step_definition_id <> predecessor_step_id)
);

CREATE TABLE config_validation_issue (
    issue_id uuid PRIMARY KEY,
    bundle_id varchar(64) NOT NULL REFERENCES change_bundle(bundle_id),
    severity varchar(16) NOT NULL,
    issue_code varchar(96) NOT NULL,
    object_ref varchar(256),
    detail jsonb NOT NULL,
    resolved_at timestamp with time zone,
    CHECK (severity IN ('INFO','WARNING','ERROR'))
);

-- 4. 任务、步骤与动作实例
CREATE TABLE task_binding (
    task_binding_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    task_id varchar(128) NOT NULL,
    task_revision integer NOT NULL CHECK (task_revision > 0),
    process_template_id uuid NOT NULL REFERENCES process_template(process_template_id),
    source_system varchar(40) NOT NULL,
    source_task_id varchar(128) NOT NULL,
    business_goal jsonb NOT NULL,
    participant_bindings jsonb NOT NULL,
    object_bindings jsonb NOT NULL,
    route_bindings jsonb NOT NULL,
    executor_bindings jsonb NOT NULL,
    state_code varchar(24) NOT NULL,
    registered_at timestamp with time zone NOT NULL DEFAULT now(),
    supersedes_task_binding_id uuid REFERENCES task_binding(task_binding_id),
    UNIQUE (site_id, task_id, task_revision),
    UNIQUE (source_system, source_task_id, task_revision),
    CHECK (state_code IN ('REGISTERED','ACTIVE','FROZEN','COMPLETED','CANCELLED','SUPERSEDED'))
);

CREATE TABLE step_instance (
    step_instance_id uuid PRIMARY KEY,
    task_binding_id uuid NOT NULL REFERENCES task_binding(task_binding_id),
    step_definition_id uuid NOT NULL REFERENCES step_definition(step_definition_id),
    occurrence_no integer NOT NULL DEFAULT 1 CHECK (occurrence_no > 0),
    occurrence_key varchar(128),
    state_code varchar(24) NOT NULL DEFAULT 'PENDING',
    applicable_state varchar(16) NOT NULL DEFAULT 'APPLICABLE',
    started_at timestamp with time zone,
    completed_at timestamp with time zone,
    UNIQUE (task_binding_id, step_definition_id, occurrence_no),
    CHECK (state_code IN ('PENDING','READY','IN_PROGRESS','BLOCKED','COMPLETED','CANCELLED','ISOLATED')),
    CHECK (applicable_state IN ('APPLICABLE','NOT_APPLICABLE','UNKNOWN'))
);
CREATE UNIQUE INDEX uq_step_occurrence_key ON step_instance(task_binding_id, occurrence_key) WHERE occurrence_key IS NOT NULL;

CREATE TABLE action_instance (
    action_instance_id varchar(128) PRIMARY KEY,
    step_instance_id uuid NOT NULL REFERENCES step_instance(step_instance_id),
    action_definition_id uuid NOT NULL REFERENCES action_definition(action_definition_id),
    site_id varchar(64) NOT NULL,
    task_id varchar(128) NOT NULL,
    task_revision integer NOT NULL,
    executor_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    source_zone_id varchar(64),
    target_zone_id varchar(64),
    object_refs jsonb NOT NULL,
    route_refs jsonb NOT NULL,
    personnel_roles jsonb NOT NULL,
    state_code varchar(24) NOT NULL DEFAULT 'REQUESTED',
    requested_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (state_code IN ('REQUESTED','AUTHORIZED','IN_PROGRESS','COMPLETED','BLOCKED','REVOKED','CANCELLED','UNKNOWN'))
);

CREATE TABLE action_predecessor (
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    predecessor_action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    required boolean NOT NULL DEFAULT true,
    PRIMARY KEY (action_instance_id, predecessor_action_instance_id),
    CHECK (action_instance_id <> predecessor_action_instance_id)
);

-- 5. 评估、许可、一次启动与完成
CREATE TABLE permit_request (
    permit_request_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL,
    source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    request_id varchar(128) NOT NULL,
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    requested_action varchar(64) NOT NULL,
    requested_at timestamp with time zone NOT NULL,
    predecessor_receipt_ids jsonb NOT NULL DEFAULT '[]'::jsonb,
    request_payload jsonb NOT NULL,
    request_hash varchar(128) NOT NULL,
    received_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (source_id, request_id)
);

CREATE TABLE assessment (
    assessment_id uuid PRIMARY KEY,
    permit_request_id uuid REFERENCES permit_request(permit_request_id),
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    assessment_seq integer NOT NULL CHECK (assessment_seq > 0),
    assessment_kind varchar(24) NOT NULL,
    decision varchar(16) NOT NULL,
    rule_version varchar(64) NOT NULL,
    parameter_version varchar(64) NOT NULL,
    model_version varchar(64),
    fact_snapshot jsonb NOT NULL,
    risk_results jsonb NOT NULL,
    input_quality jsonb NOT NULL,
    blocking_reasons jsonb NOT NULL DEFAULT '[]'::jsonb,
    assessed_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (assessment_kind IN ('REQUEST','START','CONTINUOUS','COMPLETION','RECOVERY')),
    CHECK (decision IN ('PASS','HOLD','UNKNOWN'))
);
CREATE UNIQUE INDEX uq_assessment_request_seq ON assessment(permit_request_id, assessment_seq) WHERE permit_request_id IS NOT NULL;

CREATE TABLE condition_result (
    condition_result_id uuid PRIMARY KEY,
    assessment_id uuid NOT NULL REFERENCES assessment(assessment_id),
    condition_key varchar(128) NOT NULL,
    object_id varchar(128),
    required boolean NOT NULL,
    expected_value jsonb,
    observed_value jsonb,
    unit_code varchar(24),
    source_id varchar(128),
    ts_event timestamp with time zone,
    quality_code varchar(16),
    result_code varchar(16) NOT NULL,
    reason_code varchar(96),
    evidence_ref varchar(256),
    CHECK (quality_code IS NULL OR quality_code IN ('GOOD','UNCERTAIN','BAD','STALE')),
    CHECK (result_code IN ('PASS','FAIL','UNKNOWN'))
);
CREATE UNIQUE INDEX uq_condition_assessment_object ON condition_result(assessment_id, condition_key, object_id) WHERE object_id IS NOT NULL;
CREATE UNIQUE INDEX uq_condition_assessment_no_object ON condition_result(assessment_id, condition_key) WHERE object_id IS NULL;
CREATE TABLE permit (
    permit_id varchar(128) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    site_epoch bigint NOT NULL CHECK (site_epoch > 0),
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    permit_request_id uuid NOT NULL UNIQUE REFERENCES permit_request(permit_request_id),
    assessment_id uuid NOT NULL UNIQUE REFERENCES assessment(assessment_id),
    permit_revision integer NOT NULL DEFAULT 1 CHECK (permit_revision > 0),
    executor_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    state_code varchar(32) NOT NULL DEFAULT 'ISSUED',
    issued_at timestamp with time zone NOT NULL,
    valid_until timestamp with time zone NOT NULL,
    ready_at timestamp with time zone,
    started_at timestamp with time zone,
    completed_at timestamp with time zone,
    revoked_at timestamp with time zone,
    expired_at timestamp with time zone,
    cancelled_at timestamp with time zone,
    revocation_reasons jsonb,
    continuous_requirements jsonb NOT NULL,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (state_code IN ('ISSUED','READY','START_AUTHORIZED','IN_PROGRESS','COMPLETED','REVOKED','EXPIRED','CANCELLED')),
    CHECK (valid_until > issued_at)
);
CREATE UNIQUE INDEX uq_active_permit_action ON permit(action_instance_id)
    WHERE state_code IN ('ISSUED','READY','START_AUTHORIZED','IN_PROGRESS');

CREATE TABLE permit_condition_snapshot (
    permit_id varchar(128) NOT NULL REFERENCES permit(permit_id),
    condition_result_id uuid NOT NULL UNIQUE REFERENCES condition_result(condition_result_id),
    PRIMARY KEY (permit_id, condition_result_id)
);

CREATE TABLE permit_predecessor_receipt (
    permit_id varchar(128) NOT NULL REFERENCES permit(permit_id),
    receipt_id varchar(128) NOT NULL,
    verified_at timestamp with time zone NOT NULL,
    PRIMARY KEY (permit_id, receipt_id)
);

CREATE TABLE start_claim (
    start_id varchar(128) PRIMARY KEY,
    permit_id varchar(128) NOT NULL REFERENCES permit(permit_id),
    executor_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    start_request_id varchar(128) NOT NULL,
    site_epoch bigint NOT NULL CHECK (site_epoch > 0),
    permit_revision integer NOT NULL CHECK (permit_revision > 0),
    task_revision integer NOT NULL CHECK (task_revision > 0),
    execution_node_id varchar(128) NOT NULL,
    start_assessment_id uuid NOT NULL REFERENCES assessment(assessment_id),
    request_hash varchar(128) NOT NULL,
    state_code varchar(24) NOT NULL,
    registered_at timestamp with time zone NOT NULL DEFAULT now(),
    valid_until timestamp with time zone NOT NULL,
    execution_observed_at timestamp with time zone,
    response_outcome varchar(24) NOT NULL DEFAULT 'RETURNED',
    UNIQUE (executor_source_id, start_request_id),
    CHECK (state_code IN ('AUTHORIZED','OBSERVED','FROZEN','EXPIRED','REVOKED','CONSUMED')),
    CHECK (response_outcome IN ('RETURNED','LOST','UNKNOWN'))
);
-- 同一许可的重试回查原登记；即使旧登记已消费或到期，也不能用原许可再启动。
CREATE UNIQUE INDEX uq_start_permit ON start_claim(permit_id);

CREATE TABLE permit_revocation (
    revocation_id uuid PRIMARY KEY,
    permit_id varchar(128) NOT NULL REFERENCES permit(permit_id),
    permit_revision integer NOT NULL CHECK (permit_revision > 0),
    trigger_type varchar(24) NOT NULL,
    reason_codes jsonb NOT NULL,
    affected_scope jsonb NOT NULL,
    assessment_id uuid REFERENCES assessment(assessment_id),
    initiated_by varchar(128) NOT NULL,
    initiated_at timestamp with time zone NOT NULL DEFAULT now(),
    physical_disposition varchar(24) NOT NULL DEFAULT 'UNKNOWN',
    CHECK (trigger_type IN ('RULE','TIMEOUT','TASK_CHANGE','MANUAL','EPOCH_CHANGE','SOURCE_FAILURE','SAFETY_PROTECTION')),
    CHECK (physical_disposition IN ('UNKNOWN','NOT_STARTED','NOTIFIED','STOP_REQUESTED','STOPPED','CLEARED','OCCUPANCY_RETAINED'))
);

-- 6. 资源预约、实测占用和持续工况
CREATE TABLE reservation (
    reservation_id uuid PRIMARY KEY,
    resource_id varchar(64) NOT NULL REFERENCES physical_resource(resource_id),
    permit_id varchar(128) NOT NULL REFERENCES permit(permit_id),
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    reservation_kind varchar(24) NOT NULL,
    quantity integer NOT NULL DEFAULT 1 CHECK (quantity > 0),
    state_code varchar(24) NOT NULL,
    reserved_at timestamp with time zone NOT NULL DEFAULT now(),
    released_at timestamp with time zone,
    release_evidence_ref varchar(256),
    CHECK (reservation_kind IN ('REQUESTED','PREALLOCATED','STARTED')),
    CHECK (state_code IN ('ACTIVE','RELEASED','FROZEN','TRANSFERRED','CANCELLED'))
);
CREATE INDEX ix_reservation_resource_active ON reservation(resource_id, state_code) WHERE state_code IN ('ACTIVE','FROZEN');

CREATE TABLE observed_occupancy (
    occupancy_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    resource_id varchar(64) NOT NULL REFERENCES physical_resource(resource_id),
    object_id varchar(128) NOT NULL,
    task_binding_id uuid REFERENCES task_binding(task_binding_id),
    permit_id varchar(128) REFERENCES permit(permit_id),
    occupancy_kind varchar(24) NOT NULL,
    state_code varchar(24) NOT NULL,
    first_observed_at timestamp with time zone NOT NULL,
    last_observed_at timestamp with time zone NOT NULL,
    source_fact_event_id varchar(128) REFERENCES fact_inbox(event_id),
    release_evidence_ref varchar(256),
    released_at timestamp with time zone,
    uncertainty_reason varchar(128),
    CHECK (occupancy_kind IN ('PERSON','VEHICLE','TRAIN','MATERIAL','EQUIPMENT','RESIDUAL_MATERIAL','ISOLATION','UNKNOWN')),
    CHECK (state_code IN ('OBSERVED','RELEASE_PENDING','RELEASED','ISOLATED','UNKNOWN'))
);
CREATE INDEX ix_occupancy_resource_open ON observed_occupancy(resource_id, state_code)
    WHERE state_code IN ('OBSERVED','RELEASE_PENDING','ISOLATED','UNKNOWN');

CREATE TABLE resource_lock_audit (
    resource_lock_audit_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    site_epoch bigint NOT NULL,
    lock_order integer NOT NULL CHECK (lock_order > 0),
    resource_ids jsonb NOT NULL,
    request_ref varchar(128) NOT NULL,
    outcome_code varchar(32) NOT NULL,
    fact_versions jsonb NOT NULL,
    config_versions jsonb NOT NULL,
    occurred_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (outcome_code IN ('ACQUIRED','CONFLICT','ROLLED_BACK','STALE_FACT','STALE_EPOCH','RELEASED'))
);

CREATE TABLE operation_guard (
    guard_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    task_binding_id uuid NOT NULL REFERENCES task_binding(task_binding_id),
    permit_id varchar(128) REFERENCES permit(permit_id),
    guard_type varchar(40) NOT NULL,
    object_refs jsonb NOT NULL,
    guard_conditions jsonb NOT NULL,
    state_code varchar(24) NOT NULL,
    established_at timestamp with time zone NOT NULL,
    last_assessment_id uuid REFERENCES assessment(assessment_id),
    ended_at timestamp with time zone,
    end_evidence_refs jsonb,
    CHECK (guard_type IN ('LOAD_ATTACHED','VEHICLE_PRESENT','DUST_COLLECTION','VALVE_OPEN','MATERIAL_FLOWING','PERSON_IN_AREA','ROUTE_OCCUPIED','UTILITY_ISOLATED','CUSTOM')),
    CHECK (state_code IN ('ACTIVE','FAILING','EXIT_PENDING','ENDED','UNKNOWN'))
);
CREATE INDEX ix_guard_active ON operation_guard(site_id, task_binding_id) WHERE state_code IN ('ACTIVE','FAILING','EXIT_PENDING','UNKNOWN');

-- 7. 实际动作、完成凭据与恢复
CREATE TABLE action_event (
    action_event_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    event_id varchar(128) NOT NULL,
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    permit_id varchar(128) REFERENCES permit(permit_id),
    start_id varchar(128) REFERENCES start_claim(start_id),
    task_revision integer NOT NULL CHECK (task_revision > 0),
    seq bigint NOT NULL CHECK (seq > 0),
    event_type varchar(32) NOT NULL,
    ts_event timestamp with time zone NOT NULL,
    physical_state jsonb,
    evidence_refs jsonb NOT NULL DEFAULT '[]'::jsonb,
    payload jsonb NOT NULL,
    request_hash varchar(128) NOT NULL,
    received_at timestamp with time zone NOT NULL DEFAULT now(),
    accept_status varchar(24) NOT NULL,
    reason_code varchar(96),
    UNIQUE (source_id, event_id),
    CHECK (event_type IN ('command_issued','command_accepted','motion_started','physical_state','step_completed','failed','timeout','rejected')),
    CHECK (accept_status IN ('ACCEPTED','DUPLICATE','REJECTED','LATE_FOR_RECONCILIATION'))
);
CREATE INDEX ix_action_event_action_time ON action_event(action_instance_id, ts_event, seq);

CREATE TABLE completion_receipt (
    receipt_id varchar(128) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    task_id varchar(128) NOT NULL,
    task_revision integer NOT NULL CHECK (task_revision > 0),
    step_instance_id uuid NOT NULL REFERENCES step_instance(step_instance_id),
    action_instance_id varchar(128) NOT NULL REFERENCES action_instance(action_instance_id),
    permit_id varchar(128) NOT NULL REFERENCES permit(permit_id),
    start_id varchar(128) NOT NULL REFERENCES start_claim(start_id),
    completion_assessment_id uuid NOT NULL REFERENCES assessment(assessment_id),
    verified_at timestamp with time zone NOT NULL,
    object_bindings jsonb NOT NULL,
    evidence_refs jsonb NOT NULL,
    exit_evidence_refs jsonb NOT NULL,
    payload_hash varchar(128) NOT NULL,
    UNIQUE (action_instance_id)
);

CREATE TABLE receipt_correction (
    correction_id uuid PRIMARY KEY,
    receipt_id varchar(128) NOT NULL REFERENCES completion_receipt(receipt_id),
    correction_type varchar(24) NOT NULL,
    reason_code varchar(96) NOT NULL,
    correction_payload jsonb NOT NULL,
    corrected_by varchar(64) NOT NULL,
    reviewer_ids jsonb NOT NULL,
    evidence_refs jsonb NOT NULL,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (correction_type IN ('ANNOTATION','INVALIDATION','RECONCILED_COMPLETION'))
);
COMMENT ON TABLE completion_receipt IS '物理证据核验后的不可变完成凭据；撤销或更正只能追加 receipt_correction。';
CREATE TABLE reconciliation (
    reconciliation_id varchar(128) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    task_binding_id uuid NOT NULL REFERENCES task_binding(task_binding_id),
    permit_id varchar(128) REFERENCES permit(permit_id),
    action_instance_id varchar(128) REFERENCES action_instance(action_instance_id),
    permit_revision integer,
    reason_code varchar(96) NOT NULL,
    physical_outcome varchar(32) NOT NULL,
    observed_occupancy_state jsonb NOT NULL,
    evidence_refs jsonb NOT NULL,
    reviewer_ids jsonb NOT NULL,
    state_code varchar(24) NOT NULL DEFAULT 'OPEN',
    opened_at timestamp with time zone NOT NULL DEFAULT now(),
    closed_at timestamp with time zone,
    new_permit_allowed boolean NOT NULL DEFAULT false,
    CHECK (physical_outcome IN ('NOT_STARTED','STOPPED','COMPLETED','UNKNOWN','OCCUPANCY_RETAINED')),
    CHECK (state_code IN ('OPEN','REVIEW_PENDING','CLOSED','REJECTED'))
);

CREATE TABLE manual_evidence (
    manual_evidence_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    task_binding_id uuid REFERENCES task_binding(task_binding_id),
    action_instance_id varchar(128) REFERENCES action_instance(action_instance_id),
    evidence_type varchar(32) NOT NULL,
    area_object_id uuid REFERENCES spatial_object(spatial_object_id),
    person_id varchar(64) NOT NULL,
    person_role varchar(40) NOT NULL,
    evidence_payload jsonb NOT NULL,
    captured_at timestamp with time zone NOT NULL,
    valid_until timestamp with time zone NOT NULL,
    status_code varchar(24) NOT NULL DEFAULT 'ACTIVE',
    cannot_replace_signals jsonb NOT NULL DEFAULT '[]'::jsonb,
    CHECK (evidence_type IN ('PHOTO','CLEARANCE','PRESENCE','EXIT','TOOL_COUNT','INSPECTION','ISOLATION','GUARDIAN','OTHER')),
    CHECK (status_code IN ('ACTIVE','EXPIRED','REVOKED','REJECTED')),
    CHECK (valid_until > captured_at)
);

CREATE TABLE evidence_review (
    evidence_review_id uuid PRIMARY KEY,
    manual_evidence_id uuid NOT NULL REFERENCES manual_evidence(manual_evidence_id),
    reviewer_id varchar(64) NOT NULL,
    reviewer_role varchar(40) NOT NULL,
    review_result varchar(16) NOT NULL,
    reviewed_at timestamp with time zone NOT NULL DEFAULT now(),
    comment_text text,
    UNIQUE (manual_evidence_id, reviewer_id),
    CHECK (review_result IN ('APPROVED','REJECTED'))
);

-- 8. 可靠消息与接收确认
CREATE TABLE event_outbox (
    message_id varchar(128) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    aggregate_type varchar(32) NOT NULL,
    aggregate_id varchar(128) NOT NULL,
    aggregate_revision integer NOT NULL CHECK (aggregate_revision > 0),
    message_type varchar(48) NOT NULL,
    recipient_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    payload jsonb NOT NULL,
    payload_hash varchar(128) NOT NULL,
    state_code varchar(24) NOT NULL DEFAULT 'PENDING',
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at timestamp with time zone,
    last_attempt_at timestamp with time zone,
    delivery_state varchar(24) NOT NULL DEFAULT 'UNSENT',
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (state_code IN ('PENDING','SENDING','DELIVERED','ACKNOWLEDGED','RETRYING','FAILED','EXPIRED','RECONCILE_REQUIRED')),
    CHECK (delivery_state IN ('UNSENT','HTTP_OK','HTTP_FAILED','UNKNOWN'))
);
CREATE INDEX ix_outbox_dispatch ON event_outbox(state_code, next_attempt_at, created_at);

CREATE TABLE delivery_ack (
    delivery_ack_id uuid PRIMARY KEY,
    message_id varchar(128) NOT NULL REFERENCES event_outbox(message_id),
    recipient_source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    recipient_identity varchar(128) NOT NULL,
    aggregate_revision integer NOT NULL CHECK (aggregate_revision > 0),
    ack_type varchar(24) NOT NULL,
    acked_at timestamp with time zone NOT NULL DEFAULT now(),
    late boolean NOT NULL DEFAULT false,
    request_hash varchar(128) NOT NULL,
    payload jsonb,
    UNIQUE (message_id, recipient_source_id, recipient_identity),
    CHECK (ack_type IN ('RECEIVED','ACCEPTED','REJECTED','RECONCILED'))
);

-- 9. 风险、AI、告警与现场示警
CREATE TABLE risk_event (
    risk_event_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    task_binding_id uuid REFERENCES task_binding(task_binding_id),
    action_instance_id varchar(128) REFERENCES action_instance(action_instance_id),
    risk_type varchar(48) NOT NULL,
    risk_level varchar(16) NOT NULL,
    decision_effect varchar(24) NOT NULL,
    model_version varchar(64),
    input_facts jsonb NOT NULL,
    risk_detail jsonb NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    resolved_at timestamp with time zone,
    CHECK (risk_level IN ('INFO','WARNING','SERIOUS','CRITICAL')),
    CHECK (decision_effect IN ('INFO','ALERT','HOLD','UNKNOWN','REVOKE'))
);

CREATE TABLE ai_observation (
    ai_observation_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    event_id varchar(128) NOT NULL UNIQUE,
    source_id varchar(128) NOT NULL REFERENCES authority_source(source_id),
    camera_asset_id varchar(64) REFERENCES physical_asset(asset_id),
    observation_type varchar(48) NOT NULL,
    model_code varchar(64) NOT NULL,
    model_version varchar(64) NOT NULL,
    confidence numeric(7,6),
    detection_boxes jsonb,
    snapshot_evidence_ref varchar(256),
    observed_at timestamp with time zone NOT NULL,
    review_status varchar(24) NOT NULL DEFAULT 'PENDING',
    reviewer_id varchar(64),
    reviewed_at timestamp with time zone,
    simulated boolean NOT NULL DEFAULT false,
    CHECK (confidence IS NULL OR confidence BETWEEN 0 AND 1),
    CHECK (review_status IN ('PENDING','CONFIRMED','REJECTED','EXPIRED'))
);
COMMENT ON TABLE ai_observation IS 'AI 观测不能单独作为设备动作完成或必需安全信号；人工复核与实际安全条件分别留证。';

CREATE TABLE safety_alert (
    alert_id uuid PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    alert_no varchar(64) NOT NULL UNIQUE,
    risk_event_id uuid REFERENCES risk_event(risk_event_id),
    ai_observation_id uuid REFERENCES ai_observation(ai_observation_id),
    task_binding_id uuid REFERENCES task_binding(task_binding_id),
    permit_id varchar(128) REFERENCES permit(permit_id),
    alert_type varchar(48) NOT NULL,
    severity varchar(16) NOT NULL,
    state_code varchar(32) NOT NULL,
    dedup_key varchar(256) NOT NULL,
    title varchar(256) NOT NULL,
    detail jsonb NOT NULL,
    assignee_id varchar(64),
    occurred_at timestamp with time zone NOT NULL,
    due_at timestamp with time zone,
    closed_at timestamp with time zone,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (severity IN ('INFO','WARNING','SERIOUS','CRITICAL')),
    CHECK (state_code IN ('PENDING_CONFIRM','PENDING_ASSIGNMENT','PENDING_TREATMENT','TREATING','PENDING_REVIEW','CLOSED','CANCELLED','ESCALATED'))
);
CREATE UNIQUE INDEX uq_open_alert_dedup ON safety_alert(site_id, dedup_key) WHERE state_code NOT IN ('CLOSED','CANCELLED');

CREATE TABLE alert_activity (
    alert_activity_id uuid PRIMARY KEY,
    alert_id uuid NOT NULL REFERENCES safety_alert(alert_id),
    activity_seq integer NOT NULL CHECK (activity_seq > 0),
    activity_type varchar(32) NOT NULL,
    from_state varchar(32),
    to_state varchar(32),
    actor_id varchar(64) NOT NULL,
    actor_role varchar(40) NOT NULL,
    evidence_refs jsonb NOT NULL DEFAULT '[]'::jsonb,
    detail jsonb NOT NULL,
    occurred_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (alert_id, activity_seq)
);

CREATE TABLE warning_delivery (
    warning_delivery_id uuid PRIMARY KEY,
    alert_id uuid NOT NULL REFERENCES safety_alert(alert_id),
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    target_type varchar(24) NOT NULL,
    target_id varchar(128) NOT NULL,
    required_for_permit boolean NOT NULL DEFAULT false,
    state_code varchar(24) NOT NULL,
    sent_at timestamp with time zone,
    acknowledged_at timestamp with time zone,
    physical_feedback_ref varchar(256),
    failure_reason varchar(128),
    CHECK (target_type IN ('SOUND_LIGHT','DRIVER_TERMINAL','WEARABLE','WEB','MOBILE','TWIN')),
    CHECK (state_code IN ('PENDING','SENT','ACKNOWLEDGED','PHYSICALLY_CONFIRMED','FAILED','TIMEOUT'))
);

-- 10. 证据、媒体留存和访问审计
CREATE TABLE evidence_object (
    evidence_ref varchar(256) PRIMARY KEY,
    site_id varchar(64) NOT NULL REFERENCES site(site_id),
    evidence_kind varchar(32) NOT NULL,
    storage_uri varchar(512) NOT NULL,
    content_hash varchar(128) NOT NULL,
    media_type varchar(128),
    size_bytes bigint CHECK (size_bytes IS NULL OR size_bytes >= 0),
    captured_at timestamp with time zone,
    source_id varchar(128),
    retention_class varchar(24) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    removed_at timestamp with time zone,
    removal_reason varchar(128),
    metadata jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (evidence_kind IN ('FACT','SNAPSHOT','IMAGE','VIDEO','AUDIO','DOCUMENT','CONFIG','ACTION','AUDIT','ARCHIVE')),
    CHECK (retention_class IN ('LONG_3Y','HIGH_FREQ_90D','MEDIA_180D'))
);

CREATE TABLE evidence_link (
    evidence_link_id uuid PRIMARY KEY,
    evidence_ref varchar(256) NOT NULL REFERENCES evidence_object(evidence_ref),
    entity_type varchar(40) NOT NULL,
    entity_id varchar(128) NOT NULL,
    purpose_code varchar(64) NOT NULL,
    linked_at timestamp with time zone NOT NULL DEFAULT now(),
    UNIQUE (evidence_ref, entity_type, entity_id, purpose_code)
);

CREATE TABLE audit_event (
    audit_event_id uuid PRIMARY KEY,
    site_id varchar(64) REFERENCES site(site_id),
    actor_type varchar(24) NOT NULL,
    actor_id varchar(128) NOT NULL,
    actor_role varchar(40),
    action_code varchar(96) NOT NULL,
    entity_type varchar(40) NOT NULL,
    entity_id varchar(128) NOT NULL,
    request_id varchar(128),
    trace_id varchar(128),
    previous_hash varchar(128),
    event_hash varchar(128) NOT NULL,
    detail jsonb NOT NULL,
    occurred_at timestamp with time zone NOT NULL DEFAULT now(),
    CHECK (actor_type IN ('USER','SERVICE','DEVICE','SYSTEM'))
);
CREATE INDEX ix_audit_entity ON audit_event(entity_type, entity_id, occurred_at);

CREATE TABLE media_access_audit (
    media_access_id uuid PRIMARY KEY,
    evidence_ref varchar(256) NOT NULL REFERENCES evidence_object(evidence_ref),
    accessor_id varchar(64) NOT NULL,
    accessor_role varchar(40) NOT NULL,
    access_type varchar(24) NOT NULL,
    access_result varchar(16) NOT NULL,
    accessed_at timestamp with time zone NOT NULL DEFAULT now(),
    trace_id varchar(128),
    CHECK (access_type IN ('METADATA','PREVIEW','DOWNLOAD','REMOVE')),
    CHECK (access_result IN ('ALLOWED','DENIED','EXPIRED'))
);
-- 配置包在站场、类型、范围内仅一个生效版本；审批与发布分权。
CREATE UNIQUE INDEX uq_active_config_scope ON config_activation(site_id, bundle_id, scope_hash)
    WHERE state_code = 'ACTIVE';

-- 11. 数据库侧最小安全约束
CREATE FUNCTION prevent_safety_mutation() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
BEGIN
    RAISE EXCEPTION '% is append-only; use a correction or audit record', TG_TABLE_NAME;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_completion_receipt_immutable BEFORE UPDATE OR DELETE ON completion_receipt
    FOR EACH ROW EXECUTE PROCEDURE prevent_safety_mutation();
CREATE TRIGGER trg_condition_result_immutable BEFORE UPDATE OR DELETE ON condition_result
    FOR EACH ROW EXECUTE PROCEDURE prevent_safety_mutation();
CREATE TRIGGER trg_audit_event_immutable BEFORE UPDATE OR DELETE ON audit_event
    FOR EACH ROW EXECUTE PROCEDURE prevent_safety_mutation();

CREATE FUNCTION validate_permit_assessment() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_decision varchar(16);
    v_action_instance_id varchar(128);
    v_assessment_kind varchar(24);
BEGIN
    SELECT decision, action_instance_id, assessment_kind
      INTO v_decision, v_action_instance_id, v_assessment_kind
      FROM assessment WHERE assessment_id = NEW.assessment_id;
    IF NOT EXISTS (SELECT 1 FROM assessment WHERE assessment_id = NEW.assessment_id) THEN
        RAISE EXCEPTION 'Permit assessment % does not exist', NEW.assessment_id;
    END IF;
    IF v_decision IS DISTINCT FROM 'PASS'
       OR v_action_instance_id IS DISTINCT FROM NEW.action_instance_id
       OR v_assessment_kind IS DISTINCT FROM 'REQUEST' THEN
        RAISE EXCEPTION 'A permit requires a REQUEST PASS assessment for the same action instance';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_permit_requires_pass BEFORE INSERT OR UPDATE OF assessment_id, action_instance_id ON permit
    FOR EACH ROW EXECUTE PROCEDURE validate_permit_assessment();

CREATE FUNCTION validate_current_fact_source() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_simulated boolean;
    v_cached boolean;
    v_accept_status varchar(24);
BEGIN
    SELECT simulated, cached, accept_status INTO v_simulated, v_cached, v_accept_status
      FROM fact_inbox WHERE event_id = NEW.latest_event_id;
    IF NOT EXISTS (SELECT 1 FROM fact_inbox WHERE event_id = NEW.latest_event_id) THEN
        RAISE EXCEPTION 'Current fact source event % does not exist', NEW.latest_event_id;
    END IF;
    IF v_simulated IS NULL OR v_cached IS NULL OR v_accept_status IS NULL
       OR v_simulated OR v_cached OR v_accept_status <> 'ACCEPTED' THEN
        RAISE EXCEPTION 'Simulation, cached replay or rejected fact cannot update production current_fact';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_current_fact_production_source BEFORE INSERT OR UPDATE OF latest_event_id ON current_fact
    FOR EACH ROW EXECUTE PROCEDURE validate_current_fact_source();

CREATE FUNCTION validate_assessment_decision() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_failed integer;
    v_unknown integer;
BEGIN
    IF NEW.decision = 'PASS' AND NOT EXISTS (
        SELECT 1 FROM condition_result WHERE assessment_id = NEW.assessment_id
    ) THEN
        RAISE EXCEPTION 'A PASS assessment must have explicit condition results';
    END IF;
    IF NEW.decision = 'PASS' AND EXISTS (
        SELECT 1 FROM condition_result
         WHERE assessment_id = NEW.assessment_id AND required AND result_code <> 'PASS'
    ) THEN
        RAISE EXCEPTION 'A required non-PASS condition cannot produce PASS';
    END IF;
    IF NEW.decision = 'HOLD' AND NOT EXISTS (
        SELECT 1 FROM condition_result
         WHERE assessment_id = NEW.assessment_id AND required AND result_code = 'FAIL'
    ) THEN
        RAISE EXCEPTION 'HOLD requires at least one known failed required condition';
    END IF;
    IF NEW.decision = 'UNKNOWN' AND (
        EXISTS (SELECT 1 FROM condition_result
                 WHERE assessment_id = NEW.assessment_id AND required AND result_code = 'FAIL')
        OR NOT EXISTS (SELECT 1 FROM condition_result
                        WHERE assessment_id = NEW.assessment_id AND required AND result_code = 'UNKNOWN')
    ) THEN
        RAISE EXCEPTION 'UNKNOWN requires unknown conditions and no known required failure';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER trg_assessment_decision_complete
    AFTER INSERT ON assessment DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE PROCEDURE validate_assessment_decision();

CREATE FUNCTION validate_permit_writer_epoch() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_current_epoch bigint;
BEGIN
    SELECT current_writer_epoch INTO v_current_epoch FROM site WHERE site_id = NEW.site_id FOR UPDATE;
    IF v_current_epoch IS NULL OR v_current_epoch <> NEW.site_epoch THEN
        RAISE EXCEPTION 'Permit write rejected: stale site writer epoch';
    END IF;
    IF TG_OP = 'INSERT' AND NEW.state_code <> 'ISSUED' THEN
        RAISE EXCEPTION 'A new permit must begin in ISSUED state';
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.state_code IN ('COMPLETED','REVOKED','EXPIRED','CANCELLED') THEN
        RAISE EXCEPTION 'A terminal permit cannot be reused';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_permit_writer_epoch BEFORE INSERT OR UPDATE ON permit
    FOR EACH ROW EXECUTE PROCEDURE validate_permit_writer_epoch();

CREATE FUNCTION validate_start_claim() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_permit_state varchar(32);
    v_permit_epoch bigint;
    v_permit_revision integer;
    v_task_revision integer;
    v_executor varchar(128);
    v_permit_valid_until timestamp with time zone;
    v_assessment_action varchar(128);
    v_assessment_decision varchar(16);
    v_assessment_kind varchar(24);
BEGIN
    SELECT p.state_code, p.site_epoch, p.permit_revision, a.task_revision,
           p.executor_source_id, p.valid_until, a.action_instance_id
      INTO v_permit_state, v_permit_epoch, v_permit_revision, v_task_revision,
           v_executor, v_permit_valid_until, v_assessment_action
      FROM permit p JOIN action_instance a ON a.action_instance_id = p.action_instance_id
     WHERE p.permit_id = NEW.permit_id FOR UPDATE OF p;
    SELECT action_instance_id, decision, assessment_kind
      INTO v_assessment_action, v_assessment_decision, v_assessment_kind
      FROM assessment WHERE assessment_id = NEW.start_assessment_id;
    IF NEW.state_code <> 'AUTHORIZED' OR NEW.valid_until <= clock_timestamp()
       OR NEW.valid_until > clock_timestamp() + interval '2 seconds'
       OR v_permit_state IS NULL OR v_permit_epoch <> NEW.site_epoch
       OR v_permit_revision <> NEW.permit_revision OR v_task_revision <> NEW.task_revision
       OR v_executor <> NEW.executor_source_id OR v_permit_state <> 'READY'
       OR v_assessment_action IS DISTINCT FROM (SELECT action_instance_id FROM permit WHERE permit_id = NEW.permit_id)
       OR v_assessment_decision IS DISTINCT FROM 'PASS' OR v_assessment_kind IS DISTINCT FROM 'START'
       OR NEW.valid_until > v_permit_valid_until THEN
        RAISE EXCEPTION 'Start claim violates permit, executor, version, epoch or START PASS requirements';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_start_claim_validation BEFORE INSERT ON start_claim
    FOR EACH ROW EXECUTE PROCEDURE validate_start_claim();

CREATE FUNCTION validate_completion_receipt() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_action_instance_id varchar(128);
    v_task_revision integer;
    v_start_permit_id varchar(128);
    v_decision varchar(16);
    v_kind varchar(24);
BEGIN
    SELECT action_instance_id, task_revision INTO v_action_instance_id, v_task_revision
      FROM action_instance WHERE action_instance_id = NEW.action_instance_id;
    SELECT permit_id INTO v_start_permit_id FROM start_claim WHERE start_id = NEW.start_id;
    SELECT decision, assessment_kind INTO v_decision, v_kind
      FROM assessment WHERE assessment_id = NEW.completion_assessment_id;
    IF v_action_instance_id IS NULL OR v_task_revision <> NEW.task_revision
       OR v_start_permit_id IS DISTINCT FROM NEW.permit_id
       OR v_decision IS DISTINCT FROM 'PASS' OR v_kind IS DISTINCT FROM 'COMPLETION' THEN
        RAISE EXCEPTION 'Completion receipt requires matching task, start and COMPLETION PASS assessment';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_completion_receipt_validation BEFORE INSERT ON completion_receipt
    FOR EACH ROW EXECUTE PROCEDURE validate_completion_receipt();

CREATE FUNCTION validate_reconciliation_close() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.state_code = 'CLOSED' AND (NEW.closed_at IS NULL OR NEW.physical_outcome = 'UNKNOWN') THEN
        RAISE EXCEPTION 'Reconciliation cannot close with unknown physical outcome or missing close time';
    END IF;
    IF NEW.new_permit_allowed AND NEW.state_code <> 'CLOSED' THEN
        RAISE EXCEPTION 'A new permit is allowed only after reconciliation closes';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_reconciliation_close BEFORE INSERT OR UPDATE ON reconciliation
    FOR EACH ROW EXECUTE PROCEDURE validate_reconciliation_close();

-- 12. 实施约束补充
-- 1. 正式迁移时增加 site_epoch 与许可/启动/撤回事务的统一写入函数，禁止绕过函数直接授权。
-- 2. 资源互斥必须按固定 resource_id 顺序锁定资源行；唯一索引只能兜底，不能代替冲突算法。
-- 3. 依据现场点表为 signal_definition 增加适用的字段级 CHECK 或校验器，不用 JSONB 代替验证。
-- 4. 使用调度任务将到期 current_fact 标为不可用，并触发依赖许可复核。
-- 5. 留存任务只删除到期的外部媒体字节，保留 evidence_object、内容摘要、移除时间和访问审计。


-- 13. 安全复核补充约束
-- 数据库已提供最小强制约束；事务、锁顺序、过期调度和留存任务仍需应用及运维实现。
CREATE FUNCTION validate_start_against_current_epoch() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_current_epoch bigint;
BEGIN
    SELECT s.current_writer_epoch INTO v_current_epoch
      FROM site s JOIN permit p ON p.site_id = s.site_id
     WHERE p.permit_id = NEW.permit_id FOR UPDATE OF s;
    IF v_current_epoch IS NULL OR v_current_epoch <> NEW.site_epoch THEN
        RAISE EXCEPTION 'Start claim rejected: stale site writer epoch';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_start_current_epoch BEFORE INSERT ON start_claim
    FOR EACH ROW EXECUTE PROCEDURE validate_start_against_current_epoch();

CREATE FUNCTION validate_reconciliation_reviewers() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
BEGIN
    IF jsonb_typeof(NEW.reviewer_ids) <> 'array'
       OR jsonb_array_length(NEW.reviewer_ids) < 1 THEN
        RAISE EXCEPTION 'Reconciliation requires at least one reviewer';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_reconciliation_reviewers BEFORE INSERT OR UPDATE ON reconciliation
    FOR EACH ROW EXECUTE PROCEDURE validate_reconciliation_reviewers();

CREATE FUNCTION validate_simulated_observation_source() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_source_role varchar(24);
BEGIN
    SELECT source_role INTO v_source_role FROM authority_source WHERE source_id = NEW.source_id;
    IF v_source_role IS NULL OR (NEW.simulated AND v_source_role <> 'SIMULATION')
       OR (NOT NEW.simulated AND v_source_role = 'SIMULATION') THEN
        RAISE EXCEPTION 'AI observation source role does not match simulated flag';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_ai_observation_source BEFORE INSERT OR UPDATE OF source_id, simulated ON ai_observation
    FOR EACH ROW EXECUTE PROCEDURE validate_simulated_observation_source();

CREATE FUNCTION validate_fact_identity() RETURNS trigger LANGUAGE plpgsql SET search_path = safety_interlock, pg_catalog, pg_temp AS $$
DECLARE
    v_signal_key varchar(128);
    v_object_id varchar(64);
    v_authority_source_id varchar(128);
    v_source_role varchar(24);
BEGIN
    IF NOT EXISTS (SELECT 1 FROM authority_source WHERE source_id = NEW.source_id) THEN
        RAISE EXCEPTION 'Fact source does not exist';
    END IF;
    IF NEW.signal_definition_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM signal_definition WHERE signal_definition_id = NEW.signal_definition_id
    ) THEN
        RAISE EXCEPTION 'Fact published signal mapping does not exist';
    END IF;
    SELECT sd.signal_key, sd.object_id, sd.authority_source_id, s.source_role
      INTO v_signal_key, v_object_id, v_authority_source_id, v_source_role
      FROM signal_definition sd JOIN authority_source s ON s.source_id = NEW.source_id
     WHERE sd.signal_definition_id = NEW.signal_definition_id;
    IF NOT EXISTS (SELECT 1 FROM authority_source WHERE source_id = NEW.source_id) THEN
        RAISE EXCEPTION 'Fact source does not exist';
    ELSIF NOT EXISTS (SELECT 1 FROM signal_definition WHERE signal_definition_id = NEW.signal_definition_id) THEN
        RAISE EXCEPTION 'Fact published signal mapping does not exist';
    END IF;
    IF NEW.accept_status = 'ACCEPTED' AND (
       v_signal_key IS NULL OR v_signal_key <> NEW.signal_key OR v_object_id <> NEW.object_id
       OR v_authority_source_id <> NEW.source_id
       OR (NEW.simulated AND v_source_role <> 'SIMULATION')
       OR (NOT NEW.simulated AND v_source_role = 'SIMULATION')) THEN
        RAISE EXCEPTION 'Accepted fact does not match its published point and source role';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_fact_identity BEFORE INSERT OR UPDATE ON fact_inbox
    FOR EACH ROW EXECUTE PROCEDURE validate_fact_identity();
