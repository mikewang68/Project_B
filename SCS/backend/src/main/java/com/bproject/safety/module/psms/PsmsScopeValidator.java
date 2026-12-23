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

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
