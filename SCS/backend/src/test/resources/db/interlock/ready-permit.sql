SET LOCAL search_path = safety_interlock, pg_catalog;

INSERT INTO site (site_id, project_id, region_id, site_code, site_name)
VALUES ('IT-SITE', 'TEST', 'TEST', 'IT-SITE', 'Integration test');
INSERT INTO authority_source (source_id, site_id, source_type, source_role, credential_ref)
VALUES ('it-process', 'IT-SITE', 'PSMS', 'AUTHORITATIVE', 'test-ref'),
       ('it-executor', 'IT-SITE', 'DEVICE', 'AUTHORITATIVE', 'test-ref');
INSERT INTO change_bundle (bundle_id, site_id, bundle_type, version_no, payload, payload_hash, validation_result)
VALUES ('it-bundle', 'IT-SITE', 'PROCESS', 'v1', '{}', 'test', '{}');
INSERT INTO process_template (process_template_id, site_id, process_code, process_version, chain_code, bundle_id)
VALUES ('00000000-0000-0000-0000-000000000001', 'IT-SITE', 'G', 'v1', 'G', 'it-bundle');
INSERT INTO step_definition (step_definition_id, process_template_id, step_code, step_name, sequence_no,
                             completion_policy, resource_policy)
VALUES ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001', 'G-06', 'Test step', 1, '{}', '{}');
INSERT INTO action_definition (action_definition_id, step_definition_id, action_code, action_name, action_type,
                               executor_type, sequence_no, condition_template, completion_template,
                               hold_condition_template, resource_template, action_timeout_ms)
VALUES ('00000000-0000-0000-0000-000000000003', '00000000-0000-0000-0000-000000000002', 'TEST', 'Test action',
        'TEST', 'DEVICE', 1, '{}', '{}', '{}', '{}', 30000);
INSERT INTO task_binding (task_binding_id, site_id, task_id, task_revision, process_template_id, source_system,
                          source_task_id, business_goal, participant_bindings, object_bindings, route_bindings,
                          executor_bindings, state_code)
VALUES ('00000000-0000-0000-0000-000000000004', 'IT-SITE', 'it-task', 1, '00000000-0000-0000-0000-000000000001',
        'PSMS', 'it-task', '{}', '{}', '{}', '{}', '{}', 'ACTIVE');
INSERT INTO step_instance (step_instance_id, task_binding_id, step_definition_id)
VALUES ('00000000-0000-0000-0000-000000000005', '00000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-000000000002');
INSERT INTO action_instance (action_instance_id, step_instance_id, action_definition_id, site_id, task_id,
                             task_revision, executor_source_id, object_refs, route_refs, personnel_roles)
VALUES ('it-action', '00000000-0000-0000-0000-000000000005', '00000000-0000-0000-0000-000000000003',
        'IT-SITE', 'it-task', 1, 'it-executor', '{}', '{}', '{}');
INSERT INTO permit_request (permit_request_id, site_id, source_id, request_id, action_instance_id, requested_action,
                            requested_at, request_payload, request_hash)
VALUES ('00000000-0000-0000-0000-000000000006', 'IT-SITE', 'it-process', 'it-request', 'it-action', 'TEST', now(), '{}', 'test');
INSERT INTO assessment (assessment_id, permit_request_id, action_instance_id, assessment_seq, assessment_kind,
                        decision, rule_version, parameter_version, fact_snapshot, risk_results, input_quality)
VALUES ('00000000-0000-0000-0000-000000000007', '00000000-0000-0000-0000-000000000006', 'it-action', 1, 'REQUEST', 'PASS', 'v1', 'v1', '{}', '{}', '{}'),
       ('00000000-0000-0000-0000-000000000008', NULL, 'it-action', 2, 'START', 'PASS', 'v1', 'v1', '{}', '{}', '{}');
INSERT INTO condition_result (condition_result_id, assessment_id, condition_key, required, result_code)
VALUES ('00000000-0000-0000-0000-000000000009', '00000000-0000-0000-0000-000000000007', 'TEST', true, 'PASS'),
       ('00000000-0000-0000-0000-000000000010', '00000000-0000-0000-0000-000000000008', 'TEST', true, 'PASS');
INSERT INTO permit (permit_id, site_id, site_epoch, action_instance_id, permit_request_id, assessment_id,
                    executor_source_id, issued_at, valid_until, continuous_requirements)
VALUES ('it-permit', 'IT-SITE', 1, 'it-action', '00000000-0000-0000-0000-000000000006',
        '00000000-0000-0000-0000-000000000007', 'it-executor', now(), now() + interval '10 minutes', '{}');
UPDATE permit SET state_code = 'READY', ready_at = now() WHERE permit_id = 'it-permit';
