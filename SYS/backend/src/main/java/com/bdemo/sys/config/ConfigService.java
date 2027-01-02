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
    private static final Set<String> ALLOWED_TYPES = Set.of("string", "textarea", "number", "boolean", "select");
    private static final Set<String> CORE_PROTECTED_PREFIXES = Set.of("security.", "session.", "monitor.");

    /** 业务子系统代号 -> 参数归属 key 前缀（不含 SYSTEM/平台管理底座）。 */
    private static final Map<String, List<String>> SUBSYSTEM_KEY_PREFIXES = Map.of(
            "WMS", List.of("wms."),
            "SCS", List.of("scs."),
            "PSMS", List.of("psms."),
            "EHMS", List.of("ehms."),
            "DTS", List.of("dts.")
    );
    /** 对所有业务子系统开放的公共参数命名空间。 */
    private static final List<String> COMMON_BUSINESS_PREFIXES = List.of("monitor.", "video.", "ai.llm.", "public.");
    /** 仅单向向 DTS 只读数字孪生观察者开放的业务拓扑与阈值白名单前缀（WMS/SCS/PSMS/EHMS 之间继续严格互盲）。 */
    private static final List<String> DTS_OBSERVER_PREFIXES = List.of(
            "wms.steel.", "wms.silo.", "ehms.health.", "scs.gantry.", "scs.collision."
    );
    private static final String SHARED_SUBSYSTEM_CODE = "SHARED";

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
     * 按分层继承规则合并返回有效配置：REGION_SYSTEM > PROJECT_REGION_SHARED > PROJECT > GLOBAL（兼容 LEGACY）。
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
            List<SysConfigItem> projRows = queryByScope("PROJECT", p, null, null);
            // 先合入通用项目覆盖（subsystem_code 为 NULL），再合入匹配当前子系统的专属项目覆盖；
            // 当未指定 subsystemCode 时不合入任意子系统专属行，避免同 key 下不同子系统互相覆盖。
            for (SysConfigItem ov : projRows) {
                if (ov.getSubsystemCode() == null || ov.getSubsystemCode().isBlank()) {
                    ov.setInherited(r != null);
                    merged.put(ov.getKey(), ov);
                }
            }
            if (s != null && !SHARED_SUBSYSTEM_CODE.equalsIgnoreCase(s)) {
                for (SysConfigItem ov : projRows) {
                    String os = ov.getSubsystemCode();
                    if (os != null && !os.isBlank() && s.equalsIgnoreCase(os)) {
                        ov.setInherited(r != null);
                        merged.put(ov.getKey(), ov);
                    }
                }
            }
        }
        // 区域共享层（PROJECT_REGION_SHARED，subsystem_code='SHARED'）：位于 PROJECT 之上、REGION_SYSTEM 之下，用于 public.* 跨系统共享覆盖
        if (p != null && r != null) {
            List<SysConfigItem> sharedRows = queryByScope("PROJECT_REGION_SHARED", p, r, SHARED_SUBSYSTEM_CODE);
            if (sharedRows != null) {
                boolean editingShared = SHARED_SUBSYSTEM_CODE.equalsIgnoreCase(s);
                for (SysConfigItem ov : sharedRows) {
                    ov.setInherited(!editingShared && s != null);
                    merged.put(ov.getKey(), ov);
                }
            }
        }
        if (p != null && r != null && s != null && !SHARED_SUBSYSTEM_CODE.equalsIgnoreCase(s)) {
            for (SysConfigItem ov : queryByScope("REGION_SYSTEM", p, r, s)) {
                ov.setInherited(false);
                merged.put(ov.getKey(), ov);
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** 面向业务子系统的参数拉取视图（100% 向后兼容 3 参签名）。 */
    public Map<String, Object> subsystemEffectiveBundle(String projectId, String regionId, String subsystemCode) {
        return subsystemEffectiveBundle(projectId, regionId, subsystemCode, null);
    }

    /**
     * 面向业务子系统的参数拉取视图（按归属前缀裁剪并剔除平台安全策略；支持可选 sinceVersion 轻量无变更响应）。
     */
    public Map<String, Object> subsystemEffectiveBundle(String projectId, String regionId, String subsystemCode, Long sinceVersion) {
        String s = cleanId(subsystemCode);
        if (s == null || !SUBSYSTEM_KEY_PREFIXES.containsKey(s.toUpperCase(Locale.ROOT))) {
            throw BizException.badRequest("业务参数拉取必须指定有效的 subsystemCode（支持 WMS/SCS/PSMS/EHMS/DTS）");
        }
        String upper = s.toUpperCase(Locale.ROOT);
        List<SysConfigItem> base = listEffective(projectId, regionId, upper);
        List<SysConfigItem> filtered = new ArrayList<>();
        Map<String, String> values = new LinkedHashMap<>();
        long maxVersion = 0L;
        for (SysConfigItem item : base) {
            String key = item.getKey();
            if (key == null) continue;
            if (!keyVisibleToSubsystem(key, upper)) continue;
            if (key.startsWith("security.") || key.startsWith("session.")) continue;
            filtered.add(item);
            values.put(key, item.getValue() == null ? "" : item.getValue());
            if (item.getUpdatedAt() != null) {
                long ts = item.getUpdatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                if (ts > maxVersion) maxVersion = ts;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", cleanId(projectId));
        out.put("regionId", cleanId(regionId));
        out.put("subsystemCode", upper);
        if (sinceVersion != null && sinceVersion > 0L && maxVersion > 0L && maxVersion <= sinceVersion) {
            out.put("changed", false);
            out.put("configVersion", maxVersion);
            out.put("count", 0);
            out.put("values", Map.of());
            out.put("items", List.of());
            return out;
        }
        out.put("changed", true);
        out.put("count", filtered.size());
        out.put("values", values);
        out.put("items", filtered);
        out.put("configVersion", maxVersion);
        return out;
    }

    private static boolean keyVisibleToSubsystem(String key, String upperSubsystem) {
        if (key == null) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        // 平台安全、会话与 SYS 自身基础设置不向业务子系统专口暴露
        if (lower.startsWith("security.") || lower.startsWith("session.") || lower.startsWith("sys.")) {
            return false;
        }
        for (String common : COMMON_BUSINESS_PREFIXES) {
            if (lower.startsWith(common)) return true;
        }
        // 仅单向向只读数字孪生观察者 DTS 开放业务拓扑规模与可视化联动阈值白名单
        if ("DTS".equals(upperSubsystem)) {
            for (String obs : DTS_OBSERVER_PREFIXES) {
                if (lower.startsWith(obs)) return true;
            }
        }
        // 业务前缀键（wms. / scs. / psms. / ehms. / dts.）：只允许自身子系统前缀，拒绝其他子系统前缀（大小写不敏感）
        List<String> ownPrefixes = SUBSYSTEM_KEY_PREFIXES.get(upperSubsystem);
        if (ownPrefixes != null) {
            for (String op : ownPrefixes) if (lower.startsWith(op)) return true;
        }
        for (Map.Entry<String, List<String>> e : SUBSYSTEM_KEY_PREFIXES.entrySet()) {
            if (e.getKey().equals(upperSubsystem)) continue;
            for (String other : e.getValue()) {
                if (lower.startsWith(other)) return false;
            }
        }
        return true;
    }

    /** 返回合并后的 key -> value 扁平映射，供各子系统与门户一键读取。 */
    public Map<String, Object> effectiveBundle(String projectId, String regionId, String subsystemCode) {
        List<SysConfigItem> items = listEffective(projectId, regionId, subsystemCode);
        Map<String, String> values = new LinkedHashMap<>();
        for (SysConfigItem item : items) {
            values.put(item.getKey(), item.getValue() == null ? "" : item.getValue());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", cleanId(projectId));
        out.put("regionId", cleanId(regionId));
        out.put("subsystemCode", cleanId(subsystemCode));
        out.put("count", items.size());
        out.put("values", values);
        out.put("items", items);
        long maxVersion = 0L;
        for (SysConfigItem item : items) {
            if (item.getUpdatedAt() != null) {
                long ts = item.getUpdatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
                if (ts > maxVersion) maxVersion = ts;
            }
        }
        out.put("configVersion", maxVersion);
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
        if (!ALLOWED_TYPES.contains(type)) throw BizException.badRequest("配置类型仅支持 string/textarea/number/boolean/select");
        rejectPlainSecretKey(key);
        String scopeKind = normalizeScopeKind(req.scopeKind());
        String p = cleanId(req.projectId());
        String r = cleanId(req.regionId());
        String s = cleanId(req.subsystemCode());
        if ("PROJECT_REGION_SHARED".equals(scopeKind) && (s == null || s.isBlank())) {
            s = SHARED_SUBSYSTEM_CODE;
        }
        validateScopeShape(scopeKind, p, r, s);
        rejectSplitPublicKeyScope(key, scopeKind, s);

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
        validateScsCollisionOrdering(scopeKind, p, r, s, Map.of(key, val));

        Integer dup = db.queryForObject(
            "SELECT count(*) FROM sys_config WHERE config_key=? AND scope_kind=?"
                + " AND COALESCE(project_id,'')=COALESCE(?,'') AND COALESCE(region_id,'')=COALESCE(?,'')"
                + " AND COALESCE(subsystem_code,'')=COALESCE(?,'')",
            Integer.class, key, scopeKind, p, r, s);
        if (dup != null && dup > 0) throw BizException.conflict("该作用域下配置键已存在：" + key);

        Integer nextSort = db.queryForObject("SELECT COALESCE(max(sort_order), 20) + 1 FROM sys_config", Integer.class);
        // 用户动态创建的自定义参数使用 ucfg- 前缀，与内置受保护种子行 cfg-* 清晰区分
        String id = "ucfg-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        LocalDateTime now = LocalDateTime.now();
        db.update(
            "INSERT INTO sys_config(id,config_key,config_name,config_value,config_type,config_group,"
                + "options_json,unit,remark,sort_order,editable,owner_app_code,project_id,region_id,subsystem_code,scope_kind,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,1,'SYS',?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
            id, key, label, val, type, group, optionsJson,
            emptyToNull(req.unit()), emptyToNull(req.remark()), nextSort,
            p, r, s, scopeKind);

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
        if ("PROJECT_REGION_SHARED".equals(scopeKind) && (s == null || s.isBlank())) {
            s = SHARED_SUBSYSTEM_CODE;
        }
        validateScopeShape(scopeKind, p, r, s);
        rejectSplitPublicKeyScope(key, scopeKind, s);

        SysConfigItem base = mapper.selectByKey(key);
        if (base == null || !key.equals(base.getKey()) || base.getType() == null) {
            var globals = queryByScope("GLOBAL", null, null, null);
            base = globals.stream().filter(c -> key.equals(c.getKey())).findFirst().orElse(base);
        }
        String val = req.value() == null ? "" : req.value().trim();
        if (base == null) {
            // 兼容在 PROJECT / REGION_SYSTEM 下直接新增的专属配置行（无同名 GLOBAL 基础行）：存在则直接原地更新
            var directRows = db.queryForList(
                "SELECT id FROM sys_config WHERE config_key=? AND scope_kind=?"
                    + " AND COALESCE(project_id,'')=COALESCE(?,'') AND COALESCE(region_id,'')=COALESCE(?,'')"
                    + " AND COALESCE(subsystem_code,'')=COALESCE(?,'')",
                key, scopeKind, p, r, s);
            if (!directRows.isEmpty()) {
                return updateItemValueById(String.valueOf(directRows.get(0).get("id")), val);
            }
            throw BizException.notFound("基础全局配置项不存在且当前作用域未创建该专属参数：" + key);
        }
        if (base.getEditable() != null && base.getEditable() != 1) {
            throw BizException.forbidden("只读配置项不可覆盖：" + key);
        }
        validateConfigValue(base, val);
        validateScsCollisionOrdering(scopeKind, p, r, s, Map.of(key, val));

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
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,1,'SYS',?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                id, base.getKey(), base.getLabel(), val, base.getType(), base.getGroup(),
                base.getOptionsJson(), base.getUnit(), base.getRemark(),
                base.getSortOrder() == null ? 100 : base.getSortOrder(),
                p, r, s, scopeKind);
        } else {
            id = String.valueOf(existing.get(0).get("id"));
            db.update("UPDATE sys_config SET config_value=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                val, id);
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

    /** 供删除审计日志读取参数行摘要（key/label/scopeKind/projectId/regionId），只读且不含敏感值。 */
    public Map<String, String> describeConfigRowForAudit(String id) {
        if (db == null || id == null || id.isBlank()) return null;
        var rows = db.queryForList("SELECT config_key, config_name, scope_kind, project_id, region_id FROM sys_config WHERE id=?", id.trim());
        if (rows.isEmpty()) return null;
        Map<String, Object> m = rows.get(0);
        Map<String, String> out = new LinkedHashMap<>();
        out.put("key", m.get("config_key") == null ? id : String.valueOf(m.get("config_key")));
        out.put("label", m.get("config_name") == null ? out.get("key") : String.valueOf(m.get("config_name")));
        out.put("scopeKind", m.get("scope_kind") == null ? "GLOBAL" : String.valueOf(m.get("scope_kind")));
        if (m.get("project_id") != null) out.put("projectId", String.valueOf(m.get("project_id")));
        if (m.get("region_id") != null) out.put("regionId", String.valueOf(m.get("region_id")));
        return out;
    }

    /** 按行 ID 直接更新配置值（支持直接创建在 PROJECT / REGION_SYSTEM 下的专属参数行与 GLOBAL 行）。 */
    @Transactional
    public SysConfigItem updateItemValueById(String id, String rawValue) {
        if (db == null) throw BizException.badRequest("当前运行模式不支持直接更新配置");
        String cleanIdVal = id == null ? "" : id.trim();
        if (cleanIdVal.isBlank()) throw BizException.badRequest("配置 ID 不能为空");
        String value = rawValue == null ? "" : rawValue.trim();

        var rows = db.queryForList(
            "SELECT id, config_key, config_name, config_value, config_type, config_group, options_json, unit, remark, editable, scope_kind, project_id, region_id, subsystem_code FROM sys_config WHERE id=?",
            cleanIdVal);
        if (rows.isEmpty()) throw BizException.notFound("配置项不存在：" + cleanIdVal);
        Map<String, Object> m = rows.get(0);
        if (m.get("editable") != null && ((Number) m.get("editable")).intValue() != 1) {
            throw BizException.forbidden("配置项只读，不可修改");
        }
        SysConfigItem item = new SysConfigItem();
        item.setId(String.valueOf(m.get("id")));
        item.setKey(String.valueOf(m.get("config_key")));
        item.setLabel(String.valueOf(m.get("config_name")));
        item.setValue(String.valueOf(m.get("config_value")));
        item.setType(m.get("config_type") == null ? "string" : String.valueOf(m.get("config_type")));
        item.setGroup(m.get("config_group") == null ? "业务参数" : String.valueOf(m.get("config_group")));
        item.setOptionsJson(m.get("options_json") == null ? null : String.valueOf(m.get("options_json")));
        item.setOptions(parseOptions(item.getOptionsJson()));
        item.setUnit(m.get("unit") == null ? null : String.valueOf(m.get("unit")));
        item.setRemark(m.get("remark") == null ? null : String.valueOf(m.get("remark")));
        item.setScopeKind(m.get("scope_kind") == null ? "GLOBAL" : String.valueOf(m.get("scope_kind")));
        item.setProjectId(m.get("project_id") == null ? null : String.valueOf(m.get("project_id")));
        item.setRegionId(m.get("region_id") == null ? null : String.valueOf(m.get("region_id")));
        item.setSubsystemCode(m.get("subsystem_code") == null ? null : String.valueOf(m.get("subsystem_code")));
        item.setInherited(false);
        item.setEditable(1);

        validateConfigValue(item, value);
        validateScsCollisionOrdering(item.getScopeKind(), item.getProjectId(), item.getRegionId(), item.getSubsystemCode(), Map.of(item.getKey(), value));
        LocalDateTime now = LocalDateTime.now();
        db.update("UPDATE sys_config SET config_value=?, updated_at=CURRENT_TIMESTAMP WHERE id=?", value, cleanIdVal);
        item.setValue(value);
        item.setUpdatedAt(now);
        return item;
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
        Map<String, String> pendingChanges = new LinkedHashMap<>();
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
            String oldValue = item.getValue() == null ? "" : item.getValue();
            if (!newValue.equals(oldValue)) {
                validateConfigValue(item, newValue);
                pendingChanges.put(e.getKey(), newValue);
            }
        }
        if (!pendingChanges.isEmpty()) {
            validateScsCollisionOrdering("GLOBAL", null, null, null, pendingChanges);
            for (Map.Entry<String, String> ch : pendingChanges.entrySet()) {
                mapper.updateValue(ch.getKey(), ch.getValue(), now);
            }
        }
        return pendingChanges.size();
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
        if (!Set.of("GLOBAL", "PROJECT", "PROJECT_REGION_SHARED", "REGION_SYSTEM").contains(k)) {
            throw BizException.badRequest("作用域类型无效，仅支持 GLOBAL/PROJECT/PROJECT_REGION_SHARED/REGION_SYSTEM");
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
        if ("PROJECT_REGION_SHARED".equals(scopeKind)) {
            if (p == null || r == null || !SHARED_SUBSYSTEM_CODE.equalsIgnoreCase(s)) {
                throw BizException.badRequest("区域共享配置必须同时提供 projectId、regionId 且 subsystemCode=SHARED");
            }
        }
        if ("REGION_SYSTEM".equals(scopeKind) && (p == null || r == null || s == null)) {
            throw BizException.badRequest("区域子系统级配置必须同时提供 projectId、regionId 与 subsystemCode");
        }
    }

    /** 风险 2 拆弹：禁止将跨系统公共目录 public.* 拆裂到单业务子系统层，确保同场站各系统字典唯一。 */
    private static void rejectSplitPublicKeyScope(String key, String scopeKind, String subsystemCode) {
        if (key == null) return;
        String lower = key.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("public.")) return;
        if ("REGION_SYSTEM".equals(scopeKind)) {
            throw BizException.badRequest(
                    "公共目录参数「" + key + "」禁止在单业务子系统 REGION_SYSTEM 拆裂覆盖，请改用 GLOBAL / PROJECT 或区域共享层 PROJECT_REGION_SHARED");
        }
        if ("PROJECT".equals(scopeKind) && subsystemCode != null && !subsystemCode.isBlank()
                && !SHARED_SUBSYSTEM_CODE.equalsIgnoreCase(subsystemCode)) {
            throw BizException.badRequest(
                    "公共目录参数「" + key + "」在 PROJECT 层禁止绑定单一子系统（" + subsystemCode + "），请不传 subsystemCode 或改用 PROJECT_REGION_SHARED");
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

    /** 明文密钥硬防呆：禁止密码/私钥/明文密钥/令牌类键，密钥本体必须改用 *apiKeyRef / *KeyRef 引用名（放行 maxTokens 等非敏感数值键）。 */
    private static void rejectPlainSecretKey(String key) {
        if (key == null) return;
        String k = key.toLowerCase(Locale.ROOT);
        if (k.contains("password") || k.contains("passwd")
                || k.contains("privatekey") || k.contains("private_key") || k.contains("private.key")) {
            throw BizException.badRequest("安全规范禁止在系统参数表存明文密码或私钥，请使用 K8s Secret 引用");
        }
        if (!k.endsWith("ref") && (k.endsWith("apikey") || k.endsWith("api_key") || k.endsWith("api.key")
                || k.endsWith("secret") || k.endsWith("secretkey") || k.endsWith("secret_key")
                || k.endsWith("accesskey") || k.endsWith("access_key")
                || k.endsWith("authtoken") || k.endsWith("accesstoken") || k.endsWith("access_token")
                || k.endsWith(".token") || k.endsWith("_token"))) {
            throw BizException.badRequest("安全规范禁止在系统参数表存 API 密钥或令牌本体，请使用密钥引用键（如 ai.llm.apiKeyRef）");
        }
    }

    /** 业务子系统专属可选附加提示词（如 ehms.ai.systemPrompt）允许留空（默认无额外指引），仍严格受 4000 字长度与禁明文密钥约束。 */
    private static boolean allowsEmptyValue(SysConfigItem item) {
        if (item == null || item.getKey() == null) return false;
        String type = item.getType() == null ? "string" : item.getType().trim().toLowerCase(Locale.ROOT);
        String key = item.getKey().trim().toLowerCase(Locale.ROOT);
        return "textarea".equals(type) && ("ehms.ai.systemprompt".equals(key) || key.endsWith(".ai.systemprompt"));
    }

    private void validateConfigValue(SysConfigItem item, String value) {
        String key = item.getKey();
        if (value == null || (value.isBlank() && !allowsEmptyValue(item))) {
            throw BizException.badRequest("配置项不能为空：" + key);
        }
        rejectPlainSecretKey(key);
        if ("string".equals(item.getType()) || "textarea".equals(item.getType())) {
            String low = value.trim().toLowerCase(Locale.ROOT);
            if ((key != null && key.toLowerCase(Locale.ROOT).endsWith("apikeyref") || key != null && key.toLowerCase(Locale.ROOT).endsWith("keyref"))
                    && (low.startsWith("sk-") || low.startsWith("bearer ") || value.trim().length() > 120)) {
                throw BizException.badRequest("密钥引用项「" + key + "」只接受环境变量名或 Secret 键名（如 ENV_AI_API_KEY），严禁填入密钥本体");
            }
        }
        String type = item.getType() == null ? "string" : item.getType();
        switch (type) {
            case "number" -> {
                double n;
                try {
                    n = Double.parseDouble(value.trim());
                    if (Double.isNaN(n) || Double.isInfinite(n)) {
                        throw new NumberFormatException();
                    }
                } catch (NumberFormatException ex) {
                    throw BizException.badRequest("配置项「" + item.getLabel() + "」必须是数字");
                }
                validateKnownNumberRange(key, item.getLabel(), n);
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
            case "textarea" -> {
                if (isVideoCameraMappingsKey(key)) {
                    if (value.length() > 32000) {
                        throw BizException.badRequest("摄像头映射 JSON 过长（最多 32000 字符）：" + key);
                    }
                    validateVideoCameraMappingsJson(key, value);
                } else if (isExtendedJsonConfigKey(key)) {
                    if (value.length() > 32000) {
                        throw BizException.badRequest("JSON 配置项内容过长（最多 32000 字符）：" + key);
                    }
                    validateStructuredPlatformJson(key, value);
                } else if (value.length() > 4000) {
                    throw BizException.badRequest("配置项内容过长（textarea 最多 4000 字符）：" + key);
                }
            }
            default -> {
                if (value.length() > 500) {
                    throw BizException.badRequest("配置项内容过长（最多 500 字符）：" + key);
                }
                if (VIDEO_RECORD_NAMING_PATTERN.equalsIgnoreCase(key)) {
                    validateVideoNamingPattern(value);
                }
            }
        }
    }

    private static final String SCS_WARN_M = "scs.collision.distance.warningThresholdM";
    private static final String SCS_SEVERE_M = "scs.collision.distance.severeThresholdM";
    private static final String SCS_URGENT_M = "scs.collision.distance.urgentThresholdM";
    private static final String SCS_SEVERE_ALERT_M = "scs.collision.distance.severeAlertThresholdM";
    private static final String SCS_POS_TTL = "scs.personnel.position.ttlSeconds";
    private static final String VIDEO_CAM_TOTAL_COUNT = "video.camera.totalCount";
    private static final String VIDEO_CAM_MAPPINGS_JSON = "video.camera.mappingsJson";
    private static final String VIDEO_RECORD_SEG_SEC = "video.record.segmentDurationSec";
    private static final String VIDEO_RECORD_NAMING_PATTERN = "video.record.namingPattern";
    private static final String WMS_SILO_TOTAL_COUNT = "wms.silo.totalCount";
    private static final String WMS_SILO_ZONES_JSON = "wms.silo.zonesJson";
    private static final String WMS_SILO_HIGH_PCT = "wms.silo.highLevelAlertPct";
    private static final String WMS_SILO_LOW_PCT = "wms.silo.lowLevelAlertPct";
    private static final String WMS_STEEL_MAX_LAYERS = "wms.steel.maxStackLayers";
    private static final String PSMS_MAX_JUDGE_MS = "psms.conflict.maxJudgeLatencyMs";
    private static final String PSMS_MIN_WINDOW_MIN = "psms.conflict.minWindowGapMin";
    private static final String PSMS_RECEIPT_TIMEOUT_SEC = "psms.workorder.receiptTimeoutSec";
    private static final String EHMS_HEALTH_WARN_SCORE = "ehms.health.warningScore";
    private static final String EHMS_HEALTH_CRIT_SCORE = "ehms.health.criticalScore";
    private static final String EHMS_INSPECTION_DAYS = "ehms.inspection.defaultCycleDays";
    private static final String SCS_AI_CONFIDENCE = "scs.ai.confidenceThreshold";
    private static final String SCS_GANTRY_WARN_M = "scs.gantry.minWarningSpacingM";
    private static final String SCS_GANTRY_HARD_M = "scs.gantry.minHardSpacingM";
    private static final String DTS_LAYER_VIS_JSON = "dts.layer.defaultVisibilityJson";
    private static final String AUDIT_TRUST_EVENTS_JSON = "audit.trust.enabledEventTypesJson";
    private static final java.util.regex.Pattern CAM_CODE_PATTERN = java.util.regex.Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    private static final java.util.regex.Pattern RAW_RTSP_OR_CRED_URL = java.util.regex.Pattern.compile("(?i)(rtsp://|[a-z][a-z0-9+.-]*://[^\\s/@]+:[^\\s/@]+@)");

    private static boolean isVideoCameraMappingsKey(String key) {
        return key != null && VIDEO_CAM_MAPPINGS_JSON.equalsIgnoreCase(key.trim());
    }

    private static boolean isExtendedJsonConfigKey(String key) {
        if (key == null) return false;
        String k = key.trim().toLowerCase(Locale.ROOT);
        return k.endsWith("json") && (k.startsWith("video.") || k.startsWith("dts.") || k.startsWith("scs.")
                || k.startsWith("public.") || k.startsWith("wms.silo.") || k.startsWith("audit.trust."));
    }

    @SuppressWarnings("unchecked")
    private static void validateStructuredPlatformJson(String key, String rawJson) {
        rejectEmbeddedSecretsInText(key, rawJson);
        Object parsed;
        try {
            parsed = JSON.readValue(rawJson, Object.class);
        } catch (Exception ex) {
            throw BizException.badRequest("配置项「" + key + "」JSON 解析失败：" + ex.getMessage());
        }
        String lower = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);

        if (DTS_LAYER_VIS_JSON.equalsIgnoreCase(lower)) {
            if (!(parsed instanceof Map<?, ?> map)) {
                throw BizException.badRequest("配置项「" + key + "」必须是 JSON 对象（图层开关键值表）");
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!(e.getValue() instanceof Boolean)) {
                    throw BizException.badRequest("配置项「" + key + "」图层开关 " + e.getKey() + " 必须是布尔值");
                }
            }
            return;
        }

        if (WMS_SILO_ZONES_JSON.equalsIgnoreCase(lower)) {
            if (!(parsed instanceof List<?> arr) || arr.isEmpty() || arr.size() > 32) {
                throw BizException.badRequest("配置项「" + key + "」必须是包含 1~32 项的 JSON 数组");
            }
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.size(); i++) {
                if (!(arr.get(i) instanceof Map<?, ?> m)) {
                    throw BizException.badRequest("配置项「" + key + "」第 " + (i + 1) + " 项必须是 JSON 对象");
                }
                String code = m.get("zoneCode") == null ? "" : String.valueOf(m.get("zoneCode")).trim();
                if (!CAM_CODE_PATTERN.matcher(code).matches()) {
                    throw BizException.badRequest("配置项「" + key + "」第 " + (i + 1) + " 项 zoneCode 格式无效");
                }
                if (!seen.add(code.toUpperCase(Locale.ROOT))) {
                    throw BizException.badRequest("配置项「" + key + "」存在重复 zoneCode：" + code);
                }
                String nameZh = m.get("nameZh") == null ? "" : String.valueOf(m.get("nameZh")).trim();
                if (nameZh.isBlank() || nameZh.length() > 128) {
                    throw BizException.badRequest("配置项「" + key + "」分区 " + code + " 必须提供非空 nameZh");
                }
                Object sNo = m.get("startSiloNo");
                Object eNo = m.get("endSiloNo");
                if (!(sNo instanceof Number) || !(eNo instanceof Number)) {
                    throw BizException.badRequest("配置项「" + key + "」分区 " + code + " 必须提供数字 startSiloNo / endSiloNo");
                }
                int sn = ((Number) sNo).intValue();
                int en = ((Number) eNo).intValue();
                if (sn < 1 || en > 120 || sn > en) {
                    throw BizException.badRequest("配置项「" + key + "」分区 " + code + " 仓号范围须满足 1 <= startSiloNo <= endSiloNo <= 120");
                }
                Object cap = m.get("capacityTon");
                if (cap != null && (!(cap instanceof Number) || ((Number) cap).doubleValue() <= 0)) {
                    throw BizException.badRequest("配置项「" + key + "」分区 " + code + " 的 capacityTon 须为正数");
                }
            }
            return;
        }

        if (AUDIT_TRUST_EVENTS_JSON.equalsIgnoreCase(lower)) {
            if (!(parsed instanceof List<?> arr) || arr.isEmpty() || arr.size() > 100) {
                throw BizException.badRequest("配置项「" + key + "」必须是包含 1~100 项的 JSON 数组");
            }
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.size(); i++) {
                Object elem = arr.get(i);
                if (!(elem instanceof Map<?, ?> m)) {
                    throw BizException.badRequest("配置项「" + key + "」第 " + (i + 1) + " 项必须是 JSON 对象");
                }
                String code = m.get("eventType") == null ? "" : String.valueOf(m.get("eventType")).trim();
                if (!CAM_CODE_PATTERN.matcher(code).matches()) {
                    throw BizException.badRequest("配置项「" + key + "」第 " + (i + 1) + " 项 eventType 格式无效");
                }
                if (!seen.add(code.toUpperCase(Locale.ROOT))) {
                    throw BizException.badRequest("配置项「" + key + "」存在重复 eventType：" + code);
                }
                String nameZh = m.get("nameZh") == null ? "" : String.valueOf(m.get("nameZh")).trim();
                if (nameZh.isBlank() || nameZh.length() > 128) {
                    throw BizException.badRequest("配置项「" + key + "」事件 " + code + " 必须提供非空 nameZh");
                }
                Object en = m.get("enabled");
                if (en != null && !(en instanceof Boolean)) {
                    throw BizException.badRequest("配置项「" + key + "」事件 " + code + " 的 enabled 必须是布尔值");
                }
            }
            return;
        }

        if (lower.startsWith("public.") && lower.endsWith("json")) {
            if (!(parsed instanceof List<?> arr) || arr.isEmpty() || arr.size() > 100) {
                throw BizException.badRequest("公共目录配置项「" + key + "」必须是包含 1~100 项的 JSON 数组");
            }
            String codeField = switch (lower) {
                case "public.cargo.typesjson" -> "cargoCode";
                case "public.workstation.catalogjson" -> "stationCode";
                case "public.equipment.typesjson" -> "typeCode";
                case "public.waitreason.catalogjson" -> "reasonCode";
                default -> "code";
            };
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.size(); i++) {
                Object elem = arr.get(i);
                if (!(elem instanceof Map<?, ?> m)) {
                    throw BizException.badRequest("公共目录「" + key + "」第 " + (i + 1) + " 项必须是 JSON 对象");
                }
                Object rawCode = m.get(codeField) != null ? m.get(codeField) : m.get("code");
                String code = rawCode == null ? "" : String.valueOf(rawCode).trim();
                if (!CAM_CODE_PATTERN.matcher(code).matches()) {
                    throw BizException.badRequest("公共目录「" + key + "」第 " + (i + 1) + " 项 " + codeField + " 格式无效");
                }
                if (!seen.add(code.toUpperCase(Locale.ROOT))) {
                    throw BizException.badRequest("公共目录「" + key + "」存在重复编码：" + code.toUpperCase(Locale.ROOT));
                }
                String nameZh = m.get("nameZh") == null ? "" : String.valueOf(m.get("nameZh")).trim();
                if (nameZh.isBlank() || nameZh.length() > 128) {
                    throw BizException.badRequest("公共目录「" + key + "」条目 " + code + " 必须提供非空 nameZh（≤128字）");
                }
                Object bizDom = m.get("bizDomain");
                if (bizDom != null) {
                    String bd = String.valueOf(bizDom).trim().toUpperCase(Locale.ROOT);
                    if (!Set.of("STEEL", "BULK", "COMMON", "ALL").contains(bd)) {
                        throw BizException.badRequest("公共目录「" + key + "」条目 " + code + " 的 bizDomain 仅支持 STEEL/BULK/COMMON");
                    }
                }
                Object enabled = m.get("enabled");
                if (enabled != null && !(enabled instanceof Boolean)) {
                    throw BizException.badRequest("公共目录「" + key + "」条目 " + code + " 的 enabled 必须是布尔值");
                }
            }
            return;
        }

        if (!(parsed instanceof List<?>) && !(parsed instanceof Map<?, ?>)) {
            throw BizException.badRequest("配置项「" + key + "」必须是合法的 JSON 数组或对象");
        }
    }

    private static void rejectEmbeddedSecretsInText(String key, String text) {
        if (text == null || text.isBlank()) return;
        if (RAW_RTSP_OR_CRED_URL.matcher(text).find()) {
            throw BizException.badRequest("安全规范禁止在「" + key + "」中写入裸 rtsp:// 或携带账号密码的流地址");
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("\"password\"") || lower.contains("\"passwd\"")
                || lower.contains("\"apikey\"") || lower.contains("\"secret\"")
                || lower.contains("\"accesstoken\"") || lower.contains("sk-")) {
            throw BizException.badRequest("安全规范禁止在「" + key + "」中存储明文密码、密钥或令牌");
        }
    }

    @SuppressWarnings("unchecked")
    private static void validateVideoCameraMappingsJson(String key, String rawJson) {
        rejectEmbeddedSecretsInText(key, rawJson);
        List<Object> arr;
        try {
            Object parsed = JSON.readValue(rawJson, Object.class);
            if (!(parsed instanceof List<?> list)) {
                throw BizException.badRequest("配置项「" + key + "」必须是合法的 JSON 数组");
            }
            arr = (List<Object>) list;
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BizException.badRequest("配置项「" + key + "」JSON 解析失败：" + ex.getMessage());
        }
        if (arr.isEmpty() || arr.size() > 64) {
            throw BizException.badRequest("配置项「" + key + "」摄像头映射条目数量须在 1~64 之间");
        }
        Set<String> seenCodes = new HashSet<>();
        for (int i = 0; i < arr.size(); i++) {
            Object elem = arr.get(i);
            if (!(elem instanceof Map<?, ?> map)) {
                throw BizException.badRequest("配置项「" + key + "」第 " + (i + 1) + " 项必须是 JSON 对象");
            }
            Object rawCode = map.get("cameraCode");
            String code = rawCode == null ? "" : String.valueOf(rawCode).trim();
            if (!CAM_CODE_PATTERN.matcher(code).matches()) {
                throw BizException.badRequest("配置项「" + key + "」第 " + (i + 1) + " 项 cameraCode 格式无效");
            }
            String upperCode = code.toUpperCase(Locale.ROOT);
            if (!seenCodes.add(upperCode)) {
                throw BizException.badRequest("配置项「" + key + "」存在重复 cameraCode：" + upperCode);
            }
            Object rawNameZh = map.get("nameZh");
            String nameZh = rawNameZh == null ? "" : String.valueOf(rawNameZh).trim();
            if (nameZh.isBlank() || nameZh.length() > 128) {
                throw BizException.badRequest("配置项「" + key + "」点位 " + upperCode + " 必须提供非空 nameZh（≤128字）");
            }
            Object rawNameEn = map.get("nameEn");
            if (rawNameEn != null && String.valueOf(rawNameEn).length() > 128) {
                throw BizException.badRequest("配置项「" + key + "」点位 " + upperCode + " 的 nameEn 不能超过 128 字符");
            }
            Object rawDevs = map.get("deviceCodes");
            if (rawDevs != null && !(rawDevs instanceof List<?>)) {
                throw BizException.badRequest("配置项「" + key + "」点位 " + upperCode + " 的 deviceCodes 必须是数组");
            }
            Object rawEnabled = map.get("enabled");
            if (rawEnabled != null && !(rawEnabled instanceof Boolean)) {
                throw BizException.badRequest("配置项「" + key + "」点位 " + upperCode + " 的 enabled 必须是布尔值");
            }
            for (String coordKey : List.of("cadX", "cadY", "cadZ")) {
                Object cv = map.get(coordKey);
                if (cv != null && !(cv instanceof Number)) {
                    throw BizException.badRequest("配置项「" + key + "」点位 " + upperCode + " 的 " + coordKey + " 必须是数字");
                }
            }
        }
    }

    private static void validateVideoNamingPattern(String pattern) {
        String p = pattern.trim();
        if (p.length() > 128) {
            throw BizException.badRequest("视频切片命名规范长度不能超过 128 字符");
        }
        if (p.contains("..") || p.contains("/") || p.contains("\\")) {
            throw BizException.badRequest("视频切片命名规范禁止包含路径分隔符或 .. 穿越字符");
        }
        if (!p.contains("{cameraCode}") || !p.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            throw BizException.badRequest("视频切片命名规范须包含 {cameraCode} 并以 .mp4 结尾");
        }
    }

    private static void validateKnownNumberRange(String key, String label, double n) {
        if (key == null) return;
        if (SCS_SEVERE_ALERT_M.equals(key) && (n < 0.5 || n > 50.0)) {
            throw BizException.badRequest("配置项「" + label + "」须在 0.5~50.0 米范围内");
        }
        if ((SCS_WARN_M.equals(key) || SCS_SEVERE_M.equals(key) || SCS_URGENT_M.equals(key)) && (n < 0.5 || n > 100.0)) {
            throw BizException.badRequest("配置项「" + label + "」须在 0.5~100.0 米范围内");
        }
        if (SCS_POS_TTL.equals(key) && (n < 5.0 || n > 300.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 5~300 秒整数");
        }
        if (VIDEO_CAM_TOTAL_COUNT.equals(key) && (n < 1.0 || n > 64.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 1~64 路整数");
        }
        if (VIDEO_RECORD_SEG_SEC.equals(key) && (n < 60.0 || n > 600.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 60~600 秒整数");
        }
        if (WMS_SILO_TOTAL_COUNT.equals(key) && (n < 1.0 || n > 120.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 1~120 座整数");
        }
        if ((WMS_SILO_HIGH_PCT.equals(key) || WMS_SILO_LOW_PCT.equals(key)) && (n < 1.0 || n > 99.0)) {
            throw BizException.badRequest("配置项「" + label + "」须在 1~99% 范围内");
        }
        if (WMS_STEEL_MAX_LAYERS.equals(key) && (n < 1.0 || n > 12.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 1~12 层整数");
        }
        if (PSMS_MAX_JUDGE_MS.equals(key) && (n < 100.0 || n > 60000.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 100~60000 毫秒整数");
        }
        if (PSMS_MIN_WINDOW_MIN.equals(key) && (n < 1.0 || n > 180.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 1~180 分钟整数");
        }
        if (PSMS_RECEIPT_TIMEOUT_SEC.equals(key) && (n < 5.0 || n > 300.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 5~300 秒整数");
        }
        if ((EHMS_HEALTH_WARN_SCORE.equals(key) || EHMS_HEALTH_CRIT_SCORE.equals(key)) && (n < 1.0 || n > 100.0)) {
            throw BizException.badRequest("配置项「" + label + "」须在 1~100 分范围内");
        }
        if (EHMS_INSPECTION_DAYS.equals(key) && (n < 1.0 || n > 365.0 || n != Math.floor(n))) {
            throw BizException.badRequest("配置项「" + label + "」须为 1~365 天整数");
        }
        if (SCS_AI_CONFIDENCE.equals(key) && (n < 0.10 || n > 0.99)) {
            throw BizException.badRequest("配置项「" + label + "」须在 0.10~0.99 范围内");
        }
        if ((SCS_GANTRY_WARN_M.equals(key) || SCS_GANTRY_HARD_M.equals(key)) && (n < 1.0 || n > 100.0)) {
            throw BizException.badRequest("配置项「" + label + "」须在 1.0~100.0 米范围内");
        }
    }

    /** 跨键单调与逻辑不等式校验：SCS 防撞三级距离、同轨门吊间距、EHMS 健康分分级线、WMS 筒仓高低料位线。 */
    private void validateScsCollisionOrdering(String scopeKind, String p, String r, String s, Map<String, String> overrides) {
        if (overrides == null || overrides.isEmpty()) return;
        boolean touchesCollision = overrides.containsKey(SCS_WARN_M)
                || overrides.containsKey(SCS_SEVERE_M)
                || overrides.containsKey(SCS_URGENT_M);
        boolean touchesGantry = overrides.containsKey(SCS_GANTRY_WARN_M) || overrides.containsKey(SCS_GANTRY_HARD_M);
        boolean touchesHealth = overrides.containsKey(EHMS_HEALTH_WARN_SCORE) || overrides.containsKey(EHMS_HEALTH_CRIT_SCORE);
        boolean touchesSilo = overrides.containsKey(WMS_SILO_HIGH_PCT) || overrides.containsKey(WMS_SILO_LOW_PCT);
        if (!touchesCollision && !touchesGantry && !touchesHealth && !touchesSilo) return;

        Map<String, String> merged = new HashMap<>();
        List<SysConfigItem> baseItems = ("GLOBAL".equals(scopeKind) || db == null)
                ? list()
                : listEffective(p, r, s != null ? s : (touchesSilo ? "WMS" : touchesHealth ? "EHMS" : "SCS"));
        for (SysConfigItem it : baseItems) {
            if (it.getKey() != null && it.getValue() != null) merged.put(it.getKey(), it.getValue());
        }
        merged.putAll(overrides);

        if (touchesCollision && merged.containsKey(SCS_WARN_M) && merged.containsKey(SCS_SEVERE_M) && merged.containsKey(SCS_URGENT_M)) {
            try {
                double warn = Double.parseDouble(merged.get(SCS_WARN_M).trim());
                double severe = Double.parseDouble(merged.get(SCS_SEVERE_M).trim());
                double urgent = Double.parseDouble(merged.get(SCS_URGENT_M).trim());
                if (!(urgent < severe && severe <= warn)) {
                    throw BizException.badRequest(
                            "SCS 防碰撞距离阈值须满足 urgentThresholdM(" + urgent + ") < severeThresholdM(" + severe + ") <= warningThresholdM(" + warn + ")");
                }
            } catch (NumberFormatException ignored) { }
        }
        if (touchesGantry && merged.containsKey(SCS_GANTRY_WARN_M) && merged.containsKey(SCS_GANTRY_HARD_M)) {
            try {
                double warnM = Double.parseDouble(merged.get(SCS_GANTRY_WARN_M).trim());
                double hardM = Double.parseDouble(merged.get(SCS_GANTRY_HARD_M).trim());
                if (!(hardM < warnM)) {
                    throw BizException.badRequest(
                            "同轨门吊防撞间距须满足 minHardSpacingM(" + hardM + ") < minWarningSpacingM(" + warnM + ")");
                }
            } catch (NumberFormatException ignored) { }
        }
        if (touchesHealth && merged.containsKey(EHMS_HEALTH_WARN_SCORE) && merged.containsKey(EHMS_HEALTH_CRIT_SCORE)) {
            try {
                double warnS = Double.parseDouble(merged.get(EHMS_HEALTH_WARN_SCORE).trim());
                double critS = Double.parseDouble(merged.get(EHMS_HEALTH_CRIT_SCORE).trim());
                if (!(critS < warnS)) {
                    throw BizException.badRequest(
                            "设备健康评分分级线须满足 criticalScore(" + critS + ") < warningScore(" + warnS + ")");
                }
            } catch (NumberFormatException ignored) { }
        }
        if (touchesSilo && merged.containsKey(WMS_SILO_HIGH_PCT) && merged.containsKey(WMS_SILO_LOW_PCT)) {
            try {
                double highPct = Double.parseDouble(merged.get(WMS_SILO_HIGH_PCT).trim());
                double lowPct = Double.parseDouble(merged.get(WMS_SILO_LOW_PCT).trim());
                if (!(lowPct < highPct)) {
                    throw BizException.badRequest(
                            "筒仓料位预警线须满足 lowLevelAlertPct(" + lowPct + ") < highLevelAlertPct(" + highPct + ")");
                }
            } catch (NumberFormatException ignored) { }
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
