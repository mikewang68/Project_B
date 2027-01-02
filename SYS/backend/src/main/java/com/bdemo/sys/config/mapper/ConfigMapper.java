package com.bdemo.sys.config.mapper;

import com.bdemo.sys.config.domain.SysConfigItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ConfigMapper {

    String COLS = """
            id, config_group AS "group", config_name AS label, config_key AS "key",
            config_value AS value, config_type AS type, options_json AS optionsJson,
            unit, remark, sort_order AS sortOrder, editable, scope_kind AS scopeKind,
            project_id AS projectId, region_id AS regionId, subsystem_code AS subsystemCode,
            updated_at AS updatedAt
            """;

    @Select("<script>SELECT " + COLS + " FROM sys_config WHERE 1=1 <if test='@com.bdemo.sys.security.ResourceScope@version2()'> AND scope_kind='GLOBAL' </if><if test='!@com.bdemo.sys.security.ResourceScope@version2()'> AND scope_kind IN ('GLOBAL','LEGACY') </if> ${@com.bdemo.sys.security.ResourceScope@catalogOwnerCondition()} ORDER BY sort_order, id</script>")
    List<SysConfigItem> selectAll();

    @Select("<script>SELECT " + COLS + " FROM sys_config WHERE config_key = #{key} <if test='@com.bdemo.sys.security.ResourceScope@version2()'> AND scope_kind='GLOBAL' </if><if test='!@com.bdemo.sys.security.ResourceScope@version2()'> AND scope_kind IN ('GLOBAL','LEGACY') </if> ${@com.bdemo.sys.security.ResourceScope@catalogOwnerCondition()} LIMIT 1</script>")
    SysConfigItem selectByKey(@Param("key") String key);

    @Update("""
            <script>UPDATE sys_config
            SET config_value = #{value}, updated_at = CURRENT_TIMESTAMP
            WHERE config_key = #{key} AND editable = 1 <if test='@com.bdemo.sys.security.ResourceScope@version2()'> AND scope_kind='GLOBAL' </if><if test='!@com.bdemo.sys.security.ResourceScope@version2()'> AND scope_kind IN ('GLOBAL','LEGACY') </if> ${@com.bdemo.sys.security.ResourceScope@catalogOwnerCondition()}</script>
            """)
    int updateValue(@Param("key") String key, @Param("value") String value,
                    @Param("now") LocalDateTime now);
}
