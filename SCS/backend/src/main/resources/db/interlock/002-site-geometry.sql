-- 坐标按 DTS 会签原包入库。站场编码来自同版接口契约。
DO $$
DECLARE
    cad jsonb;
BEGIN
    SELECT payload INTO STRICT cad FROM pg_temp.interlock_cad_seed;
    IF (cad->>'schema_version') IS DISTINCT FROM '1.0'
       OR (cad->'coordinate_system'->>'coordinate_version') IS DISTINCT FROM 'CAD-ZSB-V1.1'
       OR (cad->'coordinate_system'->>'unit') IS DISTINCT FROM 'm'
       OR (cad->'coordinate_system'->>'desensitized') IS DISTINCT FROM 'true'
       OR (cad->'scope_and_deeplink_contract'->>'project_id') IS DISTINCT FROM 'PROJECT_B'
       OR (cad->'scope_and_deeplink_contract'->>'default_region_id') IS DISTINCT FROM 'SHEN_TIE'
       OR jsonb_array_length(cad->'fences') IS DISTINCT FROM 4
       OR jsonb_array_length(cad->'cameras') IS DISTINCT FROM 6 THEN
        RAISE EXCEPTION 'CAD package does not match the signed site, version, units or inventory';
    END IF;
END;
$$;

INSERT INTO site (site_id, project_id, region_id, site_code, site_name)
SELECT 'SITE-ZSB-01', payload->'scope_and_deeplink_contract'->>'project_id',
       payload->'scope_and_deeplink_contract'->>'default_region_id', 'SITE-ZSB-01', '中沙坝站场'
FROM pg_temp.interlock_cad_seed;

INSERT INTO site_geometry_version (geometry_version, site_id, source_ref, source_hash,
                                   coordinate_system, unit_code, origin_definition, status_code)
SELECT payload->'coordinate_system'->>'coordinate_version', 'SITE-ZSB-01',
       'db/interlock/CAD-ZSB-V1.1.json', source_hash, payload->'coordinate_system'->>'type',
       payload->'coordinate_system'->>'unit', payload->'coordinate_system', 'VALIDATED'
FROM pg_temp.interlock_cad_seed;

-- 保留原包的边界、云台姿态、分区和空视频地址。待现场标定的点位继续标记为待标定。
WITH objects AS (
    SELECT 'FENCE' AS kind, fence->>'fence_id' AS code, fence AS item,
           (fence->>'base_z_m')::numeric AS low_m,
           (fence->>'base_z_m')::numeric + (fence->>'height_m')::numeric AS high_m
    FROM pg_temp.interlock_cad_seed, jsonb_array_elements(payload->'fences') AS fence
    UNION ALL
    SELECT 'CAMERA', camera->>'camera_id', camera,
           (camera->'pose'->>'z_m')::numeric, (camera->'pose'->>'z_m')::numeric
    FROM pg_temp.interlock_cad_seed, jsonb_array_elements(payload->'cameras') AS camera
)
INSERT INTO spatial_object (spatial_object_id, site_id, geometry_version, zone_id, object_type,
                            object_code, geometry_json, height_min_m, height_max_m, calibration_required)
SELECT md5((item->>'coordinate_version') || '/' || code)::uuid, 'SITE-ZSB-01',
       item->>'coordinate_version', item->>'zone_code', kind, code, item, low_m, high_m, true
FROM objects;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM spatial_object
        WHERE geometry_version = 'CAD-ZSB-V1.1' AND (
            nullif(trim(zone_id), '') IS NULL OR height_min_m IS NULL OR height_max_m IS NULL
            OR (object_type = 'FENCE' AND (
                coalesce(jsonb_array_length(geometry_json->'polygon_local_m'), 0) < 3
                OR EXISTS (SELECT 1 FROM jsonb_array_elements(geometry_json->'polygon_local_m') AS vertex
                           WHERE jsonb_typeof(vertex->'x_m') IS DISTINCT FROM 'number'
                              OR jsonb_typeof(vertex->'y_m') IS DISTINCT FROM 'number')))
            OR (object_type = 'CAMERA' AND (
                jsonb_typeof(geometry_json->'pose'->'x_m') IS DISTINCT FROM 'number'
                OR jsonb_typeof(geometry_json->'pose'->'y_m') IS DISTINCT FROM 'number'
                OR jsonb_typeof(geometry_json->'pose'->'z_m') IS DISTINCT FROM 'number'))
        )
    ) THEN
        RAISE EXCEPTION 'CAD object lacks zone or metric geometry';
    END IF;
END;
$$;
