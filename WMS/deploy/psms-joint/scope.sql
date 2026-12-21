-- 仅在新建的独立工艺联调库中执行。所有交互登录默认关闭，现场单独配置口令并启用仓管员。
ALTER TABLE wms_work_area ADD COLUMN area_kind varchar(16) DEFAULT 'GENERAL' NOT NULL,
 ADD COLUMN bridge_equipment_code varchar(128), ADD COLUMN lab_isolated boolean DEFAULT false NOT NULL;
CREATE UNIQUE INDEX uq_lab_bridge ON wms_work_area(company_id,bridge_equipment_code) WHERE bridge_equipment_code IS NOT NULL;
ALTER TABLE wms_location ADD COLUMN location_kind varchar(24) DEFAULT 'GENERAL' NOT NULL,
 ADD COLUMN lab_material varchar(32), ADD COLUMN lab_locked boolean NOT NULL DEFAULT false;
CREATE TABLE wms_silo (
 location_id bigint PRIMARY KEY REFERENCES wms_location(id),
 equipment_code varchar(128) UNIQUE NOT NULL, phase smallint NOT NULL CHECK(phase IN (1,2)),
 reservation_direction varchar(8) CHECK(reservation_direction IN ('INBOUND','OUTBOUND')),
 high_level_m numeric(5,2) NOT NULL DEFAULT 27 CHECK(high_level_m>0 AND high_level_m<=30)
);
CREATE TABLE wms_silo_state (
 silo_id bigint PRIMARY KEY REFERENCES wms_silo(location_id),
 scenario varchar(24) NOT NULL, feeding boolean, discharging boolean, fault_state varchar(16) NOT NULL,
 level_m numeric(5,2), measured_kg numeric(15,3), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE lab_panel_scope (
 warehouse_id bigint PRIMARY KEY REFERENCES wms_warehouse(id), owner_id bigint NOT NULL REFERENCES wms_owner(id),
 batch_key varchar(40) NOT NULL, revision bigint NOT NULL DEFAULT 1
);
CREATE TABLE lab_panel_run (
 id bigserial PRIMARY KEY, company_id bigint NOT NULL, warehouse_id bigint NOT NULL, owner_id bigint NOT NULL,
 actor_id bigint NOT NULL, operation varchar(24) NOT NULL, revision bigint NOT NULL,
 payload text NOT NULL, result_body text NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_lab_runs ON lab_panel_run(warehouse_id,owner_id,id);
REVOKE UPDATE,DELETE ON lab_panel_run FROM wms_app;
INSERT INTO auth_menu(code,name,path,icon,required_permission,sort_order)
VALUES ('silos','筒仓管理','/silos','Box','inventory:read',17),('spans','钢材跨位','/spans','Box','inventory:read',18);
INSERT INTO auth_role(code,name) VALUES ('LAB_OPERATOR','联调仓管员'),('AUDITOR','联调只读');
INSERT INTO auth_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM auth_role r CROSS JOIN auth_permission p
WHERE r.code IN ('LAB_OPERATOR','AUDITOR') AND
 (p.code IN ('inventory:read','tenant:switch','dashboard:view','master:read')
  OR (r.code='LAB_OPERATOR' AND p.code IN ('inventory:write','master:write','stockin:read','stockout:read')));
UPDATE auth_user SET login_enabled=false;
INSERT INTO auth_company(code,name) VALUES ('LAB','工艺与仓储联调');
INSERT INTO auth_user(company_id,username,display_name,password_hash,password_change_required,login_enabled)
SELECT id,'operator','联调仓管员','!',false,false FROM auth_company WHERE code='LAB';
INSERT INTO auth_user_role(user_id,role_id)
SELECT u.id,r.id FROM auth_user u JOIN auth_company c ON c.id=u.company_id
JOIN auth_role r ON r.code='LAB_OPERATOR' WHERE c.code='LAB' AND u.username='operator';
INSERT INTO wms_warehouse(company_id,code,name,project_id,region_id)
SELECT id,x.k,x.n,'SIM-B','SIM-REGION-01' FROM auth_company CROSS JOIN
(VALUES ('LAB-01','装卸区主仓')) AS x(k,n) WHERE code='LAB';
INSERT INTO wms_owner(company_id,code,name)
SELECT id,x.k,x.n FROM auth_company CROSS JOIN (VALUES ('LAB-A','联调货主')) AS x(k,n) WHERE code='LAB';
INSERT INTO auth_user_warehouse(user_id,warehouse_id)
SELECT u.id,w.id FROM auth_user u JOIN wms_warehouse w ON w.company_id=u.company_id WHERE w.code LIKE 'LAB-%';
INSERT INTO auth_user_owner(user_id,owner_id)
SELECT u.id,o.id FROM auth_user u JOIN wms_owner o ON o.company_id=u.company_id WHERE o.code LIKE 'LAB-%';
INSERT INTO lab_panel_scope(warehouse_id,owner_id,batch_key)
SELECT w.id,o.id,'SIM-20261217' FROM wms_warehouse w JOIN wms_owner o ON w.company_id=o.company_id WHERE w.code='LAB-01' AND o.code='LAB-A';
INSERT INTO wms_area(company_id,warehouse_id,code,name)
SELECT company_id,id,'LAB','装卸区' FROM wms_warehouse WHERE code='LAB-01';
INSERT INTO wms_work_area(company_id,warehouse_id,code,name,area_kind,bridge_equipment_code,lab_isolated)
SELECT company_id,id,CASE WHEN i=0 THEN 'BULK' ELSE 'SP-'||lpad(i::text,2,'0') END,
 CASE WHEN i=0 THEN '散料筒仓区' ELSE '第'||i||'跨' END,
 CASE WHEN i=0 THEN 'GENERAL' ELSE 'STEEL_SPAN' END,
 CASE WHEN i>0 THEN 'QC-'||lpad(i::text,2,'0') END,false
FROM wms_warehouse CROSS JOIN generate_series(0,13) i WHERE code='LAB-01';
INSERT INTO wms_category(company_id,owner_id,code,name)
SELECT company_id,id,'LAB','示范物料' FROM wms_owner WHERE code='LAB-A';
INSERT INTO wms_good(company_id,owner_id,category_id,code,name,barcode,specification,unit)
SELECT c.company_id,c.owner_id,c.id,x.k,x.n,x.k,x.s,x.u FROM wms_category c CROSS JOIN (VALUES
 ('CEM','水泥','P.O 42.5','t'),('ASH','粉煤灰','Ⅱ级','t'),
 ('R16','螺纹钢','HRB400E Φ16','捆'),('R20','螺纹钢','HRB400E Φ20','捆'),('R25','螺纹钢','HRB400E Φ25','捆'),
 ('W08','盘条','HPB300 Φ8','捆'),('W10','盘条','HPB300 Φ10','捆')) AS x(k,n,s,u) WHERE c.code='LAB';
INSERT INTO wms_location(company_id,warehouse_id,area_id,work_area_id,code,operation_order,max_weight_kg,status,location_kind)
SELECT a.company_id,a.warehouse_id,a.id,b.id,'SILO-'||CASE WHEN i<10 THEN '0' ELSE '' END||i,i,
 CASE WHEN i<=40 THEN 3000000 ELSE 0 END, CASE WHEN i<=40 THEN 'ENABLED' ELSE 'DISABLED' END,'SILO'
FROM wms_area a JOIN wms_work_area b ON b.warehouse_id=a.warehouse_id CROSS JOIN generate_series(1,108) i WHERE a.code='LAB' AND b.code='BULK';
INSERT INTO wms_silo(location_id,equipment_code,phase,reservation_direction)
SELECT id,'SIM-'||code,CASE WHEN operation_order<=40 THEN 1 ELSE 2 END,
 NULL
FROM wms_location WHERE location_kind='SILO';
INSERT INTO wms_location(company_id,warehouse_id,area_id,work_area_id,code,operation_order,max_weight_kg,status,location_kind,lab_material,lab_locked)
SELECT a.company_id,a.warehouse_id,a.id,b.id,right(b.code,2)||'-'||lpad(i::text,2,'0'),i,
 CASE WHEN i<=10 THEN 40000 ELSE 0 END,'ENABLED',
 CASE i WHEN 11 THEN 'TRANSFER' WHEN 12 THEN 'TRAFFIC' WHEN 13 THEN 'NO_STORAGE' ELSE 'STEEL_STORAGE' END,
 CASE WHEN i=9 THEN '盘条' WHEN i=10 THEN '螺纹钢' END, false
FROM wms_area a JOIN wms_work_area b ON b.warehouse_id=a.warehouse_id CROSS JOIN generate_series(1,13) i WHERE a.code='LAB' AND b.area_kind='STEEL_SPAN';
ALTER TABLE wms_silo_state ADD COLUMN sample_level numeric(5,2), ADD COLUMN sample_kg numeric(15,3);
INSERT INTO wms_silo_state(silo_id,scenario,feeding,discharging,fault_state,level_m,measured_kg,sample_level,sample_kg)
 SELECT location_id,'NORMAL',false,false,'AVAILABLE',0,0,0,0 FROM wms_silo WHERE phase=1;
INSERT INTO auth_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM auth_role r CROSS JOIN auth_permission p
 WHERE r.code='LAB_OPERATOR' AND p.code IN ('stockin:write','stockout:write');
INSERT INTO auth_user(company_id,username,display_name,password_hash,password_change_required,login_enabled)
 SELECT id,'psms_machine','工艺派发服务','!',false,false FROM auth_company WHERE code='LAB';
INSERT INTO auth_user_warehouse(user_id,warehouse_id)
 SELECT u.id,w.id FROM auth_user u JOIN wms_warehouse w ON w.company_id=u.company_id
 WHERE u.username='psms_machine' AND w.code='LAB-01';
INSERT INTO auth_user_owner(user_id,owner_id)
 SELECT u.id,o.id FROM auth_user u JOIN wms_owner o ON o.company_id=u.company_id
 WHERE u.username='psms_machine' AND o.code='LAB-A';
