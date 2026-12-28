package com.bproject.safety.module.psms;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertPhoto;
import com.bproject.safety.module.alert.model.DecisionSources;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.personnel.service.PersonnelPositionService;
import com.bproject.safety.module.zone.service.ZoneStateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 03-SCS-安全联锁 ↔ 工艺管理系统（S1/PSMS）隔离契约与故障注入测试。
 *
 * <p>覆盖任务书全部本侧验收场景：
 * <ul>
 *   <li>只读客户端（API_SCS_EX_ACTIVE_WO / API_SCS_EX_WO_TIMELINE）：正常同步、400/403 边界、
 *       版本/台账乱序防回退、空数组与断连不推断安全、未匹配设备/工位标待核对、归档退出在制后仍可查时间轴、事件复盘注入。</li>
 *   <li>区域隔离与服务凭据鉴权：缺凭据/错凭据 403、跨项目/跨区域/未授权区域 403、错工位拒绝。</li>
 *   <li>许可与清场边界：区域无人但无权威传感来源返回不可判定（INDETERMINATE -> 拒绝）、传感过期返回不可判定、
 *       有效签发与幂等重放/异体冲突 409、许可过期后回查不可映射为有效。</li>
 *   <li>撤销主动回传与重放：持久化撤销、S1 落账回显确认、重复撤销幂等保原记录、迟到旧有效消息被抑制、
 *       断连/未回显时保留未确认事件按原号有界补投并超时升级告警。</li>
 *   <li>工艺围栏信号隔离（API_SCS_EX_ZONE_STATE）：与物理传感隔离、不联动真实控制回路、乱序 version 抑制。</li>
 *   <li>原单复查与重申：仅整改照片不得自动恢复、现场核实闭环后原撤销记录不变、须重新申请新许可。</li>
 *   <li>GYE052 安全巡检来源核对：按事件号返回责任归口与铁路边界。</li>
 * </ul>
 */
@SpringBootTest(properties = {
        "app.psms-integration.enabled=true",
        "app.psms-integration.allow-loopback-http=true",
        "app.psms-integration.permit-ttl-seconds=120",
        "app.psms-integration.revocation-max-attempts=3",
        "app.psms-integration.revocation-retry-interval-ms=60000",
        "app.psms-integration.revocation-ack-deadline-ms=300000",
        "app.psms-integration.sensor-max-age-ms=30000",
        "app.dts-integration.inbound-service-token=test-dts-token-distinct-999"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("SCS ↔ S1(PSMS) 隔离联调契约与故障注入测试")
class PsmsIntegrationContractTest {

    private static final String READ_TOKEN = "test-scs-read-token-001";
    private static final String INBOUND_TOKEN = "test-psms-inbound-token-001";
    private static final String CALLBACK_TOKEN = "test-scs-callback-token-001";
    private static final String DTS_TOKEN = "test-dts-token-distinct-999";

    private static HttpServer mockS1Server;
    private static final AtomicReference<String> activeOrdersBody = new AtomicReference<>("{\"revision\":1,\"data\":[]}");
    private static final AtomicInteger activeOrdersStatus = new AtomicInteger(200);
    private static final AtomicReference<String> timelineBody = new AtomicReference<>("{\"revision\":1,\"data\":[]}");
    private static final AtomicInteger timelineStatus = new AtomicInteger(200);
    private static final AtomicInteger revocationCallbackStatus = new AtomicInteger(200);
    private static final AtomicReference<String> revocationCallbackMode = new AtomicReference<>("ECHO_OK");
    private static final CopyOnWriteArrayList<String> receivedRevocationPayloads = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<String> blockedActionTasksInMockS1 = new CopyOnWriteArrayList<>();
    private static final AtomicReference<String> lastReadAuthHeader = new AtomicReference<>();

    private static final MutableClock TEST_CLOCK = new MutableClock(Instant.parse("2026-12-22T00:35:00Z"));

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        Clock testClock() {
            return TEST_CLOCK;
        }
    }

    static final class MutableClock extends Clock {
        private volatile Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void set(Instant next) {
            this.current = next;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("Asia/Shanghai");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(current, zone);
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @BeforeAll
    static void startMockS1() throws IOException {
        mockS1Server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS1Server.createContext("/api/v1/process/active-orders", exchange -> {
            lastReadAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (!("Bearer " + READ_TOKEN).equals(lastReadAuthHeader.get())) {
                reply(exchange, 403, "{\"error\":\"forbidden\"}");
                return;
            }
            reply(exchange, activeOrdersStatus.get(), activeOrdersBody.get());
        });
        mockS1Server.createContext("/api/v1/process/timeline", exchange -> {
            lastReadAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (!("Bearer " + READ_TOKEN).equals(lastReadAuthHeader.get())) {
                reply(exchange, 403, "{\"error\":\"forbidden\"}");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            if (query == null || !query.contains("taskId=") || query.endsWith("taskId=")) {
                reply(exchange, 400, "{\"error\":\"missing taskId\"}");
                return;
            }
            reply(exchange, timelineStatus.get(), timelineBody.get());
        });
        mockS1Server.createContext("/api/integrations/scs/permit-revocations", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedRevocationPayloads.add(body);
            int statusCode = revocationCallbackStatus.get();
            if (statusCode != 200) {
                reply(exchange, statusCode, "{\"error\":\"s1 temporary unavailable\"}");
                return;
            }
            String mode = revocationCallbackMode.get();
            if ("MISSING_ECHO".equals(mode)) {
                reply(exchange, 200, "{\"ok\":true}");
                return;
            }
            ObjectMapper om = new ObjectMapper();
            JsonNode node = om.readTree(body);
            String taskId = node.path("taskId").asText();
            String eventId = node.path("eventId").asText();
            String permitId = node.path("permitId").asText();
            String idemHeader = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            if (!eventId.equals(idemHeader)) {
                reply(exchange, 400, "{\"error\":\"Idempotency-Key must equal eventId\"}");
                return;
            }
            if ("MISSING_BLOCKED".equals(mode)) {
                reply(exchange, 200, "{\"ok\":true,\"eventId\":\"" + eventId + "\",\"permitId\":\"" + permitId + "\",\"subsequentActionBlocked\":false}");
                return;
            }
            if ("OK_FALSE".equals(mode)) {
                reply(exchange, 200, "{\"ok\":false,\"eventId\":\"" + eventId + "\",\"permitId\":\"" + permitId + "\",\"subsequentActionBlocked\":true}");
                return;
            }
            blockedActionTasksInMockS1.add(taskId + ":" + permitId);
            reply(exchange, 200, "{\"ok\":true,\"eventId\":\"" + eventId + "\",\"permitId\":\"" + permitId + "\",\"subsequentActionBlocked\":true}");
        });
        mockS1Server.start();
    }

    @AfterAll
    static void stopMockS1() {
        if (mockS1Server != null) {
            mockS1Server.stop(0);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        int port = mockS1Server.getAddress().getPort();
        registry.add("app.psms-integration.process-base-url", () -> "http://127.0.0.1:" + port);
        registry.add("app.psms-integration.process-read-token", () -> READ_TOKEN);
        registry.add("app.psms-integration.inbound-service-token", () -> INBOUND_TOKEN);
        registry.add("app.psms-integration.revocation-callback-url",
                () -> "http://127.0.0.1:" + port + "/api/integrations/scs/permit-revocations");
        registry.add("app.psms-integration.revocation-callback-token", () -> CALLBACK_TOKEN);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private PsmsIntegrationProperties properties;
    @Autowired
    private PsmsActiveOrderService activeOrderService;
    @Autowired
    private PsmsPermitLedgerService permitLedgerService;
    @Autowired
    private PsmsZoneSignalService zoneSignalService;
    @Autowired
    private PsmsRevocationOutboxService revocationOutboxService;
    @Autowired
    private ZoneStateService zoneStateService;
    @Autowired
    private PersonnelRepository personnelRepository;
    @Autowired
    private PersonnelPositionService personnelPositionService;
    @Autowired
    private AlertService alertService;
    @Autowired
    private AlertRepository alertRepository;

    @BeforeEach
    void resetState() {
        TEST_CLOCK.set(Instant.parse("2026-12-22T00:35:00Z"));
        int port = mockS1Server.getAddress().getPort();
        properties.setAllowLoopbackHttp(true);
        properties.setProcessBaseUrl("http://127.0.0.1:" + port);
        properties.setProcessReadToken(READ_TOKEN);
        properties.setInboundServiceToken(INBOUND_TOKEN);
        properties.setRevocationCallbackUrl("http://127.0.0.1:" + port + "/api/integrations/scs/permit-revocations");
        properties.setRevocationCallbackToken(CALLBACK_TOKEN);

        activeOrdersStatus.set(200);
        timelineStatus.set(200);
        revocationCallbackStatus.set(200);
        revocationCallbackMode.set("ECHO_OK");
        receivedRevocationPayloads.clear();
        blockedActionTasksInMockS1.clear();
        lastReadAuthHeader.set(null);

        activeOrderService.resetForTest();
        permitLedgerService.resetForTest();
        zoneSignalService.resetForTest();
        revocationOutboxService.resetForTest();

        // 将全部在册测试人员移至公共安全走廊（坐标 80, 65），避免演示种子默认占位干扰隔离清场测试
        for (DemoPersonnel p : personnelRepository.findAll()) {
            personnelPositionService.apply(p.id, 80.0, 65.0, 90, 0.2);
        }
        // 将区域传感置回在线但未知态（默认不可判定）
        zoneStateService.apply("LOADING-A", null, null, null, "待核验", true, true, true);
    }

    @Test
    @DisplayName("第一步只读接口：看板同步、版本防回退、待核对标注、归档后仍查时间轴、400/403 与断连边界、复盘注入")
    void readClientActiveOrdersOrderingArchiveDisconnectAndReviewPack() throws Exception {
        // 1. 首次同步：1 笔可唯一匹配 + 1 笔设备/工位无法唯一匹配（必须标为待核对）
        activeOrdersBody.set("""
                {
                  "revision": 45,
                  "data": [
                    {"taskId":"TL-GY000101","version":7,"cargo":"钢筋","spec":"Φ20","stage":"工序组织","step":2,"node":"区域清场","device":"CRANE-01","workPosition":"P01","storage":"H1","blocked":false,"updatedAt":"2026-12-22T08:35:00+08:00"},
                    {"taskId":"TL-GY000102","version":2,"cargo":"散料","spec":"42.5","stage":"工序组织","step":1,"node":"待核验","device":"UNKNOWN-DEV-99","workPosition":"P99","storage":"H9","blocked":false,"updatedAt":"2026-12-22T08:35:10+08:00"}
                  ]
                }
                """);
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connectionStatus", is("CONNECTED")))
                .andExpect(jsonPath("$.ledgerRevision", is(45)))
                .andExpect(jsonPath("$.safetyInferredFromEmptyOrDisconnect", is(false)))
                .andExpect(jsonPath("$.activeOrders.length()", is(2)))
                .andExpect(jsonPath("$.activeOrders[0].taskId", is("TL-GY000101")))
                .andExpect(jsonPath("$.activeOrders[0].version", is(7)))
                .andExpect(jsonPath("$.activeOrders[0].matchStatus", is("MATCHED")))
                .andExpect(jsonPath("$.activeOrders[0].matchedAreaCode", is("AREA-RAIL-STEEL")))
                .andExpect(jsonPath("$.activeOrders[0].safetyClearanceInferred", is(false)))
                .andExpect(jsonPath("$.activeOrders[1].taskId", is("TL-GY000102")))
                .andExpect(jsonPath("$.activeOrders[1].matchStatus", is("PENDING_VERIFICATION")))
                .andExpect(jsonPath("$.activeOrders[1].matchLabel", is("待核对")));

        assertEquals("Bearer " + READ_TOKEN, lastReadAuthHeader.get());

        // 2. 时序乱序保护：更高 revision 中出现旧行 version=5，不得覆盖已同步的 version=7
        activeOrdersBody.set("""
                {
                  "revision": 46,
                  "data": [
                    {"taskId":"TL-GY000101","version":5,"cargo":"钢筋","spec":"Φ20","stage":"旧工序","step":1,"node":"旧节点","device":"CRANE-01","workPosition":"P01","storage":"H1","blocked":false,"updatedAt":"2026-12-22T08:30:00+08:00"}
                  ]
                }
                """);
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.staleVersionIgnoredCount", is(1)))
                .andExpect(jsonPath("$.activeOrders[0].taskId", is("TL-GY000101")))
                .andExpect(jsonPath("$.activeOrders[0].version", is(7)))
                .andExpect(jsonPath("$.activeOrders[0].node", is("区域清场")));

        // 3. 工单归档退出在制列表（返回空数组）：不得推断区域安全，且仍可按原 taskId 查时间轴
        activeOrdersBody.set("{\"revision\":47,\"data\":[]}");
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeOrders.length()", is(0)))
                .andExpect(jsonPath("$.archivedTaskIds", hasItem("TL-GY000101")))
                .andExpect(jsonPath("$.safetyInferredFromEmptyOrDisconnect", is(false)));

        timelineBody.set("""
                {
                  "revision": 47,
                  "data": [
                    {"taskId":"TL-GY000101","version":7,"stage":"工序组织","action":"卸车","node":"区域清场","commandId":"CMD-101","occurredAt":"2026-12-22T08:35:00+08:00","receivedAt":"2026-12-22T08:35:01+08:00","location":"P01","exceptionId":null},
                    {"taskId":"TL-GY000101","version":8,"stage":"作业执行","action":"停机确认","node":"撤销阻断","commandId":"CMD-102","occurredAt":"2026-12-22T08:37:00+08:00","receivedAt":"2026-12-22T08:37:01+08:00","location":"P01","exceptionId":"EX-2026-01"}
                  ]
                }
                """);
        mvc.perform(get("/api/v1/psms/work-orders/TL-GY000101/timeline"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId", is("TL-GY000101")))
                .andExpect(jsonPath("$.archivedFromActiveList", is(true)))
                .andExpect(jsonPath("$.events.length()", is(2)))
                .andExpect(jsonPath("$.events[0].commandId", is("CMD-101")))
                .andExpect(jsonPath("$.events[1].exceptionId", is("EX-2026-01")));

        // 4. 事件复盘自动嵌入工艺时间轴（AlertReviewController -> PsmsReviewContextSource）
        DemoAlert alert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "安全联锁", "TASK:TL-GY000101:TEST", "钢材卸车联锁事件", "联锁中断",
                RiskLevels.SEVERE, "龙门吊作业区", "CRANE-01", null, null,
                DecisionSources.RULE, "PSMS_TEST", "v1", 0, null,
                "关联工单 TL-GY000101 的联锁复盘", "测试"));
        mvc.perform(get("/api/v1/alerts/{id}/review-pack", alert.id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workOrder.status", is("AVAILABLE")))
                .andExpect(jsonPath("$.workOrder.data.taskId", is("TL-GY000101")))
                .andExpect(jsonPath("$.workOrder.data.timeline.length()", is(2)))
                .andExpect(jsonPath("$.workOrder.data.timeline[1].exceptionId", is("EX-2026-01")));

        // 5. 无工单号查时间轴返回 400
        mvc.perform(get("/api/v1/psms/work-orders/timeline"))
                .andExpect(status().isBadRequest());

        // 6. 凭据不符返回 403
        properties.setProcessReadToken("wrong-token");
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isForbidden());

        // 7. 断连不推断区域安全
        properties.setProcessReadToken(READ_TOKEN);
        properties.setProcessBaseUrl("http://127.0.0.1:1");
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connectionStatus", is("DISCONNECTED")))
                .andExpect(jsonPath("$.safetyInferredFromEmptyOrDisconnect", is(false)));
    }

    @Test
    @DisplayName("第二步边界：鉴权403、区域隔离403、错工位拒绝、无人但无权威传感返回不可判定、工艺围栏信号隔离")
    void scopeIsolationWrongWorkPositionIndeterminateAndZoneSignalIsolation() throws Exception {
        // 1. 缺失或错误 S1 服务凭据一律 403
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-NO-AUTH", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer invalid-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-BAD-AUTH", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isForbidden());

        // 2. 跨项目/跨区域范围隔离 403
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-WRONG-PROJ", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_C", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-UNAUTH-AREA", "TL-GY000101", "AREA-UNAUTHORIZED", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isForbidden());

        // 3. API_SCS_EX_ZONE_STATE：工艺围栏信号接收与物理传感完全隔离；乱序 version 抑制；未授权来源 403
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-FAKE", "GATEWAY-SENSOR", "TL-GY000101", 7, "A1", "P01", "ENABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-01", "PSMS", "TL-GY000101", 7, "A1", "P01", "ENABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("APPLIED")))
                .andExpect(jsonPath("$.physicalControlLinked", is(false)))
                .andExpect(jsonPath("$.duplicate", is(false)));

        // 确认未改写物理传感快照（ZoneStateService 仍保持 personnelWorking=null）
        var loadingA = zoneStateService.list().stream().filter(z -> "LOADING-A".equals(z.code())).findFirst().orElseThrow();
        assertEquals(null, loadingA.personnelWorking());

        // 旧 version=6 到达：必须标记 IGNORED_STALE_VERSION，不得把 ENABLE 改成 DISABLE
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-00-OLD", "PSMS", "TL-GY000101", 6, "A1", "P01", "DISABLE", "2026-12-22T08:34:00+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("IGNORED_STALE_VERSION")));

        // 4. 区域无人但无权威传感判定来源 -> 必须返回 INDETERMINATE（不可判定），映射为“拒绝/未通过”，绝不发有效许可
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-NO-SENSOR", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clearanceConclusion", is("UNKNOWN")))
                .andExpect(jsonPath("$.psmsClearanceLabel", is("未通过")))
                .andExpect(jsonPath("$.permitStatus", is("INDETERMINATE")))
                .andExpect(jsonPath("$.psmsPermitLabel", is("拒绝")))
                .andExpect(jsonPath("$.permitId").doesNotExist())
                .andExpect(jsonPath("$.reasonCodes", hasItem("AUTHORITATIVE_CLEARANCE_SOURCE_UNAVAILABLE")));

        // 5. 错工位（A1 钢材区提交 P04 筒仓工位）-> REJECTED（WORK_POSITION_MISMATCH）
        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-WRONG-WP", "TL-GY000101", "A1", "P04", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andExpect(jsonPath("$.psmsPermitLabel", is("拒绝")))
                .andExpect(jsonPath("$.reasonCodes", hasItem("WORK_POSITION_MISMATCH")));
    }

    @Test
    @DisplayName("完整闭环：签发、过期失效、撤销主动回传与S1阻断、重复撤销幂等、迟到有效抑制、原单复查（禁仅凭照片）与重申新许可")
    void permitLifecycleExpiryRevocationReplayLateValidAndOriginalOrderReview() throws Exception {
        // 准备前置条件：工艺围栏 ENABLE + 权威传感在线新鲜且确认无人
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-LIFE-1", "PSMS", "TL-GY000101", 7, "A1", "P01", "ENABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isOk());
        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);

        // 1. 签发第 1 张测试许可并验证过期逻辑（过期后绝不得映射为有效）
        String expBody = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-EXP-1", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andExpect(jsonPath("$.psmsPermitLabel", is("有效")))
                .andExpect(jsonPath("$.psmsClearanceLabel", is("通过")))
                .andReturn().getResponse().getContentAsString();
        String expiringPermitId = objectMapper.readTree(expBody).path("permitId").asText();

        // 幂等重放 & 异体 409
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-EXP-1", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay", is(true)))
                .andExpect(jsonPath("$.permitId", is(expiringPermitId)));
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-EXP-1", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01").replace("卸车", "吊装")))
                .andExpect(status().isConflict());

        // 时钟推进 125 秒 -> 超过 120s 有效期，回查必须为 EXPIRED 且映射为“拒绝”
        TEST_CLOCK.advance(Duration.ofSeconds(125));
        mvc.perform(get("/api/v1/psms/permits/{id}", expiringPermitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("EXPIRED")))
                .andExpect(jsonPath("$.psmsPermitLabel", is("拒绝")));

        // 2. 刷新传感新鲜度后签发正式测试许可 P-xxx
        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);
        String issuedBody = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-LIVE-2", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        String permitId = objectMapper.readTree(issuedBody).path("permitId").asText();

        // 3. 隔离环境撤销测试许可 -> 主动回传 S1 并确认落账回显、阻止后续动作
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", permitId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-11",
                                  "reason": "联调测试撤销",
                                  "evidenceRef": "EV-11",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "triggeredBy": "安全值班员"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicateRevocation", is(false)))
                .andExpect(jsonPath("$.revocation.eventId", is("REV-11")))
                .andExpect(jsonPath("$.revocation.permitId", is(permitId)))
                .andExpect(jsonPath("$.revocation.status", is("撤销")))
                .andExpect(jsonPath("$.delivery.deliveryState", is("ACKNOWLEDGED")))
                .andExpect(jsonPath("$.delivery.attemptCount", is(1)));

        assertTrue(blockedActionTasksInMockS1.contains("TL-GY000101:" + permitId));
        assertEquals(1, receivedRevocationPayloads.size());

        // 4. 重复撤销幂等：返回原撤销记录不变，不追加新事件
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", permitId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-11-DUP",
                                  "reason": "重复撤销尝试",
                                  "evidenceRef": "EV-11-DUP",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicateRevocation", is(true)))
                .andExpect(jsonPath("$.revocation.eventId", is("REV-11")))
                .andExpect(jsonPath("$.revocation.reason", is("联调测试撤销")));

        // 5. 迟到的旧许可有效消息：撤销优先，禁止恢复有效
        mvc.perform(post("/api/v1/psms/permits/late-status-check")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "permitId": "%s",
                                  "permitRevision": 1,
                                  "reportedStatus": "VALID",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """.formatted(permitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted", is(false)))
                .andExpect(jsonPath("$.authoritativeStatus", is("REVOKED")))
                .andExpect(jsonPath("$.psmsPermitLabel", is("撤销")))
                .andExpect(jsonPath("$.reasonCode", is("LATE_VALID_IGNORED_REVOCATION_WINS")));

        // 6. 原单复查：仅凭整改照片不得自动恢复，且此时直接重申必须拒绝
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-PHOTO-ONLY",
                                  "taskId": "TL-GY000101",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["PHOTO-RECT-01"]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("OPEN_PENDING_FIELD_VERIFICATION")))
                .andExpect(jsonPath("$.reapplyAllowed", is(false)))
                .andExpect(jsonPath("$.blockingReasons", hasItem("FIELD_VERIFICATION_REQUIRED_PHOTO_ONLY_PROHIBITED")))
                .andExpect(jsonPath("$.originalRevocationImmutable", is(true)));

        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-BEFORE-CLOSURE", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andExpect(jsonPath("$.reasonCodes", hasItem("RECOVERY_REVIEW_REQUIRED")));

        // 7. 撤销之后完成现场实测核实与授权依据闭环 -> 允许重申全新许可，原撤销记录保持不变
        TEST_CLOCK.advance(Duration.ofSeconds(10));
        zoneStateService.apply("LOADING-A", false, false, 0, "复核清场确认无人", true, true, true);
        String verifiedAt = java.time.OffsetDateTime.ofInstant(TEST_CLOCK.instant(), ZoneId.of("Asia/Shanghai")).toString();
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-FULL-01",
                                  "taskId": "TL-GY000101",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["PHOTO-RECT-01"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-CHECK-01"],
                                  "fieldVerifiedBy": "安全主管 王海",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "安全规程-联锁复核单-20261222-01",
                                  "reviewValidSeconds": 300
                                }
                                """.formatted(verifiedAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("CLOSED_READY_FOR_REAPPLY")))
                .andExpect(jsonPath("$.reapplyAllowed", is(true)))
                .andExpect(jsonPath("$.originalPermitStatus", is("REVOKED")))
                .andExpect(jsonPath("$.originalRevocation.eventId", is("REV-11")));

        String reissuedBody = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-REISSUE-03", "TL-GY000101", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andExpect(jsonPath("$.psmsPermitLabel", is("有效")))
                .andExpect(jsonPath("$.permitId", not(is(permitId))))
                .andReturn().getResponse().getContentAsString();
        String newPermitId = objectMapper.readTree(reissuedBody).path("permitId").asText();
        assertNotEquals(permitId, newPermitId);

        // 原撤销许可仍保持 REVOKED 不变
        mvc.perform(get("/api/v1/psms/permits/{id}", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REVOKED")))
                .andExpect(jsonPath("$.revocation.eventId", is("REV-11")));
    }

    @Test
    @DisplayName("撤销回传容错：未回显 eventId/permitId 或 503 时保留未确认事件、按原号有界补投并超时告警升级")
    void revocationOutboxBoundedRetryAndEscalation() throws Exception {
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-RETRY-1", "PSMS", "TL-GY000201", 1, "A1", "P01", "ENABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isOk());
        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);

        String body = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-RETRY-1", "TL-GY000201", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String permitId = objectMapper.readTree(body).path("permitId").asText();

        // 模拟 S1 返回 HTTP 200 但未回显 eventId/permitId -> 严禁误判已确认！
        revocationCallbackMode.set("MISSING_ECHO");
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", permitId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-RETRY-01",
                                  "reason": "故障注入测试撤销",
                                  "evidenceRef": "EV-RETRY-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("RETRYING")))
                .andExpect(jsonPath("$.delivery.attemptCount", is(1)));

        // 第 2 次补投遇到 503
        revocationCallbackStatus.set(503);
        TEST_CLOCK.advance(Duration.ofSeconds(65));
        mvc.perform(post("/api/v1/psms/revocations/outbox/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].deliveryState", is("RETRYING")))
                .andExpect(jsonPath("$[0].attemptCount", is(2)));

        // 第 3 次补投仍失败 -> 达到 maxAttempts=3，必须升级为 ESCALATED 并生成安全告警
        TEST_CLOCK.advance(Duration.ofSeconds(65));
        String outboxJson = mvc.perform(post("/api/v1/psms/revocations/outbox/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].deliveryState", is("ESCALATED")))
                .andExpect(jsonPath("$[0].attemptCount", is(3)))
                .andExpect(jsonPath("$[0].alertId", not(nullValue())))
                .andReturn().getResponse().getContentAsString();
        String alertId = objectMapper.readTree(outboxJson).get(0).path("alertId").asText();
        assertNotNull(alertId);
        assertTrue(alertRepository.findById(alertId).isPresent());
        // 3 次均携带相同原 eventId 与原 permitId
        assertEquals(3, receivedRevocationPayloads.size());
        for (String payload : receivedRevocationPayloads) {
            JsonNode n = objectMapper.readTree(payload);
            assertEquals("REV-RETRY-01", n.path("eventId").asText());
            assertEquals(permitId, n.path("permitId").asText());
        }
        // 未确认事件仍保留在 unconfirmedOnly 列表
        mvc.perform(get("/api/v1/psms/revocations/outbox").param("unconfirmedOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()", is(1)))
                .andExpect(jsonPath("$[0].eventId", is("REV-RETRY-01")));
    }

    @Test
    @DisplayName("GYE052 安全巡检来源核对：按来源事件号返回责任归口、证据与铁路侧边界")
    void safetyInspectionSourceLookup() throws Exception {
        var evidence = new AlertEvidence.MetricEvidence(
                "system-metric",
                List.of(new AlertEvidence.MetricItem("巡检点", "钢材门吊1#通道", "warn")),
                "现场巡检发现通道堆料侵限",
                List.of(new AlertPhoto("PH-INSP-01", "inspect.jpg", "image/jpeg", 2048L,
                        "USR-001", "李娜", java.time.OffsetDateTime.parse("2026-12-22T08:30:00+08:00"))));
        DemoAlert created = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "现场上报", "MOBILE_HAZARD:INSP-20261222-01",
                "作业区域异常 · CRANE-01", "作业区域异常", RiskLevels.WARNING,
                "龙门吊作业区", "CRANE-01", null, null,
                DecisionSources.MANUAL, "MOBILE_HAZARD", null, 0,
                evidence, "现场安全巡检发现钢材门吊通道堆料侵限", "待清理复核"));

        mvc.perform(get("/api/v1/psms/inspections/{id}", created.id)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceEventId", is(created.id)))
                .andExpect(jsonPath("$.authorityOwner", is("SCS_SAFETY_INSPECTION")))
                .andExpect(jsonPath("$.areaCode", is("AREA-RAIL-STEEL")))
                .andExpect(jsonPath("$.inspectionConclusion", is("HAZARD_FOUND")))
                .andExpect(jsonPath("$.conclusion", is("HAZARD_FOUND")))
                .andExpect(jsonPath("$.evidenceRefs", hasItem("PHOTO:PH-INSP-01")))
                .andExpect(jsonPath("$.railwayBoundaryNote", containsString("铁路")));

        // 无凭据拒绝 403
        mvc.perform(get("/api/v1/psms/inspections/{id}", created.id)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("全量脱敏报文核对：覆盖工艺确认单要求的围栏/许可/复查/巡检所有状态与错误样例")
    void fullDesensitizedContractSamplesForS1Confirmation() throws Exception {
        java.util.Map<String, JsonNode> samples = new java.util.LinkedHashMap<>();

        // 1. 围栏信号：ENABLE / 幂等重放 / 旧版本 / DISABLE / 拒绝(403, 422, 409)
        String zEnable = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-EN", "PSMS", "TL-1203", 7, "A1", "P01", "ENABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("APPLIED")))
                .andExpect(jsonPath("$.physicalControlLinked", is(false)))
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_enable_200", objectMapper.readTree(zEnable));

        String zReplay = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-EN", "PSMS", "TL-1203", 7, "A1", "P01", "ENABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate", is(true)))
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_replay_200", objectMapper.readTree(zReplay));

        String zStale = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-OLD", "PSMS", "TL-1203", 6, "A1", "P01", "DISABLE", "2026-12-22T08:34:00+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("IGNORED_STALE_VERSION")))
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_stale_200", objectMapper.readTree(zStale));

        String zDisable = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-DIS", "PSMS", "TL-1203", 8, "A1", "P01", "DISABLE", "2026-12-22T08:35:30+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("APPLIED")))
                .andExpect(jsonPath("$.operation", is("DISABLE")))
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_disable_200", objectMapper.readTree(zDisable));

        String zReject403 = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-BADSRC", "GATEWAY-SENSOR", "TL-1203", 9, "A1", "P01", "ENABLE", "2026-12-22T08:35:40+08:00")))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_reject_403", objectMapper.readTree(zReject403));

        String zReject422 = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-BADWP", "PSMS", "TL-1203", 9, "A1", "P04", "ENABLE", "2026-12-22T08:35:40+08:00")))
                .andExpect(status().isUnprocessableEntity())
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_reject_422", objectMapper.readTree(zReject422));

        String zConflict409 = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-EN", "PSMS", "TL-1203", 7, "A1", "P01", "DISABLE", "2026-12-22T08:35:00+08:00")))
                .andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString();
        samples.put("zone_conflict_409", objectMapper.readTree(zConflict409));

        // 重新启用围栏（version=9）
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-1203-EN2", "PSMS", "TL-1203", 9, "A1", "P01", "ENABLE", "2026-12-22T08:36:00+08:00")))
                .andExpect(status().isOk());

        // 2. 许可 POST：INDETERMINATE / REJECTED / VALID；GET：VALID / EXPIRED / REVOKED
        String pIndet = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-1203-INDET", "TL-1203", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("INDETERMINATE")))
                .andReturn().getResponse().getContentAsString();
        samples.put("permit_post_indeterminate", objectMapper.readTree(pIndet));

        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);
        String pRejected = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-1203-REJ", "TL-1203", "A1", "P04", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andReturn().getResponse().getContentAsString();
        samples.put("permit_post_rejected", objectMapper.readTree(pRejected));

        String pValidPost = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-1203-VALID1", "TL-1203", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        String p1 = objectMapper.readTree(pValidPost).path("permitId").asText();
        samples.put("permit_post_valid", objectMapper.readTree(pValidPost));

        String pValidGet = mvc.perform(get("/api/v1/psms/permits/{id}", p1)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        samples.put("permit_get_valid", objectMapper.readTree(pValidGet));

        TEST_CLOCK.advance(Duration.ofSeconds(125));
        String pExpiredGet = mvc.perform(get("/api/v1/psms/permits/{id}", p1)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("EXPIRED")))
                .andReturn().getResponse().getContentAsString();
        samples.put("permit_get_expired", objectMapper.readTree(pExpiredGet));

        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);
        String p2Post = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-1203-VALID2", "TL-1203", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String p2 = objectMapper.readTree(p2Post).path("permitId").asText();

        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", p2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-1203-01",
                                  "reason": "隔离测试撤销验证",
                                  "evidenceRef": "EV-1203-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "triggeredBy": "安全值班员"
                                }
                                """))
                .andExpect(status().isOk());

        String pRevokedGet = mvc.perform(get("/api/v1/psms/permits/{id}", p2)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REVOKED")))
                .andReturn().getResponse().getContentAsString();
        samples.put("permit_get_revoked", objectMapper.readTree(pRevokedGet));

        // 3. 原单复查：现场占用未解除 / 缺证据(仅照片) / 成功闭环 / 幂等重放 / GET 列表
        TEST_CLOCK.advance(Duration.ofSeconds(10));
        String verifiedAt = java.time.OffsetDateTime.ofInstant(TEST_CLOCK.instant(), ZoneId.of("Asia/Shanghai")).toString();

        // 3a. 现场占用未解除（传感报告 personnelWorking=true）
        zoneStateService.apply("LOADING-A", true, false, 0, "限位开关检测到作业人员", true, true, true);
        String rOccupied = mvc.perform(post("/api/v1/psms/permits/{id}/reviews", p2)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-REQ-OCC",
                                  "taskId": "TL-1203",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["PHOTO-RECT-1203"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-CHECK-1203"],
                                  "fieldVerifiedBy": "安全主管 王海",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "安全规程-联锁复核单-20261222-02"
                                }
                                """.formatted(verifiedAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("REJECTED_OCCUPANCY_PRESENT")))
                .andExpect(jsonPath("$.reapplyAllowed", is(false)))
                .andReturn().getResponse().getContentAsString();
        samples.put("review_post_occupied", objectMapper.readTree(rOccupied));

        // 3b. 缺证据（仅整改照片，传感已清场）
        zoneStateService.apply("LOADING-A", false, false, 0, "限位开关确认无人", true, true, true);
        String rMissing = mvc.perform(post("/api/v1/psms/permits/{id}/reviews", p2)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-REQ-PHOTO",
                                  "taskId": "TL-1203",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["PHOTO-RECT-1203"]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("OPEN_PENDING_FIELD_VERIFICATION")))
                .andExpect(jsonPath("$.reapplyAllowed", is(false)))
                .andReturn().getResponse().getContentAsString();
        samples.put("review_post_missing_evidence", objectMapper.readTree(rMissing));

        // 3c. 成功闭环 + 3d. 幂等重放 + 3e. GET 查询数组
        String fullReviewBody = """
                {
                  "reviewRequestId": "REVW-REQ-OK",
                  "taskId": "TL-1203",
                  "projectId": "PROJECT_B",
                  "regionId": "SHEN_TIE",
                  "siteId": "SITE-ZSB-01",
                  "rectificationEvidenceRefs": ["PHOTO-RECT-1203"],
                  "fieldVerificationEvidenceRefs": ["FIELD-CHECK-1203"],
                  "fieldVerifiedBy": "安全主管 王海",
                  "fieldVerificationRole": "现场安全复核岗",
                  "fieldVerifiedAt": "%s",
                  "authorizationBasis": "安全规程-联锁复核单-20261222-03",
                  "reviewValidSeconds": 300
                }
                """.formatted(verifiedAt);
        String rClosed = mvc.perform(post("/api/v1/psms/permits/{id}/reviews", p2)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fullReviewBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("CLOSED_READY_FOR_REAPPLY")))
                .andExpect(jsonPath("$.reapplyAllowed", is(true)))
                .andReturn().getResponse().getContentAsString();
        samples.put("review_post_closed", objectMapper.readTree(rClosed));

        String rReplay = mvc.perform(post("/api/v1/psms/permits/{id}/reviews", p2)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fullReviewBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay", is(true)))
                .andReturn().getResponse().getContentAsString();
        samples.put("review_post_replay", objectMapper.readTree(rReplay));

        String rGetList = mvc.perform(get("/api/v1/psms/permits/{id}/reviews", p2)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()", is(3)))
                .andReturn().getResponse().getContentAsString();
        samples.put("review_get_list", objectMapper.readTree(rGetList));

        // 4. 安全巡检按 sourceEventId 查询
        var evidence = new AlertEvidence.MetricEvidence(
                "system-metric",
                List.of(new AlertEvidence.MetricItem("巡检点", "钢材门吊1#卸车通道", "warn")),
                "现场安全巡检发现钢材门吊卸车通道临时堆料侵限",
                List.of(new AlertPhoto("PH-INSP-1203", "inspect-1203.jpg", "image/jpeg", 2048L,
                        "USR-001", "李娜", java.time.OffsetDateTime.parse("2026-12-22T08:30:00+08:00"))));
        DemoAlert inspAlert = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "现场上报", "MOBILE_HAZARD:INSP-1203-01",
                "作业区域异常 · CRANE-01", "作业区域异常", RiskLevels.WARNING,
                "龙门吊作业区", "CRANE-01", null, null,
                DecisionSources.MANUAL, "MOBILE_HAZARD", null, 0,
                evidence, "现场安全巡检发现钢材门吊通道堆料侵限", "待清理复核"));
        String inspResp = mvc.perform(get("/api/v1/psms/inspections/{id}", inspAlert.id)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.inspectionConclusion", is("HAZARD_FOUND")))
                .andExpect(jsonPath("$.conclusion", is("HAZARD_FOUND")))
                .andReturn().getResponse().getContentAsString();
        samples.put("inspection_get_200", objectMapper.readTree(inspResp));

        java.nio.file.Path out = java.nio.file.Path.of("target/psms-contract-samples.json");
        java.nio.file.Files.createDirectories(out.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), samples);
        assertTrue(java.nio.file.Files.exists(out));
    }

    @Test
    @DisplayName("1228 联调加固（SCS-01/02）：独立读地址校验、禁止旧调度与 DTS 令牌复用、非法 taskId 拒绝")
    void endpointGuardAntiLegacyDispatchAndTokenSeparation() throws Exception {
        // 1. 默认 allowLoopbackHttp=false 下拒绝回环、明文 http、.invalid、保留端口 bpoc-node6:18444、历史本地端口与重复 /api 前缀
        properties.setAllowLoopbackHttp(false);
        int port = mockS1Server.getAddress().getPort();
        List<String> forbiddenUrls = List.of(
                "http://127.0.0.1:" + port,
                "https://127.0.0.1:" + port,
                "https://localhost:" + port,
                "https://psms.invalid",
                "http://psms.bpoc.internal",
                "https://bpoc-node6:18444",
                "https://psms.bpoc.internal/api/v1/process",
                "https://psms.bpoc.internal/shared-dispatch",
                "http://127.0.0.1:5182"
        );
        for (String badUrl : forbiddenUrls) {
            lastReadAuthHeader.set(null);
            properties.setProcessBaseUrl(badUrl);
            mvc.perform(get("/api/v1/psms/active-orders"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.connectionStatus", is("CONFIG_REJECTED")))
                    .andExpect(jsonPath("$.safetyInferredFromEmptyOrDisconnect", is(false)));
            assertEquals(null, lastReadAuthHeader.get(), "不应向被拒地址发起任何外呼: " + badUrl);
        }

        // 2. 即使开启 allowLoopbackHttp=true，仍必须拦截历史本地端口 5182/5193/20910、bpoc-node6:18444 和 /api 前缀
        properties.setAllowLoopbackHttp(true);
        for (String alwaysBad : List.of(
                "http://127.0.0.1:5182",
                "http://127.0.0.1:5193",
                "http://127.0.0.1:20910",
                "https://bpoc-node6:18444",
                "http://127.0.0.1:" + port + "/api")) {
            properties.setProcessBaseUrl(alwaysBad);
            mvc.perform(get("/api/v1/psms/active-orders"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.connectionStatus", is("CONFIG_REJECTED")));
        }

        // 3. 禁止复用 DTS 令牌或其他方向令牌作为读工艺令牌（0 外呼、返回 403）
        properties.setProcessBaseUrl("http://127.0.0.1:" + port);
        lastReadAuthHeader.set(null);
        properties.setProcessReadToken(DTS_TOKEN);
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isForbidden());
        assertEquals(null, lastReadAuthHeader.get());

        properties.setProcessReadToken(INBOUND_TOKEN);
        mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isForbidden());
        assertEquals(null, lastReadAuthHeader.get());

        // 4. 禁止 S1 用 DTS 令牌调用 SCS，或将入站令牌误配成 DTS 令牌
        properties.setProcessReadToken(READ_TOKEN);
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + DTS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO-DTS-1", "PSMS", "TL-ISO-20261228-01", 1, "A1", "P01", "ENABLE", "2026-12-28T10:00:00+08:00")))
                .andExpect(status().isForbidden());

        properties.setInboundServiceToken(DTS_TOKEN);
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + DTS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO-DTS-2", "PSMS", "TL-ISO-20261228-01", 1, "A1", "P01", "ENABLE", "2026-12-28T10:00:00+08:00")))
                .andExpect(status().isForbidden());

        // 5. 非法 taskId（路径穿越/斜杠）返回 400
        properties.setInboundServiceToken(INBOUND_TOKEN);
        mvc.perform(get("/api/v1/psms/work-orders/timeline").param("taskId", ".."))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/psms/work-orders/timeline").param("taskId", "TL/BAD"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("1228 联调加固（SCS-05）：回调缺地址保留待投不默认投递、strict ACK 校验、409/403 立即转人工、禁止回调复用 DTS 令牌")
    void revocationMissingCallbackStrictAckConflictAuthEscalationAndTokenIsolation() throws Exception {
        TEST_CLOCK.set(Instant.parse("2026-12-28T02:00:00Z"));
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO-CB-1", "PSMS", "TL-ISO-20261228-02", 1, "A1", "P01", "ENABLE", "2026-12-28T10:00:00+08:00")))
                .andExpect(status().isOk());
        zoneStateService.apply("LOADING-A", false, false, 0, "隔离测试清场", true, true, true);

        // 1. 回调地址为空：保留在 PENDING_CALLBACK_CONFIG、0 次外呼、不默认投递；后续配好地址后按原文补投成功
        properties.setRevocationCallbackUrl("");
        String p1Json = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO-CB-1", "TL-ISO-20261228-02", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        String p1 = objectMapper.readTree(p1Json).path("permitId").asText();

        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", p1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-ISO-NOCB-1",
                                  "reason": "回调缺地址测试撤销",
                                  "evidenceRef": "EV-ISO-NOCB-1",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("PENDING_CALLBACK_CONFIG")))
                .andExpect(jsonPath("$.delivery.attemptCount", is(0)))
                .andExpect(jsonPath("$.delivery.lastError", containsString("禁止默认投递")));
        assertEquals(0, receivedRevocationPayloads.size(), "回调缺地址时严禁发起任何默认外呼");

        // 仍留在未确认队列
        mvc.perform(get("/api/v1/psms/revocations/outbox").param("unconfirmedOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()", is(1)))
                .andExpect(jsonPath("$[0].eventId", is("REV-ISO-NOCB-1")));

        // 补配回调地址后，按原文和原 eventId 补投成功
        int port = mockS1Server.getAddress().getPort();
        properties.setRevocationCallbackUrl("http://127.0.0.1:" + port + "/api/integrations/scs/permit-revocations");
        mvc.perform(post("/api/v1/psms/revocations/outbox/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].eventId", is("REV-ISO-NOCB-1")))
                .andExpect(jsonPath("$[0].deliveryState", is("ACKNOWLEDGED")))
                .andExpect(jsonPath("$[0].attemptCount", is(1)));
        assertEquals(1, receivedRevocationPayloads.size());

        // 2. 200 但 subsequentActionBlocked=false 或 ok=false 严禁记 ACKNOWLEDGED
        receivedRevocationPayloads.clear();
        revocationOutboxService.resetForTest();
        permitLedgerService.resetForTest();
        String p2Json = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO-ACK-2", "TL-ISO-20261228-02", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String p2 = objectMapper.readTree(p2Json).path("permitId").asText();
        revocationCallbackMode.set("MISSING_BLOCKED");
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", p2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-ISO-ACK-2",
                                  "reason": "未回显阻断字段测试",
                                  "evidenceRef": "EV-ISO-ACK-2",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("RETRYING")))
                .andExpect(jsonPath("$.delivery.attemptCount", is(1)));

        // 3. HTTP 409 异文冲突 -> 立即转人工 ESCALATED，不继续盲目自动重试
        revocationCallbackMode.set("ECHO_OK");
        revocationCallbackStatus.set(409);
        TEST_CLOCK.advance(Duration.ofSeconds(65));
        mvc.perform(post("/api/v1/psms/revocations/outbox/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].deliveryState", is("ESCALATED")))
                .andExpect(jsonPath("$[0].lastHttpStatus", is("409")))
                .andExpect(jsonPath("$[0].attemptCount", is(2)))
                .andExpect(jsonPath("$[0].alertId", not(nullValue())));

        // 4. HTTP 403 权限错误 -> 首次即立即转人工 ESCALATED，不重试
        revocationOutboxService.resetForTest();
        permitLedgerService.resetForTest();
        revocationCallbackStatus.set(403);
        zoneStateService.apply("LOADING-A", false, false, 0, "隔离测试清场", true, true, true);
        String p3Json = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO-403-3", "TL-ISO-20261228-02", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String p3 = objectMapper.readTree(p3Json).path("permitId").asText();
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", p3)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-ISO-403-3",
                                  "reason": "权限错误转人工测试",
                                  "evidenceRef": "EV-ISO-403-3",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("ESCALATED")))
                .andExpect(jsonPath("$.delivery.lastHttpStatus", is("403")))
                .andExpect(jsonPath("$.delivery.attemptCount", is(1)));

        // 5. 回调令牌误配为 DTS 令牌 -> 立即转人工且 0 外呼
        receivedRevocationPayloads.clear();
        revocationOutboxService.resetForTest();
        permitLedgerService.resetForTest();
        revocationCallbackStatus.set(200);
        properties.setRevocationCallbackToken(DTS_TOKEN);
        String p4Json = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO-DTSCB-4", "TL-ISO-20261228-02", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String p4 = objectMapper.readTree(p4Json).path("permitId").asText();
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", p4)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-ISO-DTSCB-4",
                                  "reason": "禁止回调复用DTS令牌",
                                  "evidenceRef": "EV-ISO-DTSCB-4",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("ESCALATED")))
                .andExpect(jsonPath("$.delivery.lastError", containsString("DTS")));
        assertEquals(0, receivedRevocationPayloads.size(), "禁止携带 DTS 令牌发起回调外呼");
    }

    @Test
    @DisplayName("1228 联调加固（SCS-04/06/07）：车辆占用阻断、撤销前传感拒闭环、复查过期阻断、originalPermitId 核验、巡检按 dedupKey 去重与排除铁路记录")
    void vehicleOccupancyPreRevocationSensorReviewExpiryOriginalPermitAndInspectionDedup() throws Exception {
        TEST_CLOCK.set(Instant.parse("2026-12-28T02:10:00Z"));
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO-04-1", "PSMS", "TL-ISO-20261228-03", 1, "A1", "P01", "ENABLE", "2026-12-28T10:10:00+08:00")))
                .andExpect(status().isOk());

        // 1. 车辆占用（personnelWorking=false, vehiclePresent=true）必须判 OCCUPIED 并拒绝发证
        zoneStateService.apply("LOADING-A", false, true, 0, "检测区域存在作业车辆", true, true, true);
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO-VEH-1", "TL-ISO-20261228-03", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clearanceConclusion", is("OCCUPIED")))
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andExpect(jsonPath("$.permitId").doesNotExist());

        // 2. 清场后签发许可并推进时钟后撤销
        zoneStateService.apply("LOADING-A", false, false, 0, "隔离清场确认无车无人", true, true, true);
        String issuedJson = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO-OK-1", "TL-ISO-20261228-03", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        String permitId = objectMapper.readTree(issuedJson).path("permitId").asText();

        // 对仍为 VALID 的许可提原单复查 -> 不允许闭环（ORIGINAL_PERMIT_NOT_REVOKED）
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-ISO-NOTREV",
                                  "taskId": "TL-ISO-20261228-03",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["RECT-1"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-1"],
                                  "fieldVerifiedBy": "隔离复核员",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "2026-12-28T10:10:02+08:00",
                                  "authorizationBasis": "隔离复核单-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reapplyAllowed", is(false)))
                .andExpect(jsonPath("$.blockingReasons", hasItem("ORIGINAL_PERMIT_NOT_REVOKED")));

        // 推进 5 秒后撤销（此时传感快照仍停留在撤销前 5 秒）
        TEST_CLOCK.advance(Duration.ofSeconds(5));
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", permitId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-ISO-06-1",
                                  "reason": "隔离复查边界测试撤销",
                                  "evidenceRef": "EV-ISO-06-1",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("ACKNOWLEDGED")));

        // 3. 用撤销前的传感观测提交复查 -> 必须拒绝闭环（POST_REVOCATION_SENSOR_OBSERVATION_REQUIRED）
        TEST_CLOCK.advance(Duration.ofSeconds(3));
        String verifiedAfterRevoke = java.time.OffsetDateTime.ofInstant(TEST_CLOCK.instant(), ZoneId.of("Asia/Shanghai")).toString();
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-ISO-STALESENSOR",
                                  "taskId": "TL-ISO-20261228-03",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["RECT-1"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-1"],
                                  "fieldVerifiedBy": "隔离复核员",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "隔离复核单-02"
                                }
                                """.formatted(verifiedAfterRevoke)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reapplyAllowed", is(false)))
                .andExpect(jsonPath("$.blockingReasons", hasItem("POST_REVOCATION_SENSOR_OBSERVATION_REQUIRED")));

        // 4. 刷新撤销后传感，完成 10s 有效期复查闭环；然后过期（+15s）后重申必须阻断！
        zoneStateService.apply("LOADING-A", false, false, 0, "撤销后实测清场", true, true, true);
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-ISO-SHORT",
                                  "taskId": "TL-ISO-20261228-03",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["RECT-2"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-2"],
                                  "fieldVerifiedBy": "隔离复核员",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "隔离复核单-03",
                                  "reviewValidSeconds": 10
                                }
                                """.formatted(verifiedAfterRevoke)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("CLOSED_READY_FOR_REAPPLY")))
                .andExpect(jsonPath("$.reapplyAllowed", is(true)));

        // 推进 15 秒超过 reviewValidUntil -> 重申必须被拒
        TEST_CLOCK.advance(Duration.ofSeconds(15));
        zoneStateService.apply("LOADING-A", false, false, 0, "清场在线", true, true, true);
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "requestId": "REQ-ISO-REVEXP",
                                  "taskId": "TL-ISO-20261228-03",
                                  "taskVersion": 2,
                                  "stage": "工序组织",
                                  "action": "卸车",
                                  "areaCode": "A1",
                                  "workPosition": "P01",
                                  "deviceId": "CRANE-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "requestedAt": "2026-12-28T10:10:25+08:00",
                                  "originalPermitId": "%s"
                                }
                                """.formatted(permitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andExpect(jsonPath("$.reasonCodes", hasItem("RECOVERY_REVIEW_REQUIRED")));

        // 5. 重新完成有效期内复查；携带错误 originalPermitId 被拒，携带正确 originalPermitId 成功签发不同新许可
        String verifiedFresh = java.time.OffsetDateTime.ofInstant(TEST_CLOCK.instant(), ZoneId.of("Asia/Shanghai")).toString();
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-ISO-VALID2",
                                  "taskId": "TL-ISO-20261228-03",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["RECT-3"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-3"],
                                  "fieldVerifiedBy": "隔离复核员",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "隔离复核单-04",
                                  "reviewValidSeconds": 300
                                }
                                """.formatted(verifiedFresh)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reapplyAllowed", is(true)));

        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "requestId": "REQ-ISO-WRONG-ORIG",
                                  "taskId": "TL-ISO-20261228-03",
                                  "taskVersion": 2,
                                  "stage": "工序组织",
                                  "action": "卸车",
                                  "areaCode": "A1",
                                  "workPosition": "P01",
                                  "deviceId": "CRANE-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "requestedAt": "2026-12-28T10:10:25+08:00",
                                  "originalPermitId": "P-NON-EXISTENT-999"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andExpect(jsonPath("$.reasonCodes", hasItem("ORIGINAL_PERMIT_MISMATCH")));

        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "requestId": "REQ-ISO-REAPPLY-OK",
                                  "taskId": "TL-ISO-20261228-03",
                                  "taskVersion": 2,
                                  "stage": "工序组织",
                                  "action": "卸车",
                                  "areaCode": "A1",
                                  "workPosition": "P01",
                                  "deviceId": "CRANE-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "requestedAt": "2026-12-28T10:10:25+08:00",
                                  "originalPermitId": "%s"
                                }
                                """.formatted(permitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andExpect(jsonPath("$.permitId", not(is(permitId))));

        // 6. SCS-07 巡检按 sourceEventId (dedupKey) 两次读取一致，且严格排除铁路股道/摘挂事件
        DemoAlert insp = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "现场上报", "MOBILE_HAZARD:ISO-20261228-01",
                "隔离巡检隐患 · CRANE-01", "作业区域异常", RiskLevels.WARNING,
                "龙门吊作业区", "CRANE-01", null, null,
                DecisionSources.MANUAL, "MOBILE_HAZARD", null, 0,
                null, "隔离安全巡检发现临时障碍", "已标记待清"));
        DemoAlert rail = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "铁路股道系统", "RAIL:TRACK-H3-01",
                "铁路股道摘挂通知", "铁路股道", RiskLevels.WARNING,
                "龙门吊作业区", "H3", null, null,
                DecisionSources.RULE, "RAIL_TRACK_COUPLING", null, 0,
                null, "铁路股道摘挂不属 SCS 巡检口", "铁路侧负责"));

        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/psms/inspections/{id}", "MOBILE_HAZARD:ISO-20261228-01")
                            .header("Authorization", "Bearer " + INBOUND_TOKEN)
                            .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sourceEventId", is("MOBILE_HAZARD:ISO-20261228-01")))
                    .andExpect(jsonPath("$.authorityOwner", is("SCS_SAFETY_INSPECTION")))
                    .andExpect(jsonPath("$.inspectionConclusion", is("HAZARD_FOUND")))
                    .andExpect(jsonPath("$.conclusion", is("HAZARD_FOUND")))
                    .andExpect(jsonPath("$.evidenceRefs", hasItem("ALERT:" + insp.id)));
        }
        mvc.perform(get("/api/v1/psms/inspections/{id}", rail.id)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("1228 隔离自测取证导出（SCS-01~SCS-07 全本侧正反例，新隔离单号，零凭据脱敏）")
    void exportSanitizedIsolatedEvidence20261228() throws Exception {
        TEST_CLOCK.set(Instant.parse("2026-12-28T03:00:00Z")); // 2026-12-28T11:00:00+08:00
        String taskId = "TL-ISO-20261228-A1";
        Map<String, Object> report = new java.util.LinkedHashMap<>();
        report.put("generatedAt", "2026-12-28T11:00:00+08:00");
        report.put("mode", "SCS_ISOLATED_LOCAL_SELF_TEST_ONLY");
        report.put("dualSideAccepted", false);
        report.put("scope", Map.of("projectId", "PROJECT_B", "regionId", "SHEN_TIE", "siteId", "SITE-ZSB-01",
                "areaCode", "A1", "workPosition", "P01", "deviceId", "CRANE-01"));
        report.put("note", "仅 SCS 本侧隔离 Mock/MockMvc 实测证据，绝不作为双方验收结论；不含任何凭据明文或历史业务单号");

        // SCS-01: 鉴权拒绝（无凭据 / DTS 令牌）与跨项目 403
        int s01MissingAuth = mvc.perform(post("/api/v1/psms/zone-signals")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO28-NOAUTH", "PSMS", taskId, 1, "A1", "P01", "ENABLE", "2026-12-28T11:00:00+08:00")))
                .andExpect(status().isForbidden()).andReturn().getResponse().getStatus();
        int s01DtsReject = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + DTS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO28-DTS", "PSMS", taskId, 1, "A1", "P01", "ENABLE", "2026-12-28T11:00:00+08:00")))
                .andExpect(status().isForbidden()).andReturn().getResponse().getStatus();
        int s01ScopeReject = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO28-BADSCOPE", taskId, "A1", "P01", "CRANE-01", "PROJECT_OTHER", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isForbidden()).andReturn().getResponse().getStatus();
        report.put("SCS-01", Map.of(
                "localStatus", "本侧通过（双端待联测）",
                "missingAuthHttp", s01MissingAuth,
                "dtsTokenRejectedHttp", s01DtsReject,
                "crossScopeRejectedHttp", s01ScopeReject));

        // SCS-02: 读取在制单与时间轴（含空列表不推断安全）
        activeOrdersBody.set("""
                {
                  "revision": 101,
                  "data": [
                    {"taskId":"TL-ISO-20261228-A1","version":1,"cargo":"钢筋","spec":"Φ20","stage":"区域清场","step":2,"node":"区域清场","device":"CRANE-01","workPosition":"P01","storage":"H1","blocked":false,"updatedAt":"2026-12-28T11:00:00+08:00"}
                  ]
                }
                """);
        String s02Active = mvc.perform(get("/api/v1/psms/active-orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ledgerRevision", is(101)))
                .andExpect(jsonPath("$.activeOrders[0].matchStatus", is("MATCHED")))
                .andReturn().getResponse().getContentAsString();
        timelineBody.set("""
                {
                  "revision": 101,
                  "data": [
                    {"taskId":"TL-ISO-20261228-A1","version":1,"stage":"区域清场","action":"受理任务","node":"区域清场","commandId":"CMD-ISO28-01","occurredAt":"2026-12-28T11:00:00+08:00","receivedAt":"2026-12-28T11:00:01+08:00","location":"P01","exceptionId":null}
                  ]
                }
                """);
        String s02Timeline = mvc.perform(get("/api/v1/psms/work-orders/{id}/timeline", taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events.length()", is(1)))
                .andReturn().getResponse().getContentAsString();
        report.put("SCS-02", Map.of(
                "localStatus", "本侧通过（双端待联测）",
                "taskId", taskId,
                "activeOrdersResponse", objectMapper.readTree(s02Active),
                "timelineResponse", objectMapper.readTree(s02Timeline)));

        // SCS-03: 围栏 ENABLE / duplicate / stale / physicalControlLinked=false
        String s03Enable = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO28-EN-1", "PSMS", taskId, 2, "A1", "P01", "ENABLE", "2026-12-28T11:00:05+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("APPLIED")))
                .andExpect(jsonPath("$.physicalControlLinked", is(false)))
                .andReturn().getResponse().getContentAsString();
        String s03Dup = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO28-EN-1", "PSMS", taskId, 2, "A1", "P01", "ENABLE", "2026-12-28T11:00:05+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate", is(true)))
                .andReturn().getResponse().getContentAsString();
        String s03Stale = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO28-OLD-1", "PSMS", taskId, 1, "A1", "P01", "DISABLE", "2026-12-28T10:59:00+08:00")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("IGNORED_STALE_VERSION")))
                .andReturn().getResponse().getContentAsString();
        report.put("SCS-03", Map.of(
                "localStatus", "本侧通过（双端待联测）",
                "enable", objectMapper.readTree(s03Enable),
                "duplicate", objectMapper.readTree(s03Dup),
                "stale", objectMapper.readTree(s03Stale)));

        // SCS-04: 许可（权威缺失 INDETERMINATE / 占用 REJECTED / 有效 VALID / 过期 EXPIRED）
        String s04Indet = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO28-INDET", taskId, "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("INDETERMINATE")))
                .andReturn().getResponse().getContentAsString();
        zoneStateService.apply("LOADING-A", true, false, 0, "隔离模拟人员占用", true, true, true);
        String s04Occ = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO28-OCC", taskId, "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REJECTED")))
                .andReturn().getResponse().getContentAsString();
        zoneStateService.apply("LOADING-A", false, false, 0, "隔离清场确认无人无车", true, true, true);
        String s04Valid = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO28-VALID-1", taskId, "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        String firstPermitId = objectMapper.readTree(s04Valid).path("permitId").asText();
        TEST_CLOCK.advance(Duration.ofSeconds(125));
        String s04Expired = mvc.perform(get("/api/v1/psms/permits/{id}", firstPermitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("EXPIRED")))
                .andReturn().getResponse().getContentAsString();
        report.put("SCS-04", Map.of(
                "localStatus", "本侧通过（双端待联测）",
                "indeterminate", objectMapper.readTree(s04Indet),
                "occupiedRejected", objectMapper.readTree(s04Occ),
                "valid", objectMapper.readTree(s04Valid),
                "expiredLookup", objectMapper.readTree(s04Expired)));

        // SCS-05: 签发新许可 -> 撤销回传 -> GET 原许可 REVOKED -> 迟到 VALID 被抑制
        zoneStateService.apply("LOADING-A", false, false, 0, "隔离清场确认无人无车", true, true, true);
        String s05Issued = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-ISO28-VALID-2", taskId, "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String revPermitId = objectMapper.readTree(s05Issued).path("permitId").asText();
        String s05Revoke = mvc.perform(post("/api/v1/psms/permits/{id}/revoke", revPermitId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-ISO28-01",
                                  "reason": "隔离演练撤销验证",
                                  "evidenceRef": "EV-ISO28-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "triggeredBy": "隔离值班员"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery.deliveryState", is("ACKNOWLEDGED")))
                .andReturn().getResponse().getContentAsString();
        String s05GetRevoked = mvc.perform(get("/api/v1/psms/permits/{id}", revPermitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("REVOKED")))
                .andReturn().getResponse().getContentAsString();
        String s05LateValid = mvc.perform(post("/api/v1/psms/permits/late-status-check")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "permitId": "%s",
                                  "permitRevision": 1,
                                  "reportedStatus": "VALID",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """.formatted(revPermitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted", is(false)))
                .andReturn().getResponse().getContentAsString();
        report.put("SCS-05", Map.of(
                "localStatus", "本侧通过（双端待联测）",
                "revokedPermitId", revPermitId,
                "revokeResponse", objectMapper.readTree(s05Revoke),
                "lookupAfterRevoke", objectMapper.readTree(s05GetRevoked),
                "lateValidSuppression", objectMapper.readTree(s05LateValid)));

        // SCS-06: 仅照片阻断 -> 复查闭环 -> 重申不同新许可
        String s06PhotoOnly = mvc.perform(post("/api/v1/psms/permits/{id}/reviews", revPermitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-REQ-ISO28-PHOTO",
                                  "taskId": "TL-ISO-20261228-A1",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["PHOTO-ISO28-01"]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reapplyAllowed", is(false)))
                .andReturn().getResponse().getContentAsString();
        TEST_CLOCK.advance(Duration.ofSeconds(10));
        zoneStateService.apply("LOADING-A", false, false, 0, "撤销后实测清场", true, true, true);
        String verifiedAt = java.time.OffsetDateTime.ofInstant(TEST_CLOCK.instant(), ZoneId.of("Asia/Shanghai")).toString();
        String s06Closed = mvc.perform(post("/api/v1/psms/permits/{id}/reviews", revPermitId)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-REQ-ISO28-OK",
                                  "taskId": "TL-ISO-20261228-A1",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["PHOTO-ISO28-01"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-ISO28-01"],
                                  "fieldVerifiedBy": "隔离复核主管",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "隔离复核单-20261228-01",
                                  "reviewValidSeconds": 300
                                }
                                """.formatted(verifiedAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reapplyAllowed", is(true)))
                .andReturn().getResponse().getContentAsString();
        String s06Reissued = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "requestId": "REQ-ISO28-REISSUE",
                                  "taskId": "TL-ISO-20261228-A1",
                                  "taskVersion": 3,
                                  "stage": "工序组织",
                                  "action": "卸车",
                                  "areaCode": "A1",
                                  "workPosition": "P01",
                                  "deviceId": "CRANE-01",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "requestedAt": "%s",
                                  "originalPermitId": "%s"
                                }
                                """.formatted(verifiedAt, revPermitId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andExpect(jsonPath("$.permitId", not(is(revPermitId))))
                .andReturn().getResponse().getContentAsString();
        report.put("SCS-06", Map.of(
                "localStatus", "本侧通过（双端待联测）",
                "photoOnlyRejected", objectMapper.readTree(s06PhotoOnly),
                "reviewClosed", objectMapper.readTree(s06Closed),
                "newPermitReissued", objectMapper.readTree(s06Reissued)));

        // SCS-07: 巡检两次读取去重 + 停用 A1 围栏业务信号 + 确认发件箱无未核项
        DemoAlert insp = alertService.createRiskAlert(new AlertService.NewRiskAlert(
                "现场上报", "MOBILE_HAZARD:ISO28-INSP-01",
                "隔离安全巡检 · CRANE-01", "作业区域异常", RiskLevels.WARNING,
                "龙门吊作业区", "CRANE-01", null, null,
                DecisionSources.MANUAL, "MOBILE_HAZARD", null, 0,
                null, "隔离巡检测试记录", "已登记"));
        String s07Insp1 = mvc.perform(get("/api/v1/psms/inspections/{id}", "MOBILE_HAZARD:ISO28-INSP-01")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String s07Insp2 = mvc.perform(get("/api/v1/psms/inspections/{id}", "MOBILE_HAZARD:ISO28-INSP-01")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE").param("siteId", "SITE-ZSB-01"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertEquals(s07Insp1, s07Insp2);
        String s07Disable = mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-ISO28-DIS-1", "PSMS", taskId, 4, "A1", "P01", "DISABLE", verifiedAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyStatus", is("APPLIED")))
                .andExpect(jsonPath("$.operation", is("DISABLE")))
                .andExpect(jsonPath("$.physicalControlLinked", is(false)))
                .andReturn().getResponse().getContentAsString();
        String s07UnconfirmedOutbox = mvc.perform(get("/api/v1/psms/revocations/outbox").param("unconfirmedOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()", is(0)))
                .andReturn().getResponse().getContentAsString();
        report.put("SCS-07", Map.of(
                "localStatus", "本侧通过（双端待联测，未签 A2 前停止）",
                "inspectionAlertId", insp.id,
                "inspectionRead1", objectMapper.readTree(s07Insp1),
                "inspectionRead2Identical", true,
                "disableA1Signal", objectMapper.readTree(s07Disable),
                "unconfirmedOutboxAfterFinish", objectMapper.readTree(s07UnconfirmedOutbox)));

        java.nio.file.Path out = java.nio.file.Path.of("target/psms-isolated-evidence-20261228.json");
        java.nio.file.Files.createDirectories(out.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), report);
        assertTrue(java.nio.file.Files.exists(out));
    }

    @Test
    @DisplayName("P1-1 回归（Spring 上下文端到端）：LOADING-A 与 LOADING-B 真实单通道传感快照签发许可与原单复查正常通过")
    void singleChannelZoneSensorsClearanceEndToEnd() throws Exception {
        TEST_CLOCK.set(Instant.parse("2026-12-28T04:10:00Z"));
        // 1. LOADING-A 限位开关单通道（personnelWorking=false, vehiclePresent=null）
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-SC-E2E-A", "PSMS", "TL-SC-E2E-A1", 1, "A1", "P01", "ENABLE", "2026-12-28T12:10:00+08:00")))
                .andExpect(status().isOk());
        zoneStateService.apply("LOADING-A", false, null, null, "限位开关单通道确认无人", true, true, true);
        String issuedA = mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-SC-E2E-A", "TL-SC-E2E-A1", "A1", "P01", "CRANE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clearanceConclusion", is("CLEAR")))
                .andExpect(jsonPath("$.permitStatus", is("VALID")))
                .andReturn().getResponse().getContentAsString();
        String permitA = objectMapper.readTree(issuedA).path("permitId").asText();

        TEST_CLOCK.advance(Duration.ofSeconds(5));
        mvc.perform(post("/api/v1/psms/permits/{id}/revoke", permitA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "eventId": "REV-SC-E2E-A",
                                  "reason": "单通道复查回归撤销",
                                  "evidenceRef": "EV-SC-E2E-A",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01"
                                }
                                """))
                .andExpect(status().isOk());

        TEST_CLOCK.advance(Duration.ofSeconds(5));
        zoneStateService.apply("LOADING-A", false, null, null, "限位开关复查确认无人", true, true, true);
        String verifiedAt = java.time.OffsetDateTime.ofInstant(TEST_CLOCK.instant(), ZoneId.of("Asia/Shanghai")).toString();
        mvc.perform(post("/api/v1/psms/permits/{id}/reviews", permitA)
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "reviewRequestId": "REVW-SC-E2E-A",
                                  "taskId": "TL-SC-E2E-A1",
                                  "projectId": "PROJECT_B",
                                  "regionId": "SHEN_TIE",
                                  "siteId": "SITE-ZSB-01",
                                  "rectificationEvidenceRefs": ["RECT-SC-1"],
                                  "fieldVerificationEvidenceRefs": ["FIELD-SC-1"],
                                  "fieldVerifiedBy": "隔离复核员",
                                  "fieldVerificationRole": "现场安全复核岗",
                                  "fieldVerifiedAt": "%s",
                                  "authorizationBasis": "单通道复核单-01",
                                  "reviewValidSeconds": 300
                                }
                                """.formatted(verifiedAt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus", is("CLOSED_READY_FOR_REAPPLY")))
                .andExpect(jsonPath("$.reapplyAllowed", is(true)));

        // 2. LOADING-B 位置传感器单通道（personnelWorking=null, vehiclePresent=false）
        mvc.perform(post("/api/v1/psms/zone-signals")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zoneSignalPayload("SIG-SC-E2E-B", "PSMS", "TL-SC-E2E-B1", 1, "B1", "P03", "ENABLE", verifiedAt)))
                .andExpect(status().isOk());
        zoneStateService.apply("LOADING-B", null, false, 8000, "位置传感器单通道确认无车", true, true, true);
        mvc.perform(post("/api/v1/psms/permits/requests")
                        .header("Authorization", "Bearer " + INBOUND_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(permitPayload("REQ-SC-E2E-B", "TL-SC-E2E-B1", "B1", "P03", "TIP-02", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clearanceConclusion", is("CLEAR")))
                .andExpect(jsonPath("$.permitStatus", is("VALID")));
    }

    private static String permitPayload(String requestId, String taskId, String areaCode,
                                        String workPosition, String deviceId,
                                        String projectId, String regionId, String siteId) {
        return """
                {
                  "requestId": "%s",
                  "taskId": "%s",
                  "taskVersion": 7,
                  "stage": "工序组织",
                  "action": "卸车",
                  "areaCode": "%s",
                  "workPosition": "%s",
                  "deviceId": "%s",
                  "projectId": "%s",
                  "regionId": "%s",
                  "siteId": "%s",
                  "requestedAt": "2026-12-22T08:35:00+08:00"
                }
                """.formatted(requestId, taskId, areaCode, workPosition, deviceId, projectId, regionId, siteId);
    }

    private static String zoneSignalPayload(String eventId, String source, String taskId, int taskVersion,
                                            String areaCode, String workPosition, String operation, String effectiveAt) {
        return """
                {
                  "eventId": "%s",
                  "source": "%s",
                  "projectId": "PROJECT_B",
                  "regionId": "SHEN_TIE",
                  "siteId": "SITE-ZSB-01",
                  "taskId": "%s",
                  "taskVersion": %d,
                  "areaCode": "%s",
                  "workPosition": "%s",
                  "operation": "%s",
                  "effectiveAt": "%s"
                }
                """.formatted(eventId, source, taskId, taskVersion, areaCode, workPosition, operation, effectiveAt);
    }
}
