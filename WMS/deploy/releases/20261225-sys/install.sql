BEGIN;
SET LOCAL search_path TO wms;
CREATE TABLE wms_sys_event_outbox (
    event_id varchar(128) PRIMARY KEY,
    payload text NOT NULL,
    state varchar(12) NOT NULL DEFAULT 'PENDING',
    attempts integer NOT NULL DEFAULT 0,
    due_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    delivered_at timestamptz
);
CREATE INDEX ix_sys_pending ON wms_sys_event_outbox(state,due_at);
GRANT SELECT, INSERT, UPDATE ON wms_sys_event_outbox TO bpoc_wms_app;
COMMIT;
