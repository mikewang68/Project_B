package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * S1 对接边界校验器：统一校验服务凭据（常量时间比对、三方向独立、严禁复用 DTS/IAM/SYS 令牌）
 * 与项目/区域/场站/作业区范围隔离。
 *
 * <p>严禁在异常消息或日志中输出任何令牌明文。</p>
 */
@Component
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsScopeValidator {

    private final PsmsIntegrationProperties props;
    private final String dtsInboundServiceToken;
    private final String dtsReadTokenEnv;
    private final String iamServiceToken;
    private final String sysServiceToken;

    public PsmsScopeValidator(PsmsIntegrationProperties props) {
        this(props, "", "", "", "");
    }

    @Autowired
    public PsmsScopeValidator(
            PsmsIntegrationProperties props,
            @Value("${app.dts-integration.inbound-service-token:}") String dtsInboundServiceToken,
            @Value("${GY_DTS_READ_TOKEN:}") String dtsReadTokenEnv,
            @Value("${app.security.iam-service-token:}") String iamServiceToken,
            @Value("${app.sys.service-token:}") String sysServiceToken) {
        this.props = props;
        this.dtsInboundServiceToken = dtsInboundServiceToken == null ? "" : dtsInboundServiceToken.trim();
        this.dtsReadTokenEnv = dtsReadTokenEnv == null ? "" : dtsReadTokenEnv.trim();
        this.iamServiceToken = iamServiceToken == null ? "" : iamServiceToken.trim();
        this.sysServiceToken = sysServiceToken == null ? "" : sysServiceToken.trim();
    }

    /**
     * 校验 S1 调用 SCS 联锁接口时携带的服务凭据。
     * 若配置了 {@code inboundServiceToken}，缺失、复用 DTS/IAM/SYS/其他方向令牌或不一致一律 403（fail-closed）。
     */
    public void verifyInboundServiceToken(String authorizationHeader) {
        verifyInboundServiceToken(
                authorizationHeader,
                props.getInboundServiceToken(),
                dtsInboundServiceToken,
                dtsReadTokenEnv,
                iamServiceToken,
                sysServiceToken,
                props.getProcessReadToken(),
                props.getRevocationCallbackToken());
    }

    /** 校验 S1 入站令牌未复用 DTS/IAM/SYS 或其余两个 PSMS 方向令牌。 */
    public String checkInboundTokenIsolation() {
        return checkInboundTokenIsolation(
                props.getInboundServiceToken(),
                dtsInboundServiceToken,
                dtsReadTokenEnv,
                iamServiceToken,
                sysServiceToken,
                props.getProcessReadToken(),
                props.getRevocationCallbackToken());
    }

    /** 统一单一真源：供 {@link PsmsScopeValidator} 与 {@code SecurityInterceptor} 前置门禁共用，消除口径差异。 */
    public static String checkInboundTokenIsolation(
            String inboundToken,
            String dtsInboundServiceToken,
            String dtsReadTokenEnv,
            String iamServiceToken,
            String sysServiceToken,
            String processReadToken,
            String revocationCallbackToken) {
        if (isBlank(inboundToken)) {
            return "未配置工艺对接服务凭据（SCS_PSMS_INBOUND_SERVICE_TOKEN）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(inboundToken, dtsInboundServiceToken, dtsReadTokenEnv)) {
            return "禁止复用 DTS 令牌作为工艺入站服务凭据（fail-closed）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(inboundToken, iamServiceToken, sysServiceToken)) {
            return "禁止复用 IAM/SYS 令牌作为工艺入站服务凭据（fail-closed）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(inboundToken, processReadToken, revocationCallbackToken)) {
            return "工艺三方向服务凭据必须相互独立，禁止复用（fail-closed）";
        }
        return null;
    }

    /** 统一入站凭据校验（常量时间比对 + 全向防复用隔离），不通过抛 403 {@link ApiException}。 */
    public static void verifyInboundServiceToken(
            String authorizationHeader,
            String expectedInboundToken,
            String dtsInboundServiceToken,
            String dtsReadTokenEnv,
            String iamServiceToken,
            String sysServiceToken,
            String processReadToken,
            String revocationCallbackToken) {
        String expected = expectedInboundToken == null ? "" : expectedInboundToken.trim();
        if (expected.isBlank()) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "未配置工艺对接服务凭据，拒绝访问（fail-closed）");
        }
        String isolationError = checkInboundTokenIsolation(
                expected,
                dtsInboundServiceToken,
                dtsReadTokenEnv,
                iamServiceToken,
                sysServiceToken,
                processReadToken,
                revocationCallbackToken);
        if (isolationError != null) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN, isolationError);
        }
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "缺少工艺服务身份凭据");
        }
        String provided = authorizationHeader.substring(7).trim();
        if (provided.isBlank()
                || PsmsEndpointGuard.equalsAnySecret(
                        provided,
                        dtsInboundServiceToken,
                        dtsReadTokenEnv,
                        iamServiceToken,
                        sysServiceToken,
                        processReadToken,
                        revocationCallbackToken)
                || !MessageDigest.isEqual(
                        provided.getBytes(StandardCharsets.UTF_8),
                        expected.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "工艺服务身份凭据不符");
        }
    }

    /** 校验 SCS 读工艺令牌未复用 DTS/IAM/SYS 或其余两个 PSMS 方向令牌。 */
    public String checkProcessReadTokenIsolation() {
        String token = props.getProcessReadToken();
        if (isBlank(token)) {
            return "未配置工艺只读服务凭据（GY_SCS_READ_TOKEN）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, dtsInboundServiceToken, dtsReadTokenEnv)) {
            return "禁止复用 DTS 令牌访问工艺只读接口（fail-closed）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, iamServiceToken, sysServiceToken)) {
            return "禁止复用 IAM/SYS 令牌访问工艺只读接口（fail-closed）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, props.getInboundServiceToken(), props.getRevocationCallbackToken())) {
            return "工艺三方向服务凭据必须相互独立，禁止复用（fail-closed）";
        }
        return null;
    }

    /** 校验 SCS 推撤销回调令牌未复用 DTS/IAM/SYS 或其余两个 PSMS 方向令牌。 */
    public String checkRevocationCallbackTokenIsolation() {
        String token = props.getRevocationCallbackToken();
        if (isBlank(token)) {
            return "未配置 S1 撤销回调服务凭据（PSMS_REVOCATION_CALLBACK_TOKEN）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, dtsInboundServiceToken, dtsReadTokenEnv)) {
            return "禁止复用 DTS 令牌推送许可撤销回调（fail-closed）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, iamServiceToken, sysServiceToken)) {
            return "禁止复用 IAM/SYS 令牌推送许可撤销回调（fail-closed）";
        }
        if (PsmsEndpointGuard.equalsAnySecret(token, props.getProcessReadToken(), props.getInboundServiceToken())) {
            return "工艺三方向服务凭据必须相互独立，禁止复用（fail-closed）";
        }
        return null;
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
