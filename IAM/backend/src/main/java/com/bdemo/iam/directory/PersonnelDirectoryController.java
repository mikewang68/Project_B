package com.bdemo.iam.directory;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.common.R;
import com.bdemo.iam.security.JwtAuthFilter;
import com.bdemo.iam.security.LoginUser;
import com.bdemo.iam.sso.SsoServiceIdentity;
import com.bproject.iam.context.UserContext;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * 下游业务系统（PSMS 工单派发、SCS 安全联动、WMS 仓储、安卓移动端）只读人员目录 API。
 *
 * <p>强制按调用方所属项目/区域边界过滤，严禁跨项目读取人员，严禁暴露密码哈希或凭据。
 */
@RestController
@RequestMapping("/directory/personnel")
public class PersonnelDirectoryController {

  private final PersonnelProfileService profiles;
  @Autowired(required = false)
  private SsoServiceIdentity serviceIdentity;

  public PersonnelDirectoryController(PersonnelProfileService profiles) {
    this.profiles = profiles;
  }

  @GetMapping
  public R<Map<String, Object>> list(
      @RequestParam(required = false) String projectId,
      @RequestParam(required = false) String regionId,
      @RequestParam(required = false) String subsystemCode,
      @RequestParam(required = false) String jobType,
      @RequestParam(required = false) String workArea,
      @RequestParam(required = false) String teamId,
      @RequestParam(required = false) String dutyStatus,
      @RequestParam(required = false) Boolean dispatchable,
      @RequestParam(required = false) String keyword,
      @RequestHeader(value = "X-SSO-Service-Token", required = false) String serviceToken) {

    LoginUser user = JwtAuthFilter.currentUser();
    boolean isService = false;
    if (user == null) {
      if (serviceIdentity == null || serviceIdentity.matchAudience(serviceToken) == null) {
        throw BizException.unauthorized("需要有效登录会话或内部服务令牌");
      }
      isService = true;
    }

    String effectiveProject = projectId;
    String effectiveRegion = regionId;

    if (!isService) {
      UserContext ctx = user.getUserContext();
      boolean global = user.isSuperAdmin()
          || (ctx != null && Set.of("L1_SUPER", "L1_READONLY").contains(ctx.adminLevel()));
      if (!global) {
        if (ctx == null || ctx.projectId() == null || ctx.projectId().isBlank()) {
          return R.ok(Map.of("count", 0, "items", List.of()));
        }
        // 非 L1 严禁跨项目查人
        if (projectId != null && !projectId.isBlank() && !projectId.equals(ctx.projectId())) {
          throw BizException.forbidden("禁止跨项目查询人员目录");
        }
        effectiveProject = ctx.projectId();
        if (!"L2_PROJECT".equals(ctx.adminLevel())) {
          if (regionId != null && !regionId.isBlank() && !regionId.equals(ctx.regionId())) {
            throw BizException.forbidden("禁止跨作业区域查询人员目录");
          }
          effectiveRegion = ctx.regionId();
        }
      }
    } else {
      // 服务间调用必须显式指定 projectId，防全库盲扫
      if (effectiveProject == null || effectiveProject.isBlank()) {
        throw BizException.badRequest("服务间查询人员目录必须指定 projectId");
      }
    }

    List<Map<String, Object>> items = profiles.queryDirectory(
        effectiveProject, effectiveRegion, subsystemCode, jobType, workArea, dutyStatus, dispatchable, keyword, teamId);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("projectId", effectiveProject);
    out.put("regionId", effectiveRegion);
    out.put("count", items.size());
    out.put("items", items);
    return R.ok(out);
  }
}
