-- 整合库（bpoc_integrated_v10）钢材 13 跨升级为每跨 10 个正式存放位 + 3 个非存储位置（幂等、可追溯、可回滚）
-- 前置条件：bpoc-cloud 的 wms / wms-sso-api 已升级到按 wms_work_area(REBAR-BAY-01..13) 自动汇总的 WMS-EX02 版本。
-- 约束：
-- 1. 不触碰 40 座筒仓（SILO-01..40）、通用库区及既有业务单据。
-- 2. 将原 13 条跨级占位库位（REBAR-BAY-01..13）软删除（status='DELETED', deleted_at=now()），在 13 个作业跨下各建 10 个存放位（01-01..13-10，单货位 40,000 kg，04-10 停用）+ 3 个非存储位置（11 转接区、12 汽车通道、13 禁放区）。
-- 3. 演示库存与单捆标签以 supplier_code='DEMO-S10' / serial_code LIKE 'DEMO-S10-%' / idempotency_key LIKE 'DEMO-S10-20261225-%' 标识，可由 rollback-steel-13x10-slots.sql 无损回退。

BEGIN;
SET LOCAL search_path TO wms, common;

-- 1. 确保 7 种看板标准物料存在（幂等）
INSERT INTO wms_good (company_id, owner_id, category_id, code, name, barcode, specification, unit, status, remark)
SELECT w.company_id, o.id, cat.id, g.code, g.name, g.code, g.spec, g.unit, 'ENABLED', '筒仓与钢材看板演示物料（DEMO-PANEL）'
FROM (VALUES
  ('CEM', '水泥',   'P.O 42.5',     't',  'FD-CAT-CEMENT'),
  ('ASH', '粉煤灰', 'Ⅱ级',          't',  'FD-CAT-ASH'),
  ('R16', '螺纹钢', 'HRB400E Φ16',  '捆', 'FD-CAT-STEEL'),
  ('R20', '螺纹钢', 'HRB400E Φ20',  '捆', 'FD-CAT-STEEL'),
  ('R25', '螺纹钢', 'HRB400E Φ25',  '捆', 'FD-CAT-STEEL'),
  ('W08', '盘条',   'HPB300 Φ8',    '捆', 'FD-CAT-STEEL'),
  ('W10', '盘条',   'HPB300 Φ10',   '捆', 'FD-CAT-STEEL')
) AS g(code, name, spec, unit, cat_code)
JOIN wms_warehouse w ON w.code = 'default' AND w.deleted_at IS NULL
JOIN wms_owner o ON o.company_id = w.company_id AND o.code = 'default' AND o.deleted_at IS NULL
JOIN wms_category cat ON cat.company_id = w.company_id AND cat.owner_id = o.id AND cat.code = g.cat_code
WHERE NOT EXISTS (
  SELECT 1 FROM wms_good eg
  WHERE eg.owner_id = o.id AND (eg.code = g.code OR eg.barcode = g.code)
);

-- 2. 清理此前挂在跨级占位库位 REBAR-BAY-01..13 上的 DEMO-PANEL 演示库存（不动筒仓！）
DELETE FROM inv_transaction
WHERE idempotency_key LIKE 'DEMO-PANEL-20261224-%'
  AND location_id IN (SELECT id FROM wms_location WHERE code LIKE 'REBAR-BAY-%' AND location_kind = 'STEEL_STORAGE');

DELETE FROM inv_serial
WHERE serial_code LIKE 'DEMO-RB%'
  AND location_id IN (SELECT id FROM wms_location WHERE code LIKE 'REBAR-BAY-%' AND location_kind = 'STEEL_STORAGE');

DELETE FROM inv_balance
WHERE supplier_code = 'DEMO-PANEL'
  AND location_id IN (SELECT id FROM wms_location WHERE code LIKE 'REBAR-BAY-%' AND location_kind = 'STEEL_STORAGE');

-- 3. 软删除原 13 条跨级占位库位（仅在无非演示库存余额时执行，便于无损回退）
UPDATE wms_location l
   SET status = 'DELETED',
       deleted_at = COALESCE(l.deleted_at, now()),
       updated_at = now()
 WHERE l.code LIKE 'REBAR-BAY-%'
   AND l.location_kind = 'STEEL_STORAGE'
   AND l.deleted_at IS NULL
   AND NOT EXISTS (
     SELECT 1 FROM inv_balance b
     WHERE b.location_id = l.id AND (b.available_qty + b.allocated_qty + b.frozen_qty) > 0
   );

-- 4. 在 13 个 STEEL_SPAN 作业跨下创建 130 个存放位（01-01..13-10）+ 39 个非存储位置（11/12/13）
WITH steel_area AS (
  SELECT a.company_id, a.warehouse_id,
         (SELECT area_id FROM wms_location WHERE work_area_id = a.id ORDER BY id LIMIT 1) AS area_id,
         a.id AS work_area_id,
         a.code AS work_area_code,
         right(a.code, 2) AS bay_str,
         right(a.code, 2)::int AS bay_no
    FROM wms_work_area a
    JOIN wms_warehouse w ON w.id = a.warehouse_id AND w.code = 'default' AND w.deleted_at IS NULL
   WHERE a.area_kind = 'STEEL_SPAN' AND a.deleted_at IS NULL AND a.code LIKE 'REBAR-BAY-%'
)
INSERT INTO wms_location (
  company_id, warehouse_id, area_id, work_area_id,
  code, operation_order, max_weight_kg, status, location_kind, remark
)
SELECT sa.company_id, sa.warehouse_id, sa.area_id, sa.work_area_id,
       sa.bay_str || '-' || lpad(i::text, 2, '0'),
       i,
       CASE WHEN i <= 10 THEN 40000 ELSE 0 END,
       CASE WHEN i = 10 AND sa.bay_no = 4 THEN 'DISABLED' ELSE 'ENABLED' END,
       CASE i WHEN 11 THEN 'TRANSFER' WHEN 12 THEN 'TRAFFIC' WHEN 13 THEN 'NO_STORAGE' ELSE 'STEEL_STORAGE' END,
       CASE i
         WHEN 9  THEN '钢筋库 ' || sa.bay_str || ' 跨 09 号存放位（盘条优先）'
         WHEN 10 THEN '钢筋库 ' || sa.bay_str || ' 跨 10 号存放位（螺纹钢优先）'
         WHEN 11 THEN '钢筋库 ' || sa.bay_str || ' 跨转接区（非存储位置）'
         WHEN 12 THEN '钢筋库 ' || sa.bay_str || ' 跨汽车通道（非存储位置）'
         WHEN 13 THEN '钢筋库 ' || sa.bay_str || ' 跨禁放区（非存储位置）'
         ELSE '钢筋库 ' || sa.bay_str || ' 跨 ' || lpad(i::text, 2, '0') || ' 号存放位'
       END
FROM steel_area sa
CROSS JOIN generate_series(1, 13) AS i
WHERE NOT EXISTS (
  SELECT 1 FROM wms_location el
  WHERE el.warehouse_id = sa.warehouse_id
    AND el.code = sa.bay_str || '-' || lpad(i::text, 2, '0')
);

-- 若之前执行过回退软删除了 01-01..13-13，则恢复启用
UPDATE wms_location l
   SET deleted_at = NULL,
       status = CASE WHEN l.code = '04-10' THEN 'DISABLED' ELSE 'ENABLED' END,
       updated_at = now()
 WHERE l.warehouse_id = (SELECT id FROM wms_warehouse WHERE code = 'default' AND deleted_at IS NULL)
   AND l.code ~ '^(0[1-9]|1[0-3])-(0[1-9]|1[0-3])$'
   AND l.deleted_at IS NOT NULL;

-- 5. 按本机 025_panel.sql 分布写入 130 个子货位的演示库存（含螺纹钢/盘条混跨、空位、冻结、已分配）
INSERT INTO inv_balance (
  company_id, warehouse_id, owner_id, location_id, good_id,
  batch_code, quality_type, supplier_code, lpn, available_qty, allocated_qty, frozen_qty
)
SELECT l.company_id, l.warehouse_id, o.id, l.id, g.id,
       'PC-' || l.code,
       'ZP', 'DEMO-S10', '-',
       l.qty - l.fz - l.al,
       l.al,
       l.fz
FROM (
  SELECT loc.*,
         left(loc.code, 2)::int AS bay_no,
         CASE WHEN loc.code = '01-02' THEN 17
              ELSE 3 + (left(loc.code, 2)::int * 5 + loc.operation_order * 3) % 11 END AS qty,
         CASE WHEN loc.code IN ('01-04', '03-01', '09-07') THEN 2 ELSE 0 END AS fz,
         CASE WHEN loc.code = '01-08' THEN 1 ELSE 0 END AS al
    FROM wms_location loc
    JOIN wms_warehouse w ON w.id = loc.warehouse_id AND w.code = 'default' AND w.deleted_at IS NULL
   WHERE loc.location_kind = 'STEEL_STORAGE'
     AND loc.status = 'ENABLED'
     AND loc.deleted_at IS NULL
     AND loc.code ~ '^(0[1-9]|1[0-3])-(0[1-9]|10)$'
     AND (loc.operation_order + left(loc.code, 2)::int) % 4 <> 0
) l
JOIN wms_owner o ON o.company_id = l.company_id AND o.code = 'default' AND o.deleted_at IS NULL
JOIN wms_good g ON g.company_id = l.company_id AND g.owner_id = o.id
 AND g.code = CASE
                WHEN l.operation_order = 9 THEN 'W08'
                WHEN l.operation_order = 10 OR l.code IN ('01-01', '01-02', '01-04') THEN 'R16'
                ELSE (ARRAY['R16', 'W10', 'R20', 'R25', 'W08'])[(l.bay_no + l.operation_order) % 5 + 1]
              END
WHERE NOT EXISTS (
  SELECT 1 FROM inv_balance eb
  WHERE eb.location_id = l.id AND (eb.available_qty + eb.allocated_qty + eb.frozen_qty) > 0
);

-- 6. 单捆标签与实重（02-01 第 1 捆 weight_kg=0 作为待核重样例）
INSERT INTO inv_serial (
  company_id, warehouse_id, owner_id, balance_id, good_id, location_id,
  serial_code, quantity, weight_kg, source, state, printed
)
SELECT b.company_id, b.warehouse_id, b.owner_id, b.id, b.good_id, b.location_id,
       'DEMO-S10-' || l.code || '-' || lpad(n::text, 2, '0'),
       1,
       CASE WHEN l.code = '02-01' AND n = 1 THEN 0
            ELSE 1950 + ((n * 31 + left(l.code, 2)::int * 17 + l.operation_order * 7) % 190) END,
       'SYSTEM', 'ACTIVE', false
FROM inv_balance b
JOIN wms_location l ON l.id = b.location_id
CROSS JOIN generate_series(1, 20) AS n
WHERE b.supplier_code = 'DEMO-S10'
  AND l.location_kind = 'STEEL_STORAGE'
  AND n <= (b.available_qty + b.allocated_qty + b.frozen_qty)::int
  AND NOT EXISTS (
    SELECT 1 FROM inv_serial es
    WHERE es.company_id = b.company_id
      AND es.serial_code = 'DEMO-S10-' || l.code || '-' || lpad(n::text, 2, '0')
  );

-- 7. 期初入账流水
INSERT INTO inv_transaction (
  company_id, warehouse_id, owner_id, balance_id, good_id, location_id,
  transaction_type, operation_code,
  quantity_before, quantity_change, quantity_after,
  available_before, available_change, available_after,
  frozen_before, frozen_change, frozen_after,
  idempotency_key, operator_user_id, remark
)
SELECT b.company_id, b.warehouse_id, b.owner_id, b.id, b.good_id, b.location_id,
       'ADJUST', 'DEMO-S10-INIT-' || b.id,
       0, b.available_qty + b.allocated_qty + b.frozen_qty, b.available_qty + b.allocated_qty + b.frozen_qty,
       0, b.available_qty, b.available_qty,
       0, b.frozen_qty, b.frozen_qty,
       'DEMO-S10-20261225-' || b.id,
       u.id,
       '钢材13跨×10货位演示期初入账'
FROM inv_balance b
JOIN auth_user u ON u.company_id = b.company_id AND u.username = 'admin'
WHERE b.supplier_code = 'DEMO-S10'
  AND NOT EXISTS (
    SELECT 1 FROM inv_transaction et
    WHERE et.company_id = b.company_id AND et.idempotency_key = 'DEMO-S10-20261225-' || b.id
  );

-- 核对汇总
SELECT location_kind, status, count(*) AS cnt
FROM wms_location
WHERE warehouse_id = (SELECT id FROM wms_warehouse WHERE code = 'default' AND deleted_at IS NULL)
  AND deleted_at IS NULL
  AND location_kind IN ('SILO', 'STEEL_STORAGE', 'TRANSFER', 'TRAFFIC', 'NO_STORAGE')
GROUP BY 1, 2
ORDER BY 1, 2;

SELECT count(*) AS s10_bal_cnt,
       coalesce(sum(available_qty + allocated_qty + frozen_qty), 0) AS s10_bundles,
       coalesce(sum(frozen_qty), 0) AS s10_frozen
FROM inv_balance WHERE supplier_code = 'DEMO-S10';

SELECT count(*) AS s10_serial_cnt, coalesce(sum(weight_kg), 0) AS s10_weight_kg
FROM inv_serial WHERE serial_code LIKE 'DEMO-S10-%';

COMMIT;
