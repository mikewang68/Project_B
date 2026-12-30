package com.bproject.safety.module.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsLocalPolicy;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.config.SecurityInterceptor;
import com.bproject.safety.controller.AuthController;
import com.bproject.safety.controller.MetaController;
import com.bproject.safety.support.demo.DemoUserProperties;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

@DisplayName("V2.2 动态新增 PROJECT_C 跨子系统适配与零串读隔离测试")
class ProjectCOnboardingV22Test {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @AfterEach
    void cleanupRequestContext() {
        RequestContextHolder.resetRequestAttributes();
        // 直接调用拦截器不会走 afterCompletion，登录人要自己清，否则会带到同一进程的下一个测试
        ScsRequestActor.clear();
    }

    private UserContext scopedContext(String projectId, String regionId, String adminLevel, Map<String, Set<String>> menus) {
        ScopeTriple triple = new ScopeTriple(projectId, regionId, "SCS");
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(triple));
        return new UserContext(
                2, "user-" + projectId, "op_" + projectId, "U-" + projectId, "操作员-" + projectId,
                adminLevel, false, "SCS", projectId, regionId, "SCS",
                ScopeSql.Mode.SCOPED, List.of(triple), List.of(triple),
                Set.of("OPERATOR"), menus.keySet(), menus, Set.of(), "v22-1",
                filter.my_info(), filter.my_project_zone_info(),
                filter.my_info_template(), filter.my_project_zone_info_template(), filter.scope_params());
    }

    private UserContext globalContext() {
        ScopeTriple b = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        ScopeTriple c = new ScopeTriple("PROJECT_C", "SITE_C1", "SCS");
        var filter = ScopeSql.build(ScopeSql.Mode.GLOBAL, List.of(b, c));
        return new UserContext(
                2, "super-1", "superadmin", "U-SUPER", "超级管理员",
                "L1_SUPER", false, "SCS", null, null, "SCS",
                ScopeSql.Mode.GLOBAL, List.of(b, c), List.of(b, c),
                Set.of("ADMIN"), Set.of("SCS:overview", "SCS:alarms"),
                Map.of("SCS:overview", Set.of("VIEW"), "SCS:alarms", Set.of("VIEW", "EDIT")),
                Set.of("VIEW_MANAGEMENT"), "v22-1",
                filter.my_info(), filter.my_project_zone_info(),
                filter.my_info_template(), filter.my_project_zone_info_template(), filter.scope_params());
    }

    @Test
    @DisplayName("PROJECT_C 上下文全 13 张业务根表 SQL 过滤严格隔离 PROJECT_B，零串读")
    void projectCScopeIsolatesAllRootTablesAndExposesAuthMeContext() {
        UserContext ctxC = scopedContext("PROJECT_C", "SITE_C1", "L4_OPERATOR",
                Map.of("SCS:alarms", Set.of("VIEW"), "SCS:fences", Set.of("VIEW")));
        UserContext validated = ScsCentralScope.validate(ctxC, ctxC.userId(), mapper);
        assertThat(validated.projectId()).isEqualTo("PROJECT_C");
        assertThat(validated.regionId()).isEqualTo("SITE_C1");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        ScsCentralScope.bind(req, validated);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        // 全部 13 张根表均生成严格限定 PROJECT_C / SITE_C1 的 SQL 谓词，绝不命中 PROJECT_B / SHEN_TIE
        for (ScsCentralScope.Root root : ScsCentralScope.Root.values()) {
            String tableAlias = switch (root) {
                case RULE -> "safety_rule";
                case FENCE -> "safety_fence";
                case ALERT -> "safety_alert";
                case PERSONNEL -> "safety_personnel";
                case COLLISION -> "collision_device";
                case AI_EVENT -> "ai_event";
                case AI_MODEL -> "ai_model";
                case EDGE_NODE -> "edge_node";
                case EDGE_EVENT -> "edge_pending_event";
                case OPS_LOG -> "ops_event_log";
                case CAMERA -> "device_camera";
                case AREA -> "safety_area";
                case RUNTIME -> "scope_runtime_ownership";
            };
            String predicate = ScsCentralScope.predicate(root, tableAlias);
            assertThat(predicate).contains("o.project_id = 'PROJECT_C'");
            assertThat(predicate).contains("o.region_id = 'SITE_C1'");
            assertThat(predicate).doesNotContain("PROJECT_B");
            assertThat(predicate).doesNotContain("SHEN_TIE");
        }

        // 元数据与动态目录接口对仅持 SCS:alarms VIEW 的 PROJECT_C 操作员放行
        assertThat(ScsCentralScope.permits(validated, "GET", "/api/v1/meta/effective-config")).isTrue();
        assertThat(ScsCentralScope.permits(validated, "GET", "/api/v1/meta/projects")).isTrue();
        assertThat(ScsCentralScope.permits(validated, "GET", "/api/v1/meta/projects/PROJECT_C/regions")).isTrue();

        var localPolicy = new ScsLocalPolicy(mapper, "");
        var actorC = new ScsLocalPolicy.Actor(validated.userId(), validated.username(), Set.of("OPERATOR"),
                Set.of("safety:module:alert:view"), false, false, validated);
        assertThat(localPolicy.permits(actorC, "GET", "/api/v1/meta/effective-config")).isTrue();
        assertThat(localPolicy.permits(actorC, "GET", "/api/v1/meta/projects")).isTrue();

        // /api/v1/auth/me 透出 activeProjectId / activeRegionId / scopeMode / allowedScopes
        req.setAttribute(SecurityInterceptor.ATTR_USER_SUB, validated.userId());
        req.setAttribute("SCS_ACTOR", actorC);
        req.setAttribute("SCS_AUTHORIZATION_VERSION", "v22-1");
        AuthController authController = new AuthController(new DemoUserProperties("U", "N", "R", "T", "D", true));
        AuthController.CurrentUser me = authController.me(req);
        assertThat(me.activeProjectId()).isEqualTo("PROJECT_C");
        assertThat(me.activeRegionId()).isEqualTo("SITE_C1");
        assertThat(me.scopeMode()).isEqualTo("SCOPED");
        assertThat(me.allowedScopes()).containsExactly(new AuthController.ScopeSummary("PROJECT_C", "SITE_C1", "SCS"));
    }

    @Test
    @DisplayName("SYS 分层生效配置按项目隔离缓存，防前端篡改 projectId，不可达时优雅回退本地默认值")
    void sysEffectiveConfigResolvesProjectCOverrideAndPreventsSpoofing() throws Exception {
        AtomicInteger sysCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sys/configs/business-params", exchange -> {
            sysCalls.incrementAndGet();
            String query = exchange.getRequestURI().getQuery();
            String body;
            if (query != null && query.contains("projectId=PROJECT_C")) {
                body = """
                        {"code":0,"data":{"projectId":"PROJECT_C","regionId":"SITE_C1","subsystemCode":"SCS","count":2,
                        "values":{"site.title":"C项目智慧货场安全联锁","monitor.request.slowThresholdMs":"1200"}}}
                        """;
            } else {
                body = """
                        {"code":0,"data":{"projectId":"PROJECT_B","regionId":"SHEN_TIE","subsystemCode":"SCS","count":1,
                        "values":{"site.title":"B项目安全联锁"}}}
                        """;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SysEffectiveConfigClient sysClient = new SysEffectiveConfigClient(base, "svc-tok", "SCS", 2000, 30, mapper);
            MetaController metaController = new MetaController(new DemoMasterData(), sysClient, null);

            // 绑定 PROJECT_C 用户：即便前端恶意传入 ?projectId=PROJECT_B&regionId=SHEN_TIE，仍严格按 PROJECT_C 查询
            UserContext ctxC = scopedContext("PROJECT_C", "SITE_C1", "L4_OPERATOR", Map.of("SCS:overview", Set.of("VIEW")));
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/meta/effective-config");
            req.addHeader("Authorization", "Bearer unit-jwt-token");
            ScsCentralScope.bind(req, ctxC);
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

            var snap1 = metaController.effectiveConfig("PROJECT_B", "SHEN_TIE", req);
            assertThat(snap1.source()).isEqualTo("SYS");
            assertThat(snap1.projectId()).isEqualTo("PROJECT_C");
            assertThat(snap1.regionId()).isEqualTo("SITE_C1");
            assertThat(snap1.values()).containsEntry("site.title", "C项目智慧货场安全联锁");
            assertThat(snap1.values()).containsEntry("monitor.request.slowThresholdMs", "1200");
            assertThat(snap1.values()).containsEntry("monitor.heartbeat.intervalMs", "5000");
            assertThat(sysClient.cachedSlowRequestThresholdMs("PROJECT_C", "SITE_C1")).isEqualTo(1200L);

            // TTL 内命中缓存，不重复外呼
            var snap2 = metaController.effectiveConfig("PROJECT_B", "SHEN_TIE", req);
            assertThat(snap2.values()).containsEntry("site.title", "C项目智慧货场安全联锁");
            assertThat(sysCalls.get()).isEqualTo(1);

            // 未配置 SYS 地址时回退本地默认值
            SysEffectiveConfigClient unconfigured = new SysEffectiveConfigClient("", "", "SCS", 2000, 30, mapper);
            var fallback = unconfigured.resolve("PROJECT_C", "SITE_C1", null);
            assertThat(fallback.source()).isEqualTo("LOCAL_DEFAULT");
            assertThat(fallback.values()).containsEntry("monitor.request.slowThresholdMs", "3000");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("IAM 动态项目目录按 UserContext 严格裁剪，PROJECT_C 不可见 PROJECT_B 且查其区域返回 403")
    void iamDirectoryEnforcesProjectCIsolationAndGracefulContextFallback() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/iam/directory/projects", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/PROJECT_C/regions")) {
                body = """
                        {"code":0,"data":[{"projectId":"PROJECT_C","regionId":"SITE_C1","regionName":"C站场一区","regionType":"YARD","status":"ACTIVE"},
                        {"projectId":"PROJECT_C","regionId":"SITE_C2","regionName":"C站场二区","regionType":"YARD","status":"ACTIVE"}]}
                        """;
            } else {
                body = """
                        {"code":0,"data":[
                          {"projectId":"PROJECT_B","projectName":"B项目","companyName":"铁运B","status":"ACTIVE",
                           "regions":[{"regionId":"SHEN_TIE","regionName":"中沙坝","regionType":"YARD","status":"ACTIVE"}]},
                          {"projectId":"PROJECT_C","projectName":"C项目","companyName":"铁运C","status":"ACTIVE",
                           "regions":[{"regionId":"SITE_C1","regionName":"C站场一区","regionType":"YARD","status":"ACTIVE"},
                                      {"regionId":"SITE_C2","regionName":"C站场二区","regionType":"YARD","status":"ACTIVE"}]}
                        ]}
                        """;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            IamDirectoryClient dirClient = new IamDirectoryClient(base, "svc-tok", 2000, mapper);

            // L4 操作员仅授权 PROJECT_C / SITE_C1：看不到 PROJECT_B，也看不到 SITE_C2
            UserContext ctxC = scopedContext("PROJECT_C", "SITE_C1", "L4_OPERATOR", Map.of("SCS:overview", Set.of("VIEW")));
            var resC = dirClient.listProjects(ctxC, null);
            assertThat(resC.source()).isEqualTo("IAM");
            assertThat(resC.activeProjectId()).isEqualTo("PROJECT_C");
            assertThat(resC.projects()).hasSize(1);
            assertThat(resC.projects().get(0).projectId()).isEqualTo("PROJECT_C");
            assertThat(resC.projects().get(0).regions()).extracting(IamDirectoryClient.RegionItem::regionId)
                    .containsExactly("SITE_C1");

            // 越权查 PROJECT_B 区域直接 403
            assertThatThrownBy(() -> dirClient.listRegions("PROJECT_B", ctxC, null))
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);

            // 全局 L1 管理员可见 PROJECT_B 和 PROJECT_C
            var resGlobal = dirClient.listProjects(globalContext(), null);
            assertThat(resGlobal.projects()).extracting(IamDirectoryClient.ProjectItem::projectId)
                    .containsExactly("PROJECT_B", "PROJECT_C");

            // 未配置 IAM 地址时，降级仅返回 UserContext 中的 PROJECT_C，绝不硬编码 PROJECT_B
            IamDirectoryClient unconfigured = new IamDirectoryClient("", "", 2000, mapper);
            var fallback = unconfigured.listProjects(ctxC, null);
            assertThat(fallback.source()).isEqualTo("CONTEXT_FALLBACK");
            assertThat(fallback.projects()).extracting(IamDirectoryClient.ProjectItem::projectId)
                    .containsExactly("PROJECT_C");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("SecurityInterceptor 不再硬编码放行 aud=project_b，仅认 scs / safety / * / all")
    void securityInterceptorRejectsLegacyProjectBAudience() throws Exception {
        String secret = "scs-unit-test-hs256-secret-0123456789abcdef";
        SecurityInterceptor interceptor = new SecurityInterceptor(
                true, "offline-unit-key", "", secret, "iam", 60, "", "", "scs", 3000, mapper);
        long exp = System.currentTimeMillis() / 1000 + 3600;
        String legacyAudJwt = signHs256("{\"sub\":\"u1\",\"iss\":\"iam\",\"roles\":[\"OPERATOR\"],\"aud\":\"project_b\",\"exp\":" + exp + "}", secret);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/alerts");
        req.addHeader("Authorization", "Bearer " + legacyAudJwt);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(req, resp, new Object())).isFalse();
        assertThat(resp.getStatus()).isEqualTo(403);
        assertThat(resp.getContentAsString()).contains("FORBIDDEN_SCOPE_MISMATCH");

        String scsAudJwt = signHs256("{\"sub\":\"u1\",\"iss\":\"iam\",\"roles\":[\"OPERATOR\"],\"aud\":\"scs\",\"exp\":" + exp + "}", secret);
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/api/v1/alerts");
        okReq.addHeader("Authorization", "Bearer " + scsAudJwt);
        assertThat(interceptor.preHandle(okReq, new MockHttpServletResponse(), new Object())).isTrue();
    }

    private static String signHs256(String payloadJson, String secret) throws Exception {
        String h = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String s = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((h + "." + p).getBytes(StandardCharsets.UTF_8)));
        return h + "." + p + "." + s;
    }
}
