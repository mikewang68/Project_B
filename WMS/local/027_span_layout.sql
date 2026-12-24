-- 仅用于本机演示。沿用原有货位及库存主键，布局不改变业务装填顺序。
ALTER TABLE wms_work_area
 ADD COLUMN lab_columns integer NOT NULL DEFAULT 5 CHECK (lab_columns BETWEEN 1 AND 6),
 ADD COLUMN lab_flow varchar(12) NOT NULL DEFAULT 'ROW' CHECK (lab_flow IN ('ROW','SNAKE','COLUMN'));
ALTER TABLE wms_location ADD COLUMN lab_retired boolean NOT NULL DEFAULT false;
