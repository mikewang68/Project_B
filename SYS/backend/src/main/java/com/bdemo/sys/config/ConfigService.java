package com.bdemo.sys.config;

import com.bdemo.sys.common.BizException;
import com.bdemo.sys.config.domain.SysConfigItem;
import com.bdemo.sys.config.dto.ConfigGroupRequest;
import com.bdemo.sys.config.mapper.ConfigMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConfigService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> LIST_STR = new TypeReference<>() {};
    private static final Set<String> ALLOWED_TYPES = Set.of("string", "number", "boolean", "select");
    private static final Set<String> CORE_PROTECTED_PREFIXES = Set.of("security.", "session.", "monitor.");

    private final ConfigMapper mapper;
    @Autowired(required = false)
    private JdbcTemplate db;

    public ConfigService(ConfigMapper mapper) {
        this.mapper = mapper;
    }

    public List<SysConfigItem> list() {
        List<SysConfigItem> rows = mapper.selectAll();
        for (SysConfigItem c : rows) {
            c.setOptions(parseOptions(c.getOptionsJson()));
            if (c.getScopeKind() == null) c.setScopeKind("GLOBAL");
            c.setInherited(false);
        }
        return rows;
    }

    /**
     * 按分层继承规则合并返回有效配置：REGION_SYSTEM > PROJECT > GLOBAL（兼容 LEGACY）。
     */
    public List<SysConfigItem> listEffective(String projectId, String regionId, String subsystemCode) {
        String p = cleanId(projectId);
        String r = cleanId(regionId);
        String s = cleanId(subsystemCode);
        if (db == null) return list();

        List<SysConfigItem> globals = queryByScope("GLOBAL", null, null, null);
        if (globals.isEmpty()) globals = list();
        Map<String, SysConfigItem> merged = new LinkedHashMap<>();
        for (SysConfigItem item : globals) {
            item.setInherited(p != null);
            merged.put(item.getKey(), item);
        }
        if (p != null) {
            for (SysConfigItem ov : queryByScope("PROJECT", p, null, null)) {
                ov.setInherited(r != null && s != null);
                merged.put(ov.getKey(), ov);
            }
        }
        if (p != null && r != null && s != null) {
            for (SysConfigItem ov : queryByScope("REGION_SYSTEM", p, r, s)) {
                ov.setInherited(false);
                merged.put(ov.getKey(), ov);
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** 返回合并后的 key -> value 扁平映射，供各子系统与门户一键读取。 */
    public Map<String, Object> effectiveBundle(String projectId, String regionId, String subsystemCode) {
        List<SysConfigItem> items = listEffective(projectId, regionId, subsystemCode);
        Map<String, String> values = new LinkedHashMap<>();
        for (SysConfigItem item : items) {
            values.put(item.getKey(), item.getValue());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", cleanId(projectId));
        out.put("regionId", cleanId(regionId));
        out.put("subsystemCode", cleanId(subsystemCode));
        out.put("count", items.size());
        out.put("values", values);
        out.put("items", items);
        return out;
    }

    /** 提取安全策略与会话策略配置，供 IAM 登录与密码校验实时联动。 */
    public Map<String, String> securityPolicy() {
        Map<String, String> policy = new LinkedHashMap<>();
        List<SysConfigItem> items;
        if (db != null) {
            // 安全策略与会话策略属于全局公共策略：不受业务 owner_app_code='SYS' 过滤限制，
            // 合库后这些键的 owner_app_code 常为 'GLOBAL'（如整合库 bpoc_integrated_v10 中的 7 项安全/会话参数）。
            items = queryByScope("GLOBAL", null, null, null);
        } else {
            items = list();
        }
        for (SysConfigItem c : items) {
            if (c.getKey() != null && (c.getKey().startsWith("security.") || c.getKey().startsWith("session."))) {
                policy.put(c.getKey(), c.getValue());
            }
        }
        return policy;
    }

    /** 动态新增系统配置项（支持任意分组及 GLOBAL / PROJECT / REGION_SYSTEM 作用域）。 */
    @Transactional
    public SysConfigItem createConfig(CreateConfigRequest req) {
        if (db == null) throw BizException.badRequest("当前运行模式不支持动态新增配置");
        String key = req.key() == null ? "" : req.key().trim();
        if (!key.matches("^[A-Za-z0-9_.-]{2,128}$")) throw BizException.badRequest("参数键格式无效");
        String label = req.label() == null ? "" : req.label().trim();
        if (label.isBlank() || label.length() > 128) throw BizException.badRequest("参数名称不能为空且不超过128字");
        String group = req.group() == null ? "" : req.group().trim();
        if (group.isBlank() || group.length() > 64) throw BizException.badRequest("配置分组不能为空且不超过64字");
        String type = req.type() == null || req.type().isBlank() ? "string" : req.type().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TYPES.contains(type)) throw BizException.badRequest("配置类型仅支持 string/number/boolean/select");
        String scopeKind = normalizeScopeKind(req.scopeKind());
        String p = cleanId(req.projectId());
        String r = cleanId(req.regionId());
        String s = cleanId(req.subsystemCode());
        validateScopeShape(scopeKind, p, r, s);

        String optionsJson = null;
        if ("select".equals(type) && req.options() != null && !req.options().isEmpty()) {
            try { optionsJson = JSON.writeValueAsString(req.options()); }
            catch (Exception e) { throw BizException.badRequest("下拉选项序列化失败"); }
        }
        SysConfigItem tmp = new SysConfigItem();
        tmp.setKey(key);
        tmp.setLabel(label);
        tmp.setType(type);
        tmp.setOptionsJson(optionsJson);
        String val = req.value() == null ? "" : req.value().trim();
        validateConfigValue(tmp, val);

        Integer dup = db.queryForObject(
            "SELECT count(*) FROM sys_config WHERE config_key=? AND scope_kind=?"
                + " AND COALESCE(project_id,'')=COALESCE(?,'') AND COALESCE(region_id,'')=COALESCE(?,'')"
                + " AND COALESCE(subsystem_code,'')=COALESCE(?,'')",
            Integer.class, key, scopeKind, p, r, s);
        if (dup != null && dup > 0) throw BizException.conflict("该作用域下配置键已存在：" + key);

        Integer nextSort = db.queryForObject("SELECT COALESCE(max(sort_order), 20) + 1 FROM sys_config", Integer.class);
        String id = "cfg-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        LocalDateTime now = LocalDateTime.now();
        db.update(
            "INSERT INTO sys_config(id,config_key,config_name,config_value,config_type,config_group,"
                + "options_json,unit,remark,sort_order,editable,owner_app_code,project_id,region_id,subsystem_code,scope_kind,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,1,'SYS',?,?,?,?,?,?)",
            id, key, label, val, type, group, optionsJson,
            emptyToNull(req.unit()), emptyToNull(req.remark()), nextSort,
            p, r, s, scopeKind, Timestamp.valueOf(now), Timestamp.valueOf(now));

        tmp.setId(id);
        tmp.setGroup(group);
        tmp.setValue(val);
        tmp.setOptions(req.options());
        tmp.setUnit(emptyToNull(req.unit()));
        tmp.setRemark(emptyToNull(req.remark()));
        tmp.setScopeKind(scopeKind);
        tmp.setProjectId(p);
        tmp.setRegionId(r);
        tmp.setSubsystemCode(s);
        tmp.setInherited(false);
        tmp.setUpdatedAt(now);
        return tmp;
    }

    /** 为指定项目或区域子系统创建/更新某项全局配置的覆盖值。 */
    @Transactional
    public SysConfigItem upsertOverride(ScopedOverrideRequest req) {
        if (db == null) throw BizException.badRequest("当前运行模式不支持作用域覆盖");
        String key = req.key() == null ? "" : req.key().trim();
        if (key.isBlank()) throw BizException.badRequest("参数键不能为空");
        String scopeKind = normalizeScopeKind(req.scopeKind());
        if ("GLOBAL".equals(scopeKind)) throw BizException.badRequest("全局配置请使用分组保存接口");
        String p = cleanId(req.projectId());
        String r = cleanId(req.regionId());
        String s = cleanId(req.subsystemCode());
        validateScopeShape(scopeKind, p, r, s);

        SysConfigItem base = mapper.selectByKey(key);
        if (base == null) {
            var globals = queryByScope("GLOBAL", null, null, null);
            base = globals.stream().filter(c -> key.equals(c.getKey())).findFirst().orElse(null);
        }
        if (base == null) throw BizException.notFound("基础全局配置项不存在：" + key);
        if (base.getEditable() != null && base.getEditable() != 1) {
            throw BizException.forbidden("只读配置项不可覆盖：" + key);
        }
        String val = req.value() == null ? "" : req.value().trim();
        validateConfigValue(base, val);

        var existing = db.queryForList(
            "SELECT id FROM sys_config WHERE config_key=? AND scope_kind=?"
                + " AND COALESCE(project_id,'')=COALESCE(?,'') AND COALESCE(region_id,'')=COALESCE(?,'')"
                + " AND COALESCE(subsystem_code,'')=COALESCE(?,'')",
            key, scopeKind, p, r, s);
        LocalDateTime now = LocalDateTime.now();
        String id;
        if (existing.isEmpty()) {
            id = "ov-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            db.update(
                "INSERT INTO sys_config(id,config_key,config_name,config_value,config_type,config_group,"
                    + "options_json,unit,remark,sort_order,editable,owner_app_code,project_id,region_id,subsystem_code,scope_kind,created_at,updated_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,1,'SYS',?,?,?,?,?,?)",
                id, base.getKey(), base.getLabel(), val, base.getType(), base.getGroup(),
                base.getOptionsJson(), base.getUnit(), base.getRemark(),
                base.getSortOrder() == null ? 100 : base.getSortOrder(),
                p, r, s, scopeKind, Timestamp.valueOf(now), Timestamp.valueOf(now));
        } else {
            id = String.valueOf(existing.get(0).get("id"));
            db.update("UPDATE sys_config SET config_value=?, updated_at=? WHERE id=?",
                val, Timestamp.valueOf(now), id);
        }
        SysConfigItem result = new SysConfigItem();
        result.setId(id);
        result.setGroup(base.getGroup());
        result.setLabel(base.getLabel());
        result.setKey(base.getKey());
        result.setValue(val);
        result.setType(base.getType());
        result.setOptions(parseOptions(base.getOptionsJson()));
        result.setUnit(base.getUnit());
        result.setRemark(base.getRemark());
        result.setScopeKind(scopeKind);
        result.setProjectId(p);
        result.setRegionId(r);
        result.setSubsystemCode(s);
        result.setInherited(false);
        result.setUpdatedAt(now);
        return result;
    }

    /** 删除自定义配置项或移除某项目的覆盖配置（恢复继承全局默认）；保护内置核心全局项。 */
    @Transactional
    public void deleteConfig(String id) {
        if (db == null) throw BizException.badRequest("当前运行模式不支持删除配置");
        var rows = db.queryForList(
            "SELECT id, config_key, scope_kind FROM sys_config WHERE id=?", id);
        if (rows.isEmpty()) throw BizException.notFound("配置项不存在");
        String key = String.valueOf(rows.get(0).get("config_key"));
        String scopeKind = String.valueOf(rows.get(0).get("scope_kind"));
        boolean isGlobal = "GLOBAL".equals(scopeKind) || "LEGACY".equals(scopeKind);
        if (isGlobal && (id.startsWith("cfg-") && CORE_PROTECTED_PREFIXES.stream().anyMatch(key::startsWith)
                || Set.of("sys.name", "sys.version", "sys.footer").contains(key))) {
            throw BizException.forbidden("内置核心全局配置不可删除，请直接修改其值或为指定项目添加覆盖项");
        }
        db.update("DELETE FROM sys_config WHERE id=?", id);
    }

    /**
     * 按组保存：仅更新提交且值发生变化、属于该组且 editable=1 的键。
     *
     * @return 实际更新条数
     */
    @Transactional
    public int saveGroup(String group, ConfigGroupRequest request) {
        List<SysConfigItem> all = mapper.selectAll();
        Map<String, SysConfigItem> byKey = all.stream()
                .filter(c -> c.getScopeKind() == null || "GLOBAL".equals(c.getScopeKind()) || "LEGACY".equals(c.getScopeKind()))
                .collect(Collectors.toMap(SysConfigItem::getKey, Function.identity(), (a, b) -> a));
        LocalDateTime now = LocalDateTime.now();
        int changed = 0;
        for (ConfigGroupRequest.Entry e : request.getEntries()) {
            SysConfigItem item = byKey.get(e.getKey());
            if (item == null) {
                throw BizException.badRequest("配置项不存在：" + e.getKey());
            }
            if (!group.equals(item.getGroup())) {
                throw BizException.badRequest("配置项不属于该分组：" + e.getKey());
            }
            if (item.getEditable() == null || item.getEditable() != 1) {
                throw BizException.forbidden("配置项只读，不可修改：" + e.getKey());
            }
            String newValue = e.getValue() == null ? "" : e.getValue();
            if (!newValue.equals(item.getValue())) {
                validateConfigValue(item, newValue);
                mapper.updateValue(e.getKey(), newValue, now);
                changed++;
            }
        }
        return changed;
    }

    private List<SysConfigItem> queryByScope(String scopeKind, String p, String r, String s) {
        StringBuilder sql = new StringBuilder(
            "SELECT id, config_group, config_name, config_key, config_value, config_type,"
                + " options_json, unit, remark, sort_order, editable, scope_kind,"
                + " project_id, region_id, subsystem_code, updated_at"
                + " FROM sys_config WHERE ");
        List<Object> args = new ArrayList<>();
        if ("GLOBAL".equals(scopeKind)) {
            sql.append("scope_kind IN ('GLOBAL','LEGACY')");
        } else {
            sql.append("scope_kind=?");
            args.add(scopeKind);
            if (p != null) { sql.append(" AND project_id=?"); args.add(p); }
            if (r != null) { sql.append(" AND region_id=?"); args.add(r); }
            if (s != null) { sql.append(" AND subsystem_code=?"); args.add(s); }
        }
        sql.append(" ORDER BY sort_order, id");
        return db.query(sql.toString(), (rs, idx) -> {
            SysConfigItem c = new SysConfigItem();
            c.setId(rs.getString("id"));
            c.setGroup(rs.getString("config_group"));
            c.setLabel(rs.getString("config_name"));
            c.setKey(rs.getString("config_key"));
            c.setValue(rs.getString("config_value"));
            c.setType(rs.getString("config_type"));
            String opts = rs.getString("options_json");
            c.setOptionsJson(opts);
            c.setOptions(parseOptions(opts));
            c.setUnit(rs.getString("unit"));
            c.setRemark(rs.getString("remark"));
            c.setSortOrder(rs.getInt("sort_order"));
            c.setEditable(rs.getInt("editable"));
            c.setScopeKind(rs.getString("scope_kind"));
            c.setProjectId(rs.getString("project_id"));
            c.setRegionId(rs.getString("region_id"));
            c.setSubsystemCode(rs.getString("subsystem_code"));
            Timestamp ts = rs.getTimestamp("updated_at");
            if (ts != null) c.setUpdatedAt(ts.toLocalDateTime());
            return c;
        }, args.toArray());
    }

    private static String normalizeScopeKind(String raw) {
        if (raw == null || raw.isBlank()) return "GLOBAL";
        String k = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("GLOBAL", "PROJECT", "REGION_SYSTEM").contains(k)) {
            throw BizException.badRequest("作用域类型无效，仅支持 GLOBAL/PROJECT/REGION_SYSTEM");
        }
        return k;
    }

    private static void validateScopeShape(String scopeKind, String p, String r, String s) {
        if ("GLOBAL".equals(scopeKind) && (p != null || r != null || s != null)) {
            throw BizException.badRequest("全局配置不得携带项目或区域参数");
        }
        if ("PROJECT".equals(scopeKind) && (p == null || r != null)) {
            throw BizException.badRequest("项目级配置必须提供 projectId 且不传 regionId");
        }
        if ("REGION_SYSTEM".equals(scopeKind) && (p == null || r == null || s == null)) {
            throw BizException.badRequest("区域子系统级配置必须同时提供 projectId、regionId 与 subsystemCode");
        }
    }

    private static String cleanId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.trim();
        if (!v.matches("^[A-Za-z0-9_-]{1,64}$")) throw BizException.badRequest("作用域编码格式无效：" + v);
        return v;
    }

    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private void validateConfigValue(SysConfigItem item, String value) {
        String key = item.getKey();
        if (value == null || value.isBlank()) {
            throw BizException.badRequest("配置项不能为空：" + key);
        }
        String type = item.getType() == null ? "string" : item.getType();
        switch (type) {
            case "number" -> {
                try {
                    double n = Double.parseDouble(value.trim());
                    if (Double.isNaN(n) || Double.isInfinite(n)) {
                        throw new NumberFormatException();
                    }
                } catch (NumberFormatException ex) {
                    throw BizException.badRequest("配置项「" + item.getLabel() + "」必须是数字");
                }
            }
            case "boolean" -> {
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw BizException.badRequest("配置项「" + item.getLabel() + "」必须是 true 或 false");
                }
            }
            case "select" -> {
                List<String> options = parseOptions(item.getOptionsJson());
                if (options != null && !options.isEmpty() && !options.contains(value)) {
                    throw BizException.badRequest("配置项「" + item.getLabel() + "」取值不在允许范围内");
                }
            }
            default -> {
                if (value.length() > 500) {
                    throw BizException.badRequest("配置项内容过长（最多 500 字符）：" + key);
                }
            }
        }
    }

    private List<String> parseOptions(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            List<String> v = JSON.readValue(json, LIST_STR);
            return v == null || v.isEmpty() ? null : new ArrayList<>(v);
        } catch (Exception e) {
            return null;
        }
    }

    public record CreateConfigRequest(
            String key,
            String label,
            String group,
            String type,
            String value,
            List<String> options,
            String unit,
            String remark,
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode) {}

    public record ScopedOverrideRequest(
            String key,
            String value,
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode) {}
}
