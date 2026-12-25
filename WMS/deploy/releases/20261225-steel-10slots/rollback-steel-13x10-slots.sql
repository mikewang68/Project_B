-- 无损回退钢材 13 跨 130 个演示子货位，恢复原 13 条跨级库位 REBAR-BAY-01..13（不动 40 座筒仓及真实业务数据）
BEGIN;
SET LOCAL search_path TO wms, common;

DELETE FROM inv_transaction WHERE idempotency_key LIKE 'DEMO-S10-20261225-%';

DELETE FROM inv_serial
WHERE serial_code LIKE 'DEMO-S10-%'
  AND balance_id IN (SELECT id FROM inv_balance WHERE supplier_code = 'DEMO-S10');

DELETE FROM inv_balance WHERE supplier_code = 'DEMO-S10';

UPDATE wms_location l
   SET status = 'DELETED',
       deleted_at = COALESCE(l.deleted_at, now()),
       updated_at = now()
 WHERE l.warehouse_id = (SELECT id FROM wms_warehouse WHERE code = 'default' AND deleted_at IS NULL)
   AND l.code ~ '^(0[1-9]|1[0-3])-(0[1-9]|1[0-3])$'
   AND l.deleted_at IS NULL
   AND NOT EXISTS (
     SELECT 1 FROM inv_balance b
     WHERE b.location_id = l.id AND (b.available_qty + b.allocated_qty + b.frozen_qty) > 0
   );

UPDATE wms_location
   SET status = 'ENABLED',
       deleted_at = NULL,
       updated_at = now()
 WHERE warehouse_id = (SELECT id FROM wms_warehouse WHERE code = 'default' AND deleted_at IS NULL)
   AND code LIKE 'REBAR-BAY-%'
   AND location_kind = 'STEEL_STORAGE';

COMMIT;
