package com.bdemo.iam.directory;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.org.OrgService;
import com.bdemo.iam.user.domain.User;
import java.sql.Date;
import java.time.LocalDate;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 统一人员扩展档案服务（WP3：工号/工种/作业区/特种资质/在岗状态/是否可派单/移动端绑定）。
 * 对未执行 v22/002 迁移的旧测试库自动降级跳过，保证 100% 向后兼容。
 */
@Service
public class PersonnelProfileService {

  private static final Set<String> DUTY_STATUSES = Set.of("ON_DUTY", "OFF_DUTY", "LEAVE", "SUSPENDED");

  @Autowired(required = false)
  private JdbcTemplate db;

  @Autowired(required = false)
  private OrgService orgService;

  public record ProfileUpdate(
      String employeeNo,
      String jobType,
      String workArea,
      String qualificationNo,
      String qualificationExpireAt,
      String dutyStatus,
      Boolean dispatchable,
      String mobileDeviceId,
      String teamId) {
    /** 兼容旧版 8 参构造（未指定 teamId 时不触碰现有班组归属）。 */
    public ProfileUpdate(
        String employeeNo,
        String jobType,
        String workArea,
        String qualificationNo,
        String qualificationExpireAt,
        String dutyStatus,
        Boolean dispatchable,
        String mobileDeviceId) {
      this(employeeNo, jobType, workArea, qualificationNo, qualificationExpireAt,
          dutyStatus, dispatchable, mobileDeviceId, null);
    }
  }

  public void hydrate(User user) {
    if (db == null || user == null || user.getId() == null) return;
    if (!hasProfileColumns()) return;
    try {
      var rows = db.queryForList(
          "SELECT employee_no, job_type, work_area, qualification_no, qualification_expire_at,"
              + " duty_status, dispatchable, mobile_device_id"
              + " FROM iam.iam_user WHERE id=? AND deleted=0",
          user.getId());
      if (rows.isEmpty()) return;
      var r = rows.get(0);
      user.setEmployeeNo(str(r.get("employee_no")));
      user.setJobType(str(r.get("job_type")));
      user.setWorkArea(str(r.get("work_area")));
      user.setQualificationNo(str(r.get("qualification_no")));
      Object exp = r.get("qualification_expire_at");
      user.setQualificationExpireAt(exp == null ? null : exp.toString());
      user.setDutyStatus(r.get("duty_status") == null ? "ON_DUTY" : String.valueOf(r.get("duty_status")));
      user.setDispatchable(Boolean.TRUE.equals(r.get("dispatchable")));
      user.setMobileDeviceId(str(r.get("mobile_device_id")));
    } catch (Exception ignored) {
      // 旧版无 v22 扩展列的库自动忽略
    }
  }

  @Transactional
  public Map<String, Object> updateProfile(String userId, ProfileUpdate input) {
    if (db == null) throw BizException.badRequest("当前运行模式不支持人员扩展档案维护");
    if (input == null) throw BizException.badRequest("人员档案参数不能为空");
    Integer exists = db.queryForObject("SELECT count(*) FROM iam.iam_user WHERE id=? AND deleted=0", Integer.class, userId);
    if (exists == null || exists != 1) throw BizException.notFound("用户不存在");

    String empNo = clean(input.employeeNo(), 64);
    if (empNo != null && !empNo.matches("^[A-Za-z0-9_-]{2,64}$")) {
      throw BizException.badRequest("工号格式无效（仅支持字母、数字、下划线和连字符）");
    }
    if (empNo != null) {
      Integer dup = db.queryForObject(
          "SELECT count(*) FROM iam.iam_user WHERE employee_no=? AND id<>? AND deleted=0",
          Integer.class, empNo, userId);
      if (dup != null && dup > 0) throw BizException.conflict("工号已被其他人员占用：" + empNo);
    }
    String jobType = clean(input.jobType(), 64);
    String workArea = clean(input.workArea(), 128);
    String qualNo = clean(input.qualificationNo(), 128);
    Date qualExpire = null;
    if (input.qualificationExpireAt() != null && !input.qualificationExpireAt().isBlank()) {
      try {
        qualExpire = Date.valueOf(LocalDate.parse(input.qualificationExpireAt().trim()));
      } catch (Exception e) {
        throw BizException.badRequest("作业资质有效期格式无效，须为 YYYY-MM-DD");
      }
    }
    String duty = input.dutyStatus() == null || input.dutyStatus().isBlank()
        ? "ON_DUTY" : input.dutyStatus().trim().toUpperCase(Locale.ROOT);
    if (!DUTY_STATUSES.contains(duty)) {
      throw BizException.badRequest("在岗状态无效，仅支持 ON_DUTY/OFF_DUTY/LEAVE/SUSPENDED");
    }
    boolean dispatchable = Boolean.TRUE.equals(input.dispatchable());
    String mobileDevice = clean(input.mobileDeviceId(), 128);

    db.update(
        "UPDATE iam.iam_user SET employee_no=?, job_type=?, work_area=?, qualification_no=?,"
            + " qualification_expire_at=?, duty_status=?, dispatchable=?,"
            + " mobile_device_id=COALESCE(?, mobile_device_id), updated_at=CURRENT_TIMESTAMP"
            + " WHERE id=? AND deleted=0",
        empNo, jobType, workArea, qualNo, qualExpire, duty, dispatchable, mobileDevice, userId);

    // 班组归属同步（仅当显式传入 teamId 字段时触发；null=不改动班组，空串=清空班组仅保留上级组织）
    if (input.teamId() != null) {
      if (orgService == null) throw BizException.badRequest("组织服务未就绪，暂不支持按班组维护");
      String trimmedTeamId = clean(input.teamId(), 64);
      List<String> currentChain = resolveUserOrgCodeChain(userId);
      List<String> targetChain;
      if (trimmedTeamId == null) {
        // 显式传空串：移除链尾的 group 层级（若存在），保留 company/dept 上级组织
        targetChain = new ArrayList<>(currentChain);
        if (!targetChain.isEmpty() && isGroupCode(targetChain.get(targetChain.size() - 1))) {
          targetChain.remove(targetChain.size() - 1);
        }
        if (targetChain.isEmpty()) {
          throw BizException.badRequest("该人员当前组织路径无可用上级组织，清空班组请先设置所属公司/部门");
        }
      } else {
        targetChain = resolveFullChainForGroupCode(trimmedTeamId);
      }
      OrgService.OrgResolveResult org = orgService.resolve(targetChain);
      db.update(
          "UPDATE iam.iam_user SET zone=?, company=?, dept=?, group_name=?,"
              + " zone_code=?, company_code=?, dept_code=?, group_code=?,"
              + " org_path=?, org_codes=?, updated_at=CURRENT_TIMESTAMP WHERE id=? AND deleted=0",
          org.zone, org.company, org.dept, org.group,
          org.zoneCode, org.companyCode, org.deptCode, org.groupCode,
          org.orgPath, String.join(",", targetChain), userId);
    }

    return getProfileMap(userId);
  }

  private List<String> resolveUserOrgCodeChain(String userId) {
    var rows = db.queryForList(
        "SELECT zone_code, company_code, dept_code, group_code, org_codes FROM iam.iam_user WHERE id=? AND deleted=0",
        userId);
    if (rows.isEmpty()) return List.of();
    var r = rows.get(0);
    List<String> chain = new ArrayList<>();
    for (String col : List.of("zone_code", "company_code", "dept_code", "group_code")) {
      Object v = r.get(col);
      if (v != null && !String.valueOf(v).isBlank()) chain.add(String.valueOf(v).trim());
    }
    if (chain.isEmpty() && r.get("org_codes") != null) {
      for (String c : String.valueOf(r.get("org_codes")).split(",")) {
        if (!c.isBlank()) chain.add(c.trim());
      }
    }
    return chain;
  }

  private boolean isGroupCode(String code) {
    Integer n = db.queryForObject(
        "SELECT count(*) FROM iam.iam_org WHERE org_code=? AND org_type='group'", Integer.class, code);
    return n != null && n > 0;
  }

  /** 由班组编码（group.org_code）沿父链回溯得到 [zone, company, dept, group] 完整编码链，交由 OrgService 强校验连续性。 */
  private List<String> resolveFullChainForGroupCode(String groupCode) {
    Map<String, Object> start = findOrgByCode(groupCode);
    if (start == null) throw BizException.badRequest("班组编码不存在：" + groupCode);
    if (!"group".equals(String.valueOf(start.get("org_type")))) {
      throw BizException.badRequest("teamId 必须是 group 类型的班组编码：" + groupCode);
    }
    List<String> reversed = new ArrayList<>();
    String curCode = groupCode;
    Set<String> visited = new HashSet<>();
    while (curCode != null) {
      if (!visited.add(curCode)) throw BizException.badRequest("组织树存在循环引用：" + groupCode);
      Map<String, Object> row = findOrgByCode(curCode);
      if (row == null) throw BizException.badRequest("班组上级组织链不完整：" + groupCode);
      if (!"active".equals(String.valueOf(row.get("status")))) {
        throw BizException.badRequest("班组或其上级组织已停用：" + curCode);
      }
      reversed.add(String.valueOf(row.get("org_code")));
      Object pid = row.get("parent_id");
      if (pid == null || String.valueOf(pid).isBlank()) {
        curCode = null;
      } else {
        var parentRows = db.queryForList("SELECT org_code FROM iam.iam_org WHERE id=?", String.valueOf(pid));
        if (parentRows.isEmpty()) throw BizException.badRequest("班组上级组织链断裂：" + groupCode);
        curCode = String.valueOf(parentRows.get(0).get("org_code"));
      }
    }
    Collections.reverse(reversed);
    return reversed;
  }

  private Map<String, Object> findOrgByCode(String code) {
    var rows = db.queryForList("SELECT org_code, parent_id, org_type, status FROM iam.iam_org WHERE org_code=?", code);
    return rows.isEmpty() ? null : rows.get(0);
  }

  public void bindMobileDevice(String userId, String deviceId) {
    if (db == null || deviceId == null || deviceId.isBlank()) return;
    if (!hasProfileColumns()) return;
    try {
      String cleanDev = clean(deviceId, 128);
      if (cleanDev != null) {
        db.update("UPDATE iam.iam_user SET mobile_device_id=?, updated_at=CURRENT_TIMESTAMP WHERE id=? AND deleted=0",
            cleanDev, userId);
      }
    } catch (Exception ignored) {
      // 容忍旧结构
    }
  }

  /** 支持工号反查登录用户名（移动端一线司机可用工号登录）。 */
  public String resolveUsernameByAccountOrEmployeeNo(String account) {
    if (account == null || account.isBlank()) return "";
    String trimmed = account.trim();
    if (db == null) return trimmed;
    try {
      var byUser = db.queryForList(
          "SELECT username FROM iam.iam_user WHERE lower(trim(username))=lower(trim(?)) AND deleted=0",
          String.class, trimmed);
      if (!byUser.isEmpty()) return byUser.get(0);
      if (!hasProfileColumns()) return trimmed;
      var byEmp = db.queryForList(
          "SELECT username FROM iam.iam_user WHERE lower(trim(employee_no))=lower(trim(?)) AND deleted=0",
          String.class, trimmed);
      if (!byEmp.isEmpty()) return byEmp.get(0);
    } catch (Exception ignored) {
      // 容忍旧结构
    }
    return trimmed;
  }

  public Map<String, Object> getProfileMap(String userId) {
    if (db == null) return Map.of();
    var rows = db.queryForList(
        "SELECT id AS \"userId\", username, display_name AS \"displayName\", phone, email, status,"
            + " employee_no AS \"employeeNo\", job_type AS \"jobType\", work_area AS \"workArea\","
            + " group_code AS \"teamId\", group_name AS \"teamName\","
            + " qualification_no AS \"qualificationNo\", qualification_expire_at AS \"qualificationExpireAt\","
            + " duty_status AS \"dutyStatus\", dispatchable, mobile_device_id AS \"mobileDeviceId\","
            + " org_path AS \"orgPath\", project_id AS \"projectId\", region_id AS \"regionId\","
            + " subsystem_code AS \"subsystemCode\", admin_level AS \"adminLevel\""
            + " FROM iam.iam_user WHERE id=? AND deleted=0",
        userId);
    return rows.isEmpty() ? Map.of() : rows.get(0);
  }

  /** 兼容旧版 8 参目录查询（不启用 teamId 精确筛选）。 */
  public List<Map<String, Object>> queryDirectory(
      String projectId,
      String regionId,
      String subsystemCode,
      String jobType,
      String workArea,
      String dutyStatus,
      Boolean dispatchable,
      String keyword) {
    return queryDirectory(projectId, regionId, subsystemCode, jobType, workArea, dutyStatus, dispatchable, keyword, null);
  }

  /** 面向下游业务系统（PSMS/SCS/WMS/移动端）的可派单人员只读目录查询，强制按范围隔离、零敏感字段。 */
  public List<Map<String, Object>> queryDirectory(
      String projectId,
      String regionId,
      String subsystemCode,
      String jobType,
      String workArea,
      String dutyStatus,
      Boolean dispatchable,
      String keyword,
      String teamId) {
    if (db == null) return List.of();
    StringBuilder sql = new StringBuilder(
        "SELECT id AS \"userId\", username, display_name AS \"displayName\", phone, status,"
            + " employee_no AS \"employeeNo\", job_type AS \"jobType\", work_area AS \"workArea\","
            + " group_code AS \"teamId\", group_name AS \"teamName\","
            + " qualification_no AS \"qualificationNo\", qualification_expire_at AS \"qualificationExpireAt\","
            + " duty_status AS \"dutyStatus\", dispatchable, org_path AS \"orgPath\","
            + " project_id AS \"projectId\", region_id AS \"regionId\", subsystem_code AS \"subsystemCode\","
            + " admin_level AS \"adminLevel\""
            + " FROM iam.iam_user WHERE deleted=0 AND status='active'");
    List<Object> args = new ArrayList<>();
    if (projectId != null && !projectId.isBlank()) {
      sql.append(" AND project_id=?");
      args.add(projectId.trim());
    }
    if (regionId != null && !regionId.isBlank()) {
      sql.append(" AND region_id=?");
      args.add(regionId.trim());
    }
    if (subsystemCode != null && !subsystemCode.isBlank()) {
      sql.append(" AND subsystem_code=?");
      args.add(subsystemCode.trim().toUpperCase(Locale.ROOT));
    }
    if (jobType != null && !jobType.isBlank()) {
      sql.append(" AND job_type=?");
      args.add(jobType.trim());
    }
    if (workArea != null && !workArea.isBlank()) {
      sql.append(" AND lower(coalesce(work_area,'')) LIKE lower(?)");
      args.add("%" + workArea.trim() + "%");
    }
    if (teamId != null && !teamId.isBlank()) {
      sql.append(" AND group_code=?");
      args.add(teamId.trim());
    }
    if (dutyStatus != null && !dutyStatus.isBlank()) {
      sql.append(" AND duty_status=?");
      args.add(dutyStatus.trim().toUpperCase(Locale.ROOT));
    }
    if (dispatchable != null) {
      sql.append(" AND dispatchable=?");
      args.add(dispatchable);
    }
    if (keyword != null && !keyword.isBlank()) {
      String kw = "%" + keyword.trim() + "%";
      sql.append(" AND (lower(username) LIKE lower(?) OR lower(display_name) LIKE lower(?)"
          + " OR lower(coalesce(employee_no,'')) LIKE lower(?) OR lower(coalesce(phone,'')) LIKE lower(?))");
      args.add(kw); args.add(kw); args.add(kw); args.add(kw);
    }
    sql.append(" ORDER BY employee_no NULLS LAST, display_name ASC, id ASC");
    return db.queryForList(sql.toString(), args.toArray());
  }

  private boolean hasProfileColumns() {
    if (db == null) return false;
    try {
      Integer cnt = db.queryForObject(
          "SELECT count(*) FROM information_schema.columns"
              + " WHERE table_schema='iam' AND table_name='iam_user' AND column_name='employee_no'",
          Integer.class);
      return cnt != null && cnt > 0;
    } catch (Exception ignored) {
      return false;
    }
  }

  private static String clean(String raw, int max) {
    if (raw == null || raw.isBlank()) return null;
    String s = raw.trim();
    if (s.length() > max) throw BizException.badRequest("字段长度超过限制：" + max);
    return s;
  }

  private static String str(Object v) {
    return v == null ? null : String.valueOf(v);
  }
}
