-- 整合库专用。复用库存查询权限，不新增角色授权。仅补缺，保留已有菜单设置。
BEGIN;
SET LOCAL search_path TO wms;
LOCK TABLE auth_menu IN SHARE ROW EXCLUSIVE MODE;
INSERT INTO auth_menu(code,name,path,icon,required_permission,sort_order)
SELECT t.code,t.name,t.path,'Box','inventory:read',t.ord
FROM (VALUES ('silos','筒仓管理','/silos',17),('spans','钢材跨位','/spans',18))
  AS t(code,name,path,ord)
WHERE EXISTS (SELECT 1 FROM auth_menu WHERE code='inventory' AND enabled AND required_permission='inventory:read')
  AND NOT EXISTS (SELECT 1 FROM auth_menu m WHERE m.code=t.code OR m.path=t.path);
SELECT code,name,path,required_permission,enabled FROM auth_menu
WHERE code IN ('inventory','silos','spans') ORDER BY sort_order;
COMMIT;
