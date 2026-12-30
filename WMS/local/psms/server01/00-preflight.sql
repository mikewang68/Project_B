-- 只读核对。应用连接须使用 wms 模式。此脚本不创建主数据。
BEGIN READ ONLY;
SELECT current_database(),current_user,current_schema();
SELECT table_name FROM information_schema.tables
WHERE table_schema='wms' AND table_name IN
('wms_psms_task','wms_psms_task_line','wms_psms_outbox','wms_location_assignment',
 'wms_location_material_rule','inv_serial_label','inv_serial_movement',
 'wms_psms_reservation','wms_psms_dispatch','psms01_claim','psms01_bundle')
ORDER BY table_name;
SELECT w.code AS warehouse,w.project_id,w.region_id,a.code AS area,l.code AS location,
       w.status AS warehouse_status,a.status AS area_status,l.status AS location_status,
       l.location_kind,l.max_weight_kg,
       (SELECT count(*) FROM wms.wms_location_assignment x WHERE x.location_id=l.id
          AND x.released_at IS NULL AND x.state IN ('PENDING','CONFIRMED','IN_PROGRESS')) AS active_assignments
FROM wms.wms_warehouse w JOIN wms.wms_work_area a ON a.warehouse_id=w.id AND a.company_id=w.company_id
JOIN wms.wms_location l ON l.work_area_id=a.id AND l.warehouse_id=w.id
WHERE a.code='REBAR-BAY-01' AND l.code='01-03' AND l.deleted_at IS NULL AND a.deleted_at IS NULL;
SELECT company_id,owner_id,code,specification,unit,status FROM wms.wms_good
WHERE code='R16' AND deleted_at IS NULL;
ROLLBACK;
