package com.bproject.safety.config;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiError;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.common.web.TraceIdFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 安全鉴权与权限拦截器（API-Key、验签 JWT、IAM 服务端验票）。
 *
 * <p>安全边界（G4 修复后）：
 *
 * <ol>
 *   <li>机器凭据：{@code X-API-Key} 常量时间比较，仅用于边缘节点上报。
 *   <li>用户凭据：{@code Authorization: Bearer <JWT>} 必须通过 {@link JwtVerifier} 验签，
 *       算法白名单 HS256/384/512，校验 {@code exp}/{@code nbf}、可选 {@code iss}/{@code aud}。
 *       签名不通过、{@code alg=none}、过期、受众不符一律 401。
 *   <li>SSO 票据：{@code X-SSO-Ticket} 交由 {@link ScsIamTicketValidator} 调 IAM 原子消费验票，
 *       主体与范围由 IAM 返回，不再信任前端自述 claims。
 *   <li>跨 Scope 隔离：主体受众必须落在 safety/scs，否则 403 FORBIDDEN_SCOPE_MISMATCH。
 *   <li>只读审计角色 {@code PLATFORM_AUDITOR_READONLY}：读放行，写操作前置硬拦截 403。
 * </ol>
 *
 * <p>已删除的生产后门：固定 {@code bearer-token} 直通、{@code "scs-readonly-token"} 固定只读票、
 * {@code token.contains("readonly")} 子串判定、以及由请求头 {@code X-User-Roles} 提升权限。
 */
@Component
public class SecurityInterceptor implements HandlerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(SecurityInterceptor.class);

    public static final String ATTR_USER_SUB = "security.user.sub";
    public static final String ATTR_USER_ROLES = "security.user.roles";
    public static final String ATTR_USER_PERMISSIONS = "security.user.permissions";

    public static final String ROLE_PLATFORM_AUDITOR_READONLY = "PLATFORM_AUDITOR_READONLY";

    private final boolean enabled;
    private final String expectedApiKey;
    private final String expectedBearerToken;
    private final ObjectMapper objectMapper;
    private final JwtVerifier jwtVerifier;
    private final ScsIamTicketValidator ticketValidator;
    private final boolean jwtSecretConfigured;
    private final String jwtIssuerConfigured;
    @Value("${app.security.browser-sso-only:${app.security.enabled:true}}") private boolean browserSsoOnly;
    @Value("${app.psms-integration.enabled:false}") private boolean psmsIntegrationEnabled;
    @Value("${app.psms-integration.inbound-service-token:}") private String psmsInboundServiceToken;
    @Value("${app.psms-integration.process-read-token:}") private String psmsProcessReadToken = "";
    @Value("${app.psms-integration.revocation-callback-token:}") private String psmsRevocationCallbackToken = "";
    @Value("${app.dts-integration.enabled:true}") private boolean dtsIntegrationEnabled = true;
    @Value("${app.dts-integration.inbound-service-token:}") private String dtsInboundServiceToken = "";
    @Value("${GY_DTS_READ_TOKEN:}") private String dtsReadTokenEnv = "";
    @Value("${app.security.iam-service-token:}") private String iamServiceToken = "";
    @Value("${app.sys.service-token:}") private String sysServiceToken = "";
    @Value("${app.dts-integration.default-project-id:PROJECT_B}") private String dtsDefaultProjectId = "PROJECT_B";
    @Value("${app.dts-integration.default-region-id:SHEN_TIE}") private String dtsDefaultRegionId = "SHEN_TIE";
    @Value("${app.dts.inbound-allowed-scopes:${app.dts-integration.inbound-allowed-scopes:}}")
    private String dtsInboundAllowedScopes = "";
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.bproject.safety.module.psms.PsmsScopeValidator psmsScopeValidator;
    public boolean isUnifiedSessionRequired(){return browserSsoOnly;}

    /** 单元测试辅助：配置 DTS 只读服务凭据通道。 */
    void configureDtsIntegration(boolean enabled, String token) {
        this.dtsIntegrationEnabled = enabled;
        this.dtsInboundServiceToken = token == null ? "" : token;
    }

    /** 单元测试辅助：配置 DTS 服务端固定白名单作用域（如 PROJECT_B:SHEN_TIE）。 */
    void configureDtsAllowedScopes(String defaultProjectId, String defaultRegionId, String allowedScopes) {
        if (defaultProjectId != null && !defaultProjectId.isBlank()) {
            this.dtsDefaultProjectId = defaultProjectId.trim();
        }
        if (defaultRegionId != null && !defaultRegionId.isBlank()) {
            this.dtsDefaultRegionId = defaultRegionId.trim();
        }
        this.dtsInboundAllowedScopes = allowedScopes == null ? "" : allowedScopes.trim();
    }

    /** 单元测试辅助：切换浏览器统一入口模式。 */
    void setBrowserSsoOnly(boolean browserSsoOnly) {
        this.browserSsoOnly = browserSsoOnly;
    }
    @org.springframework.beans.factory.annotation.Autowired private ScsLocalPolicy localPolicy;
    @org.springframework.beans.factory.annotation.Autowired private ScsMachineRegistry machineRegistry;

    public SecurityInterceptor(
            boolean enabled, String expectedApiKey, String expectedBearerToken,
            String jwtSecret, String jwtIssuer, long clockSkewSeconds,
            String iamBaseUrl, String iamServiceToken, String iamAudience, long iamTimeoutMs,
            ObjectMapper objectMapper) {
        this(enabled, expectedApiKey, expectedBearerToken, jwtSecret, jwtIssuer, clockSkewSeconds,
                iamBaseUrl, iamServiceToken, iamAudience, iamTimeoutMs, 3000, objectMapper,
                "", "", "HS256,HS384,HS512");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SecurityInterceptor(
            @Value("${app.security.enabled:true}") boolean enabled,
            @Value("${app.security.api-key:}") String expectedApiKey,
            @Value("${app.security.bearer-token:}") String expectedBearerToken,
            @Value("${app.security.jwt-secret:}") String jwtSecret,
            @Value("${app.security.jwt-issuer:}") String jwtIssuer,
            @Value("${app.security.jwt-clock-skew-seconds:60}") long clockSkewSeconds,
            @Value("${app.security.iam-base-url:}") String iamBaseUrl,
            @Value("${app.security.iam-service-token:}") String iamServiceToken,
            @Value("${app.security.iam-audience:scs}") String iamAudience,
            @Value("${app.security.iam-timeout-ms:3000}") long iamTimeoutMs,
            @Value("${app.security.iam-cache-ttl-millis:3000}") long iamCacheTtlMillis,
            ObjectMapper objectMapper,
            @Value("${app.security.jwt-public-key-pem:}") String jwtPublicKeyPem,
            @Value("${app.security.jwt-jwks-url:}") String jwtJwksUrl,
            @Value("${app.security.jwt-allowed-algorithms:HS256,HS384,HS512}") String jwtAllowedAlgorithms) {
        this.enabled = enabled;
        this.expectedApiKey = expectedApiKey != null ? expectedApiKey.trim() : "";
        // 保留该配置项只为显式拒绝：任何静态令牌都不再被接受。
        this.expectedBearerToken = expectedBearerToken != null ? expectedBearerToken.trim() : "";
        this.objectMapper = objectMapper;
        this.ticketValidator =
                new ScsIamTicketValidator(iamBaseUrl, iamServiceToken, iamAudience, iamTimeoutMs, objectMapper,
                        iamCacheTtlMillis);
        // 受众（aud）不在此处硬校验：跨系统受众由 finish() 统一返回 403 FORBIDDEN_SCOPE_MISMATCH，
        // 避免把"身份合法但受众不符"误报成签名失败。
        // issuer 不允许选配：只要启用了 JWT 通道（对称或非对称），就必须能校验签发方。
        this.jwtSecretConfigured = jwtSecret != null && !jwtSecret.isBlank();
        this.jwtIssuerConfigured = jwtIssuer == null ? "" : jwtIssuer.trim();
        boolean hasAsymKeySource = (jwtPublicKeyPem != null && !jwtPublicKeyPem.isBlank())
                || (jwtJwksUrl != null && !jwtJwksUrl.trim().isBlank());
        this.jwtVerifier =
                (this.jwtSecretConfigured || hasAsymKeySource)
                        ? new JwtVerifier(jwtSecret, jwtIssuer, clockSkewSeconds, objectMapper,
                                parseAllowedAlgorithms(jwtAllowedAlgorithms), jwtPublicKeyPem, jwtJwksUrl)
                        : null;
    }

    /** 算法白名单解析：逗号分隔、忽略空白；缺省回落 HS 三件套（兼容既有部署）。 */
    private static Set<String> parseAllowedAlgorithms(String configured) {
        if (configured == null || configured.isBlank()) {
            return Set.of("HS256", "HS384", "HS512");
        }
        Set<String> parsed = new HashSet<>();
        for (String alg : configured.split(",")) {
            String trimmed = alg.trim().toUpperCase(java.util.Locale.ROOT);
            if (!trimmed.isEmpty()) {
                parsed.add(trimmed);
            }
        }
        return parsed.isEmpty() ? Set.of("HS256", "HS384", "HS512") : parsed;
    }

    @PostConstruct
    public void validateConfiguration() {
        if (!enabled) {
            return;
        }
        if (expectedApiKey.isBlank()) {
            throw new IllegalStateException(
                    "Security is enabled (app.security.enabled=true) but app.security.api-key (APP_SECURITY_API_KEY) is not configured. Startup rejected.");
        }
        if (jwtSecretConfigured && jwtIssuerConfigured.isBlank()) {
            throw new IllegalStateException(
                    "app.security.jwt-secret 已配置但 app.security.jwt-issuer 为空："
                            + "拒绝在无法校验签发方的情况下启用 JWT 验签（fail-closed）。");
        }
        if (jwtVerifier != null && !jwtSecretConfigured && jwtIssuerConfigured.isBlank()) {
            throw new IllegalStateException(
                    "app.security.jwt-public-key-pem / jwt-jwks-url 已配置但 app.security.jwt-issuer 为空："
                            + "拒绝在无法校验签发方的情况下启用非对称 JWT 验签（fail-closed）。");
        }
        if (jwtVerifier == null && !ticketValidator.isUsable()) {
            throw new IllegalStateException(
                    "Security is enabled but neither app.security.jwt-secret / jwt-public-key-pem / jwt-jwks-url "
                            + "nor the IAM ticket validator "
                            + "(app.security.iam-base-url + iam-service-token + iam-audience) is configured. "
                            + "Refusing to start without an authentication path (fail-closed).");
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String rawUri = request.getRequestURI();
        if (isMalformedRequestUri(rawUri)) {
            log.warn("拦截异常或含矩阵参数/未规范化分隔符的 URI: uri={}, method={}, remoteAddr={}",
                    rawUri, request.getMethod(), request.getRemoteAddr());
            sendBadRequest(request, response, "请求路径包含非法字符、分号矩阵参数或编码路径分隔符");
            return false;
        }

        if (!enabled) {
            return true;
        }

        // 1. 放行 CORS 预检
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }

        // 2. 白名单路径放行
        String path = rawUri;
        if (isWhitelisted(path)) {
            return true;
        }

        // 2b. 本地会话（G6）：票据已一次性换成会话，后续请求不再要求携带票据。
        //     撤销检查优先于一切：即使会话还在，IAM 侧注销后也必须拒绝。
        HttpSession existing = request.getSession(false);
        if (existing != null && Boolean.TRUE.equals(existing.getAttribute("SCS_SSO_ESTABLISHED"))) {
            var binding=ScsSessionRegistry.get(existing.getId());
            if(binding==null || ScsSessionRegistry.isSessionRevoked(existing.getId())){sendUnauthorized(request,response,"业务会话绑定缺失或已撤销");return false;}
            try{
                var assertion=ticketValidator.current(binding.iamSubject(),binding.iamSid());
                var actor=localPolicy.resolve(assertion);
                ScsCentralScope.bind(request,actor.context());
                request.setAttribute("SCS_AUTHORIZATION_VERSION",assertion.get("authorizationVersion"));
                if(!localPolicy.permits(actor,request.getMethod(),path)){
                    sendForbidden(request,response,ErrorCodes.FORBIDDEN_READONLY_ROLE,"当前业务操作未获授权",Map.of());return false;
                }
                if(!Set.of("GET","HEAD","OPTIONS").contains(request.getMethod())){
                    String csrf=request.getHeader("X-SCS-CSRF"),expected=(String)existing.getAttribute("SCS_CSRF");
                    if(csrf==null||expected==null||!MessageDigest.isEqual(csrf.getBytes(StandardCharsets.UTF_8),expected.getBytes(StandardCharsets.UTF_8))){
                        sendForbidden(request,response,ErrorCodes.FORBIDDEN_READONLY_ROLE,"CSRF校验失败",Map.of());return false;
                    }
                }
                request.setAttribute("SCS_ACTOR",actor);
                // 审计兜底：请求体未指定操作人时，Service 层取此会话主体而非演示用户
                ScsRequestActor.set(actor.subject(), actor.username());
                if (path.equals("/api/v1/auth/sso/logout")) {
                    request.setAttribute(ATTR_USER_SUB, actor.subject());
                    return true;
                }
                return finish(new AuthPrincipal(actor.subject(),actor.roles(),actor.permissions(),"scs",false,actor.readOnly()),request,response,path,"native SSO");
            }catch(ScsIamTicketValidator.IamUnavailableException unavailable){
                // IAM 抖动不能当成"会话失效"：返回 503 而不是 401，前端只在 401 时清会话，
                // 否则一次 IAM 超时就会把全站用户打回登录页。
                sendServiceUnavailable(request,response,"统一身份服务暂不可用，请稍后重试");return false;
            }catch(ScsLocalPolicy.UnsupportedDataScopeException unsupported){
                // 票据合法但旧组织字段尚无对象过滤：403 并说明真实原因，
                // 不能笼统报成"票据无效"（会让排障误判为 IAM 侧问题）。
                sendForbidden(request,response,ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                        unsupported.getMessage(),Map.of());return false;
            }catch(ScsIamTicketValidator.InvalidTicketException denied){sendUnauthorized(request,response,"统一身份或业务映射不可用");return false;}
        }
        // A named source must use its independent registered key; never fall back to the old shared key.
        String machineSource=request.getHeader("X-SCS-Source-ID");
        if(machineSource!=null){
            if(machineRegistry==null)throw ScsMachineRegistry.denied();
            var machine=machineRegistry.authenticate(machineSource,request.getHeader("X-API-Key"),request.getMethod(),path);
            ScsMachineRegistry.bind(request,machine);
            request.setAttribute(ATTR_USER_SUB,"machine-"+machine.id());
            request.setAttribute(ATTR_USER_ROLES,Set.of("ROLE_SCOPED_MACHINE"));
            ScsRequestActor.set("machine-"+machine.id(),machine.id());
            return true;
        }
        // 3. 边缘节点机器凭据检查 (X-API-Key，常量时间等值比较)
        String apiKey = request.getHeader("X-API-Key");
        if (apiKey != null && !apiKey.isBlank() && !expectedApiKey.isBlank()
                && MessageDigest.isEqual(apiKey.getBytes(StandardCharsets.UTF_8), expectedApiKey.getBytes(StandardCharsets.UTF_8))) {
            boolean allowedMachineRoute = path.startsWith("/api/v1/ingest/")
                    || path.equals("/api/v1/ai-events/ingest")
                    || (HttpMethod.POST.matches(request.getMethod()) && path.equals("/api/v1/edge/reconcile/batches"));
            if (!allowedMachineRoute) {
                sendForbidden(request,response,ErrorCodes.FORBIDDEN_READONLY_ROLE,"机器凭据不用于业务操作",Map.of());return false;
            }
            request.setAttribute(ATTR_USER_SUB, "edge-node");
            request.setAttribute("SCS_LEGACY_MACHINE_INGRESS", Boolean.TRUE);
            request.setAttribute(ATTR_USER_ROLES, Set.of("ROLE_EDGE"));
            return true;
        }

        // 3b. S1（工艺管理系统）独立服务间凭据通道（仅当 app.psms-integration.enabled=true 且命中 S1 对接路由时生效）
        //     统一委托 PsmsScopeValidator 校验全向防令牌复用（DTS / GY_DTS_READ_TOKEN / IAM / SYS / 另两向 PSMS），
        //     在进入 Controller 参数解析与 @Valid 之前即 fail-closed 拦截 403。
        if (psmsIntegrationEnabled && isPsmsServiceRoute(request.getMethod(), path)) {
            String psmsAuth = request.getHeader("Authorization");
            try {
                if (psmsScopeValidator != null) {
                    psmsScopeValidator.verifyInboundServiceToken(psmsAuth);
                } else {
                    com.bproject.safety.module.psms.PsmsScopeValidator.verifyInboundServiceToken(
                            psmsAuth,
                            psmsInboundServiceToken,
                            dtsInboundServiceToken,
                            dtsReadTokenEnv,
                            iamServiceToken,
                            sysServiceToken,
                            psmsProcessReadToken,
                            psmsRevocationCallbackToken);
                }
            } catch (com.bproject.safety.common.error.ApiException ex) {
                sendForbidden(request, response, ex.code(), ex.getMessage(), Map.of("path", path));
                return false;
            }
            request.setAttribute(ATTR_USER_SUB, "svc-psms");
            request.setAttribute(ATTR_USER_ROLES, Set.of("ROLE_PSMS_SERVICE"));
            ScsRequestActor.set("svc-psms", "svc-psms");
            return true;
        }

        // 3c. S5（数字孪生系统 DTS）只读服务间凭据通道（置于 browserSsoOnly 之前，仅放行 GET/HEAD 白名单并绑定只读区域范围）
        String expectedDts = dtsInboundServiceToken == null ? "" : dtsInboundServiceToken.trim();
        if (dtsIntegrationEnabled && !expectedDts.isBlank()) {
            String dtsAuth = request.getHeader("Authorization");
            if (dtsAuth != null && dtsAuth.startsWith("Bearer ")) {
                String supplied = dtsAuth.substring(7).trim();
                if (!supplied.isBlank() && MessageDigest.isEqual(
                        supplied.getBytes(StandardCharsets.UTF_8),
                        expectedDts.getBytes(StandardCharsets.UTF_8))) {
                    if (!isDtsReadOnlyRoute(request.getMethod(), path)) {
                        log.warn("拒绝 DTS 只读服务凭据越界访问: method={}, path={}", request.getMethod(), path);
                        sendForbidden(request, response, ErrorCodes.FORBIDDEN_READONLY_ROLE,
                                "DTS 只读服务凭据仅允许访问白名单只读查询接口",
                                Map.of("method", request.getMethod(), "path", path));
                        return false;
                    }
                    List<ScopeTriple> allowedDtsScopes = resolveConfiguredDtsAllowedScopes();
                    if (allowedDtsScopes.isEmpty()) {
                        sendForbidden(request, response, ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                                "服务端未配置合法的 DTS 允许作用域白名单", Map.of());
                        return false;
                    }
                    String snakeProj = request.getParameter("project_id");
                    String camelProj = request.getParameter("projectId");
                    String snakeReg = request.getParameter("region_id");
                    String camelReg = request.getParameter("regionId");
                    if (hasConflictingParam(snakeProj, camelProj) || hasConflictingParam(snakeReg, camelReg)) {
                        sendForbidden(request, response, ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                                "DTS 请求的 project_id/projectId 或 region_id/regionId 参数冲突", Map.of());
                        return false;
                    }
                    ScopeTriple defaultTuple = allowedDtsScopes.get(0);
                    String projectId = firstNonBlankParam(snakeProj, camelProj, defaultTuple.projectId());
                    String regionId = firstNonBlankParam(snakeReg, camelReg, defaultTuple.regionId());
                    if (!isValidScopeIdentifier(projectId) || !isValidScopeIdentifier(regionId)) {
                        sendForbidden(request, response, ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                                "DTS 请求的项目或区域范围标识非法",
                                Map.of("projectId", projectId, "regionId", regionId));
                        return false;
                    }
                    ScopeTriple requestedScope = new ScopeTriple(projectId, regionId, "SCS");
                    if (!allowedDtsScopes.contains(requestedScope)) {
                        log.warn("拦截 DTS 服务凭据跨租户越权请求: requested={}/{}, allowed={}",
                                projectId, regionId, allowedDtsScopes);
                        sendForbidden(request, response, ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                                "DTS 服务凭据无权访问目标项目或区域作用域",
                                Map.of("projectId", projectId, "regionId", regionId));
                        return false;
                    }
                    var scopeFilter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(requestedScope));
                    UserContext dtsContext = new UserContext(
                            2, "svc-dts", "svc-dts", "svc-dts", "svc-dts",
                            "L4_OPERATOR", true, "SCS",
                            requestedScope.projectId(), requestedScope.regionId(), requestedScope.subsystemCode(),
                            ScopeSql.Mode.SCOPED, List.copyOf(allowedDtsScopes), List.of(requestedScope),
                            Set.of(ROLE_PLATFORM_AUDITOR_READONLY), Set.of(), Map.of(), Set.of(),
                            "svc-dts-readonly",
                            scopeFilter.my_info(), scopeFilter.my_project_zone_info(),
                            scopeFilter.my_info_template(), scopeFilter.my_project_zone_info_template(),
                            scopeFilter.scope_params());
                    ScsCentralScope.bind(request, dtsContext);
                    request.setAttribute(ATTR_USER_SUB, "svc-dts");
                    request.setAttribute(ATTR_USER_ROLES, Set.of(ROLE_PLATFORM_AUDITOR_READONLY));
                    request.setAttribute(ATTR_USER_PERMISSIONS, Set.of());
                    ScsRequestActor.set("svc-dts", "svc-dts");
                    return true;
                }
            }
        }

        if(browserSsoOnly){sendUnauthorized(request,response,"请通过统一入口建立业务会话");return false;}
        // 5. 用户 / 网关 Bearer Token 凭证检查
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            log.warn("拒绝未授权访问（缺失 Bearer Token）: path={}, method={}, remoteAddr={}", path, request.getMethod(), request.getRemoteAddr());
            sendUnauthorized(request, response, "访问受限：缺少有效凭据（请提供合法的 Authorization Bearer Token 或 X-API-Key）");
            return false;
        }

        String rawToken = authHeader.substring(7).trim();
        if (rawToken.isBlank()) {
            sendUnauthorized(request, response, "访问受限：Bearer Token 为空");
            return false;
        }

        // 静态 bearer-token 已废弃：配了就显式拒绝，避免部署方误以为仍可用。
        if (!expectedBearerToken.isBlank()
                && MessageDigest.isEqual(rawToken.getBytes(StandardCharsets.UTF_8), expectedBearerToken.getBytes(StandardCharsets.UTF_8))) {
            log.warn("拒绝静态 bearer-token 使用（G4 已移除该通道）: path={}", path);
            sendUnauthorized(request, response, "访问受限：静态口令通道已停用，请使用受签名的 JWT 或 SSO 票据");
            return false;
        }

        AuthPrincipal principal;
        try {
            principal = resolvePrincipal(rawToken);
        } catch (JwtVerifier.InvalidTokenException e) {
            log.warn("拒绝未授权访问（验签失败）: path={}, reason={}", path, e.getMessage());
            // 过期单独提示，便于前端触发重新登录；其余原因统一为签名不可信。
            String message = e.getMessage() != null && e.getMessage().contains("过期")
                    ? "访问受限：身份令牌已过期，请重新登录换发"
                    : "访问受限：凭据不匹配或签名验证失败";
            sendUnauthorized(request, response, message);
            return false;
        }
        if (principal == null) {
            log.warn("拒绝未授权访问（凭据不匹配或验签失败）: path={}, method={}, remoteAddr={}", path, request.getMethod(), request.getRemoteAddr());
            sendUnauthorized(request, response, "访问受限：凭据不匹配或签名验证失败");
            return false;
        }

        return finish(principal, request, response, path, "JWT");
    }

    /** 受众隔离 + 只读写拦截 + 主体属性下发。 */
    private boolean finish(
            AuthPrincipal principal,
            HttpServletRequest request,
            HttpServletResponse response,
            String path,
            String credentialKind) throws IOException {
        if (principal.expired()) {
            log.warn("拒绝访问（Token 已过期）: path={}, user={}", path, principal.sub());
            sendUnauthorized(request, response, "访问受限：身份令牌已过期，请重新登录换发");
            return false;
        }

        // 跨 Scope / 受众隔离检查
        if (principal.scope() != null && !principal.scope().isBlank()) {
            String target = principal.scope().trim().toLowerCase();
            if (!isScopeMatched(target)) {
                log.warn("拒绝跨 Scope 越权访问: user={}, tokenScope={}, path={}", principal.sub(), target, path);
                sendForbidden(request, response, ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                        "访问受限：Token 受众/Scope 与当前安全卡控系统不匹配（期望: safety/scs，实际: " + principal.scope() + "）",
                        Map.of("user", principal.sub(), "scope", principal.scope(), "path", path));
                return false;
            }
        }

        // 只读审计角色（PLATFORM_AUDITOR_READONLY）写操作硬否决检查
        if (principal.isReadOnly()) {
            boolean isWriteOperation = HttpMethod.POST.matches(request.getMethod())
                    || HttpMethod.PUT.matches(request.getMethod())
                    || HttpMethod.DELETE.matches(request.getMethod())
                    || HttpMethod.PATCH.matches(request.getMethod());

            if (isWriteOperation && !ScsCentralScope.readOnlyQuery(request.getMethod(), path)
                    && !ScsCentralScope.isReadOnlyAdvisoryPost(request.getMethod(), path)) {
                log.warn("硬拦截只读角色写操作: user={}, role={}, path={}, method={}",
                        principal.sub(), ROLE_PLATFORM_AUDITOR_READONLY, path, request.getMethod());
                sendForbidden(request, response, ErrorCodes.FORBIDDEN_READONLY_ROLE,
                        "当前账户处于只读审计模式（PLATFORM_AUDITOR_READONLY），系统已硬拦截任何状态变更与控制下发操作",
                        Map.of("user", principal.sub(), "role", ROLE_PLATFORM_AUDITOR_READONLY, "path", path, "method", request.getMethod()));
                return false;
            }
        }

        request.setAttribute(ATTR_USER_SUB, principal.sub());
        request.setAttribute(ATTR_USER_ROLES, principal.roles());
        request.setAttribute(ATTR_USER_PERMISSIONS, principal.permissions());
        // JWT 模式同样记录操作人（sub 即主体标识）
        ScsRequestActor.set(principal.sub(), principal.sub());
        log.debug("鉴权通过: user={}, kind={}, path={}, method={}", principal.sub(), credentialKind, path, request.getMethod());
        return true;
    }

    private boolean isScopeMatched(String targetScope) {
        if ("*".equals(targetScope) || "all".equals(targetScope)) {
            return true;
        }
        return targetScope.contains("safety") || targetScope.contains("scs");
    }

    /**
     * 仅接受验签通过的 JWT。验签失败的 token 直接返回 null（调用方 401），
     * 不再退回任何按前缀/子串匹配的静态口令。
     */
    private AuthPrincipal resolvePrincipal(String token) {
        if (jwtVerifier == null) {
            log.warn("收到 Bearer Token 但未配置 JWT 验签密钥，拒绝");
            return null;
        }
        JsonNode claims = jwtVerifier.verify(token);

        // 验签器已按 exp/nbf（含时钟偏移）拒绝，这里保留二次布尔判断作为防御性冗余。
        boolean expired = false;
        if (claims.hasNonNull("exp")) {
            long expSeconds = claims.get("exp").asLong();
            if (expSeconds > 0 && (System.currentTimeMillis() / 1000) > expSeconds) {
                expired = true;
            }
        }

        String sub = claims.path("sub").asText(claims.path("userId").asText(""));
        if (sub.isBlank()) {
            log.warn("JWT 缺少 sub，拒绝");
            return null;
        }

        Set<String> roles = new HashSet<>();
        extractStringCollection(claims.get("roles"), roles);
        extractStringCollection(claims.get("role"), roles);
        extractStringCollection(claims.get("authorities"), roles);

        Set<String> permissions = new HashSet<>();
        extractStringCollection(claims.get("permissions"), permissions);

        String scope = claims.path("aud").isArray()
                ? (claims.path("aud").size() > 0 ? claims.path("aud").get(0).asText("") : "")
                : claims.path("aud").asText(claims.path("scope").asText(""));
        if (scope.isBlank()) {
            // 没有受众就无法做跨系统隔离，按凭据不完整处理。
            log.warn("JWT 缺少 aud/scope，拒绝: sub={}", sub);
            return null;
        }

        return new AuthPrincipal(sub, roles, permissions, scope, expired, isReadOnlyRolePresent(roles));
    }

    private boolean isReadOnlyRolePresent(Set<String> roles) {
        return roles.stream().anyMatch(r ->
                r.equalsIgnoreCase(ROLE_PLATFORM_AUDITOR_READONLY)
                        || r.equalsIgnoreCase("ROLE_READONLY")
                        || r.equalsIgnoreCase("READONLY")
                        || r.equalsIgnoreCase("PLATFORM_AUDITOR"));
    }

    private void extractStringCollection(JsonNode field, Set<String> target) {
        if (field == null || field.isNull() || field.isMissingNode()) {
            return;
        }
        if (field.isArray()) {
            for (JsonNode item : field) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    target.add(item.asText().trim());
                }
            }
        } else if (field.isTextual()) {
            for (String s : field.asText().split(",")) {
                if (!s.trim().isEmpty()) {
                    target.add(s.trim());
                }
            }
        }
    }

    private static final Set<String> DTS_READONLY_PATHS = Set.of(
            "/api/v1/safety/dts/alerts",
            "/api/v1/safety/dts/overlay",
            "/api/v1/fences",
            "/api/v1/ai-events",
            "/api/v1/cameras",
            "/api/v1/alerts",
            "/api/v1/collision/devices",
            "/api/v1/collision/pair",
            "/api/v1/video/segments",
            "/api/v1/video/cameras",
            "/api/v1/video/live-url",
            "/api/v1/video/recordings",
            "/api/v1/video/playback-url"
    );

    private boolean isDtsReadOnlyRoute(String method, String path) {
        if (path == null || !("GET".equals(method) || "HEAD".equals(method))) {
            return false;
        }
        String normalized = path.length() > 1 && path.endsWith("/")
                ? path.substring(0, path.length() - 1)
                : path;
        return DTS_READONLY_PATHS.contains(normalized);
    }

    private static boolean hasConflictingParam(String first, String second) {
        return first != null && !first.isBlank()
                && second != null && !second.isBlank()
                && !first.trim().equals(second.trim());
    }

    private static String firstNonBlankParam(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return fallback == null ? "" : fallback.trim();
    }

    private List<ScopeTriple> resolveConfiguredDtsAllowedScopes() {
        String defProj = (dtsDefaultProjectId == null || dtsDefaultProjectId.isBlank())
                ? "PROJECT_B" : dtsDefaultProjectId.trim();
        String defReg = (dtsDefaultRegionId == null || dtsDefaultRegionId.isBlank())
                ? "SHEN_TIE" : dtsDefaultRegionId.trim();
        java.util.LinkedHashSet<ScopeTriple> scopes = new java.util.LinkedHashSet<>();
        if (dtsInboundAllowedScopes != null && !dtsInboundAllowedScopes.isBlank()) {
            for (String token : dtsInboundAllowedScopes.split("[,;]")) {
                String entry = token.trim();
                if (entry.isEmpty()) {
                    continue;
                }
                String[] parts = entry.split("[:/]");
                if (parts.length < 2 || parts.length > 3) {
                    continue;
                }
                String p = parts[0].trim();
                String r = parts[1].trim();
                String s = parts.length == 3 ? parts[2].trim() : "SCS";
                if (isValidScopeIdentifier(p) && isValidScopeIdentifier(r) && "SCS".equals(s)) {
                    scopes.add(new ScopeTriple(p, r, "SCS"));
                }
            }
        } else if (isValidScopeIdentifier(defProj) && isValidScopeIdentifier(defReg)) {
            scopes.add(new ScopeTriple(defProj, defReg, "SCS"));
        }
        return List.copyOf(scopes);
    }

    static boolean isMalformedRequestUri(String uri) {
        if (uri == null || uri.isEmpty() || uri.charAt(0) != '/') {
            return true;
        }
        if (uri.indexOf(';') >= 0 || uri.indexOf('\\') >= 0 || uri.contains("//")
                || uri.contains("/../") || uri.contains("/./")
                || uri.endsWith("/..") || uri.endsWith("/.")) {
            return true;
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return true;
            }
        }
        String lower = uri.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("%2f")
                || lower.contains("%5c")
                || lower.contains("%3b")
                || lower.contains("%2e")
                || lower.contains("%00")
                || lower.contains("%252f")
                || lower.contains("%255c")
                || lower.contains("%253b");
    }

    private void sendBadRequest(HttpServletRequest request, HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        if (traceId == null || traceId.isBlank()) {
            traceId = request.getHeader(TraceIdFilter.HEADER);
        }
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        response.setHeader("X-Trace-Id", traceId);
        response.getWriter().write(objectMapper.writeValueAsString(
                ApiError.of(ErrorCodes.BAD_REQUEST, message, traceId, null)));
    }

    private static boolean isValidScopeIdentifier(String value) {
        return value != null
                && value.matches("[A-Za-z0-9_-]{1,64}")
                && !"LEGACY".equalsIgnoreCase(value)
                && !"UNASSIGNED".equalsIgnoreCase(value);
    }

    private boolean isPsmsServiceRoute(String method, String path) {
        if (path == null || !path.startsWith("/api/v1/psms/")) {
            return false;
        }
        String p = path.substring("/api/v1/psms/".length());
        if ("POST".equals(method)) {
            return p.equals("permits/requests")
                    || p.equals("permits/late-status-check")
                    || p.equals("zone-signals")
                    || p.matches("permits/[^/]+/reviews");
        }
        if ("GET".equals(method)) {
            return p.matches("permits/[^/]+(?:/reviews)?")
                    || p.matches("inspections(?:/[^/]+)?");
        }
        return false;
    }

    private boolean isWhitelisted(String path) {
        return path.startsWith("/actuator")
                || path.startsWith("/health")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/swagger-ui")
                || Set.of("/api/v1/auth/sso/exchange","/api/v1/auth/sso/revoke","/api/v1/auth/sso/health").contains(path)
                || path.startsWith("/api/v1/health")
                || path.equals("/error");
    }

    private void sendUnauthorized(HttpServletRequest request, HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");

        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        if (traceId == null || traceId.isBlank()) {
            traceId = request.getHeader(TraceIdFilter.HEADER);
        }
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        response.setHeader("X-Trace-Id", traceId);

        ApiError error = ApiError.of(
                ErrorCodes.UNAUTHORIZED,
                message,
                traceId,
                null
        );

        response.getWriter().write(objectMapper.writeValueAsString(error));
    }

    /**
     * 请求结束必须清理审计主体：Tomcat 线程池会复用线程，残留的 ThreadLocal
     * 会让下一个请求把操作记到上一个用户名下。
     */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        ScsRequestActor.clear();
    }

    /**
     * IAM 暂时不可用：503 而非 401。前端约定"仅 401 清会话"，用 401 会把瞬时故障
     * 变成全站登出；503 让前端保留会话并在下一次轮询时重试。
     */
    private void sendServiceUnavailable(HttpServletRequest request, HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        if (traceId == null || traceId.isBlank()) {
            traceId = request.getHeader(TraceIdFilter.HEADER);
        }
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        response.setHeader("X-Trace-Id", traceId);
        response.getWriter().write(objectMapper.writeValueAsString(
                ApiError.of(ErrorCodes.SERVICE_UNAVAILABLE, message, traceId, null)));
    }

    private void sendForbidden(HttpServletRequest request, HttpServletResponse response, String errorCode, String message, Map<String, Object> details) throws IOException {
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");

        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        if (traceId == null || traceId.isBlank()) {
            traceId = request.getHeader(TraceIdFilter.HEADER);
        }
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        response.setHeader("X-Trace-Id", traceId);

        ApiError error = ApiError.of(
                errorCode != null ? errorCode : ErrorCodes.FORBIDDEN,
                message,
                traceId,
                details
        );

        response.getWriter().write(objectMapper.writeValueAsString(error));
    }

    public record AuthPrincipal(
            String sub,
            Set<String> roles,
            Set<String> permissions,
            String scope,
            boolean expired,
            boolean isReadOnly) {
    }
}
