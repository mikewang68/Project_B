package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * S1 对接边界校验器：统一校验服务凭据（常量时间比对）与项目/区域/场站/作业区范围隔离。
 *
 * <p>严禁在异常消息或日志中输出任何令牌明文。</p>
 */
@Component
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsScopeValidator {

    private final PsmsIntegrationProperties props;

    public PsmsScopeValidator(PsmsIntegrationProperties props) {
        this.props = props;
    }

    /**
     * 校验 S1 调用 SCS 联锁接口时携带的服务凭据。
     * 若配置了 {@code inboundServiceToken}，缺失或不一致一律 403（遵循契约：缺凭据或身份不符为 403）。
     */
    public void verifyInboundServiceToken(String authorizationHeader) {
        String expected = props.getInboundServiceToken();
        if (expected == null || expected.isBlank()) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "未配置工艺对接服务凭据，拒绝访问（fail-closed）");
        }
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "缺少工艺服务身份凭据");
        }
        String provided = authorizationHeader.substring(7).trim();
        if (provided.isBlank() || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "工艺服务身份凭据不符");
        }
    }

    /** 校验项目、区域与场站三元组隔离。 */
    public void verifySiteScope(String projectId, String regionId, String siteId) {
        if (isBlank(projectId) || isBlank(regionId) || isBlank(siteId)) {
            throw ApiException.badRequest("须提供 projectId、regionId 与 siteId");
        }
        if (!props.getProjectId().equals(projectId.trim())
                || !props.getRegionId().equals(regionId.trim())
                || !props.getSiteId().equals(siteId.trim())) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "项目、区域或场站不在本联锁服务授权范围内");
        }
    }

    /** 校验作业区域是否在允许白名单内（跨区域访问强制 403 隔离）。 */
    public void verifyAreaAllowed(String areaCode) {
        if (isBlank(areaCode)) {
            throw ApiException.badRequest("须提供 areaCode");
        }
        String normalized = areaCode.trim().toUpperCase(Locale.ROOT);
        boolean allowed = props.getAllowedAreaCodes().stream()
                .filter(code -> code != null && !code.isBlank())
                .map(code -> code.trim().toUpperCase(Locale.ROOT))
                .anyMatch(normalized::equals);
        if (!allowed) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "区域不在本接口授权隔离范围内: " + areaCode.trim());
        }
    }

    /**
     * 校验当前登录用户/操作员的中央多租户作用域是否覆盖 PSMS 配置的 {@code (projectId, regionId, "SCS")}。
     * 与 {@code TaskReviewService.isPsmsAllowedInCurrentScope()} 语义对齐：
     * 无中央上下文（如 S1 服务间凭据或未启用中央 scope 的本地测试）与 GLOBAL 放行；
     * DENY 或不含本场站三元组的 SCOPED 租户一律拒绝。
     */
    public boolean isAllowedInCurrentTenantScope() {
        var ctx = com.bproject.safety.config.ScsCentralScope.current();
        if (ctx == null) {
            return true;
        }
        if (ctx.scopeMode() == com.bproject.iam.context.ScopeSql.Mode.DENY) {
            return false;
        }
        if (ctx.global()) {
            return true;
        }
        if (ctx.scopeMode() != com.bproject.iam.context.ScopeSql.Mode.SCOPED
                || ctx.activeScope() == null || ctx.activeScope().isEmpty()) {
            return false;
        }
        if (isBlank(props.getProjectId()) || isBlank(props.getRegionId())) {
            return false;
        }
        for (var tuple : ctx.activeScope()) {
            if (tuple != null
                    && props.getProjectId().equals(tuple.projectId())
                    && props.getRegionId().equals(tuple.regionId())
                    && "SCS".equals(tuple.subsystemCode())) {
                return true;
            }
        }
        return false;
    }

    /** 校验当前操作端租户作用域匹配本 PSMS 场站，越权直接抛 403 FORBIDDEN_SCOPE_MISMATCH。 */
    public void requireCurrentTenantScope() {
        if (!isAllowedInCurrentTenantScope()) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "当前租户作用域不在本场站工艺联锁（PSMS）授权范围内");
        }
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
