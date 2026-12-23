BEGIN;
ALTER TABLE wms_psms_reservation ADD COLUMN inbound_line_id bigint UNIQUE REFERENCES stockin_order_line(id);
CREATE INDEX ix_psms_reservation_original ON wms_psms_reservation(company_id,owner_id,work_order_id,plan_id,line_id,purpose);
COMMIT;
