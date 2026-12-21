BEGIN;
-- 扩展业务单独登记。入库仍使用 V016，实发以 stockout_event / inv_transaction 为准。
CREATE TABLE wms_psms_reservation (
 id bigserial PRIMARY KEY, company_id bigint NOT NULL REFERENCES auth_company(id),
 warehouse_id bigint NOT NULL REFERENCES wms_warehouse(id), owner_id bigint NOT NULL REFERENCES wms_owner(id),
 project_id varchar(64) NOT NULL, region_id varchar(64) NOT NULL,
 reservation_id varchar(64) NOT NULL, work_order_id varchar(64) NOT NULL, plan_id varchar(64) NOT NULL,
 line_id varchar(64) NOT NULL, purpose varchar(3) NOT NULL CHECK(purpose IN ('IN','OUT')),
 location_id bigint NOT NULL REFERENCES wms_location(id), balance_id bigint REFERENCES inv_balance(id),
 good_id bigint NOT NULL REFERENCES wms_good(id), batch_code varchar(64) NOT NULL,
 quantity numeric(18,3) NOT NULL CHECK(quantity>0), weight_kg numeric(18,3),
 request_body text NOT NULL, state varchar(16) NOT NULL CHECK(state IN ('HELD','RELEASED','EXPIRED','BOUND')),
 expires_at timestamptz NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
 hold_operation varchar(64), release_operation varchar(64),
 UNIQUE(company_id,warehouse_id,owner_id,reservation_id)
);
CREATE INDEX ix_psms_held ON wms_psms_reservation(warehouse_id,owner_id,state,expires_at);
CREATE TABLE wms_psms_dispatch (
 id bigserial PRIMARY KEY,company_id bigint NOT NULL REFERENCES auth_company(id),
 warehouse_id bigint NOT NULL REFERENCES wms_warehouse(id),owner_id bigint NOT NULL REFERENCES wms_owner(id),
 project_id varchar(64) NOT NULL,region_id varchar(64) NOT NULL,
 instruction_id varchar(64) NOT NULL,request_body text NOT NULL,
 reservation_key bigint UNIQUE REFERENCES wms_psms_reservation(id),
 order_id bigint UNIQUE REFERENCES stockout_order(id),order_line_id bigint UNIQUE REFERENCES stockout_order_line(id),
 status varchar(16) NOT NULL CHECK(status IN ('ACCEPTED','SHORTAGE','REJECTED')),
 reason varchar(256) NOT NULL,created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(company_id,warehouse_id,owner_id,instruction_id)
);
GRANT SELECT,INSERT,UPDATE ON wms_psms_reservation TO wms_app;
GRANT SELECT,INSERT ON wms_psms_dispatch TO wms_app;
GRANT USAGE,SELECT ON SEQUENCE wms_psms_reservation_id_seq,wms_psms_dispatch_id_seq TO wms_app;
COMMIT;
