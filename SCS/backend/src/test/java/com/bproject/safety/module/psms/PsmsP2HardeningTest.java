package com.bproject.safety.module.psms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.config.ScsRequestActor;
import com.bproject.safety.config.SecurityInterceptor;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.FenceOperation;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitRequestInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevocationRecord;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalInput;
import com.bproject.safety.module.zone.model.ZonePresence;
import com.bproject.safety.module.zone.service.ZonePresenceService;
import com.bproject.safety.module.zone.service.ZoneStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * PSMS 独立 Review 遗留 5 项 P2 硬化专项测试（P2-1 ~ P2-5）。
 */
@DisplayName("PSMS 5 项 P2 硬化回归测试（P2-1 ~ P2-5）")
class PsmsP2HardeningTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final class MutableClock extends Clock {
        private volatile Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return SHANGHAI;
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

    private MutableClock clock;
    private PsmsIntegrationProperties props;
    private PsmsSiteCatalog catalog;
    private PsmsScopeValidator scopeValidator;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-29T02:00:00Z"));
        props = new PsmsIntegrationProperties();
        props.setEnabled(true);
        props.setProjectId("PROJECT_B");
        props.setRegionId("SHEN_TIE");
        props.setSiteId("SITE-ZSB-01");
        props.setPermitTtlSeconds(120);
        props.setSensorMaxAgeMs(30_000L);
        props.setInboundServiceToken("psms-in-token-p2-0123456789");
        props.setProcessReadToken("psms-read-token-p2-0123456789");
        props.setRevocationCallbackToken("psms-cb-token-p2-0123456789");
        catalog = new PsmsSiteCatalog();
        scopeValidator = new PsmsScopeValidator(props,
                "dts-in-token-p2-0123456789",
                "dts-read-env-p2-0123456789",
                "iam-svc-token-p2-0123456789",
                "sys-svc-token-p2-0123456789");
    }

    @AfterEach
    void tearDown() {
        ScsRequestActor.clear();
    }

    @Test
    @DisplayName("P2-1：已闭环替代的历史撤销单在 reviewValidSeconds 过期后不再阻塞同槽位续签，且禁止二次重放旧 originalPermitId")
    void supersededRevocationDoesNotBlockRenewalAfterReviewExpiryAndCannotBeReplayed() {
        ZoneStateService zoneStateService = newZoneStateService();
        FenceRepository fenceRepo = mockEffectiveFences("FENCE-REBAR-CRANE-ZONE", "FENCE-REBAR-HANDOVER");
        ZonePresenceService presenceService = mock(ZonePresenceService.class);
        when(presenceService.list()).thenReturn(List.of());
        PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, clock);
        PsmsRevocationOutboxService outbox = mock(PsmsRevocationOutboxService.class);
        PsmsPermitLedgerService ledger = new PsmsPermitLedgerService(
                props, scopeValidator, catalog, signalService, outbox, zoneStateService, presenceService, fenceRepo, clock);

        signalService.receive(new ZoneSignalInput(
                "SIG-P21-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "TL-P21-01", 1, "A1", "P01", FenceOperation.ENABLE, isoNow(), null));
        zoneStateService.apply("LOADING-A", false, null, null, "限位开关清场确认", true, true, true);

        // 1. 签发 P1 -> 撤销 P1 -> 原单复查闭环（有效期 300s）-> 签发替代许可 P2
        var p1 = ledger.requestPermit(permitInput("REQ-P21-1", "TL-P21-01", "A1", "P01", "CRANE-01", null));
        assertThat(p1.permitStatus()).isEqualTo("VALID");
        clock.advance(Duration.ofSeconds(5));
        ledger.revokePermit(p1.permitId(), new RevokePermitInput(
                "REV-P21-1", "P2-1 测试撤销", "EV-P21-1", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "安全员"));

        clock.advance(Duration.ofSeconds(5));
        zoneStateService.apply("LOADING-A", false, null, null, "复查确认无人", true, true, true);
        var review = ledger.submitOriginalOrderReview(p1.permitId(), new OriginalOrderReviewInput(
                "REVW-P21-1", "TL-P21-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全核验岗",
                isoNow(), "复核单-P21-1", 300));
        assertThat(review.reapplyAllowed()).isTrue();

        var p2 = ledger.requestPermit(permitInput("REQ-P21-2", "TL-P21-01", "A1", "P01", "CRANE-01", p1.permitId()));
        assertThat(p2.permitStatus()).isEqualTo("VALID");
        assertThat(p2.permitId()).isNotEqualTo(p1.permitId());

        // 原撤销单 P1 依然不可变，回查仍为 REVOKED
        var p1View = ledger.lookupPermit(p1.permitId(), "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01");
        assertThat(p1View.permitStatus()).isEqualTo("REVOKED");
        assertThat(p1View.revocation().eventId()).isEqualTo("REV-P21-1");

        // 2. 推进 310s：替代许可 P2 自然 EXPIRED（TTL=120s），同时旧复查（300s）也已过期
        clock.advance(Duration.ofSeconds(310));
        zoneStateService.apply("LOADING-A", false, null, null, "续签前传感刷新", true, true, true);

        // 3. 尝试二次重放已替代旧 originalPermitId=P1 -> 必须拒签 ORIGINAL_PERMIT_MISMATCH
        var replayOldOrig = ledger.requestPermit(permitInput("REQ-P21-REPLAY", "TL-P21-01", "A1", "P01", "CRANE-01", p1.permitId()));
        assertThat(replayOldOrig.permitStatus()).isEqualTo("REJECTED");
        assertThat(replayOldOrig.reasonCodes()).contains("ORIGINAL_PERMIT_MISMATCH");

        // 4. 正常续签新许可 P3（不带旧 originalPermitId）-> 不再被已闭环替代的 P1 阻塞！
        var p3 = ledger.requestPermit(permitInput("REQ-P21-3", "TL-P21-01", "A1", "P01", "CRANE-01", null));
        assertThat(p3.permitStatus()).isEqualTo("VALID");
        assertThat(p3.permitId()).isNotEqualTo(p2.permitId());

        // 5. 若 P3 再次被撤销，则新的未闭环撤销单必须正常阻断续签直至完成 P3 原单复查
        clock.advance(Duration.ofSeconds(5));
        ledger.revokePermit(p3.permitId(), new RevokePermitInput(
                "REV-P21-3", "二次撤销验证", "EV-P21-3", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "安全员"));
        zoneStateService.apply("LOADING-A", false, null, null, "二次撤销后清场", true, true, true);
        var blocked = ledger.requestPermit(permitInput("REQ-P21-4", "TL-P21-01", "A1", "P01", "CRANE-01", null));
        assertThat(blocked.permitStatus()).isEqualTo("REJECTED");
        assertThat(blocked.reasonCodes()).contains("RECOVERY_REVIEW_REQUIRED");
    }

    @Test
    @DisplayName("P2-2：撤销发件箱外呼期间 in-flight 互斥防并发重投，且入口拒绝非 ASCII/控制字符 eventId 不脏改许可状态")
    void outboxInFlightPreventsConcurrentDuplicateAndRejectsNonAsciiEventId() throws Exception {
        // Part A: 拒绝非 ASCII / 空白 / 控制字符 eventId
        assertThat(PsmsEndpointGuard.isSafeAsciiIdentifier("REV-P-20261229-001")).isTrue();
        assertThat(PsmsEndpointGuard.isSafeAsciiIdentifier("REV-中文-01")).isFalse();
        assertThat(PsmsEndpointGuard.isSafeAsciiIdentifier("REV\r\nX-Inject:1")).isFalse();
        assertThat(PsmsEndpointGuard.isSafeAsciiIdentifier("REV WITH SPACE")).isFalse();
        assertThat(PsmsEndpointGuard.isSafeAsciiIdentifier("..")).isFalse();

        ZoneStateService zoneStateService = newZoneStateService();
        FenceRepository fenceRepo = mockEffectiveFences("FENCE-REBAR-CRANE-ZONE");
        ZonePresenceService presenceService = mock(ZonePresenceService.class);
        when(presenceService.list()).thenReturn(List.of());
        PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, clock);
        PsmsRevocationOutboxService realOutbox = new PsmsRevocationOutboxService(props, mapper, clock);
        ReflectionTestUtils.setField(realOutbox, "scopeValidator", scopeValidator);
        PsmsPermitLedgerService ledger = new PsmsPermitLedgerService(
                props, scopeValidator, catalog, signalService, realOutbox, zoneStateService, presenceService, fenceRepo, clock);

        signalService.receive(new ZoneSignalInput(
                "SIG-P22-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "TL-P22-01", 1, "A1", "P01", FenceOperation.ENABLE, isoNow(), null));
        zoneStateService.apply("LOADING-A", false, null, null, "清场确认", true, true, true);
        var p1 = ledger.requestPermit(permitInput("REQ-P22-1", "TL-P22-01", "A1", "P01", "CRANE-01", null));

        // 传非 ASCII eventId 撤销 -> 400 拒绝且许可仍保持 VALID（无半截脏状态）
        assertThatThrownBy(() -> ledger.revokePermit(p1.permitId(), new RevokePermitInput(
                "REV-中文非法-01", "测试非ASCII", "EV-1", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "安全员")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ASCII");
        assertThat(ledger.lookupPermit(p1.permitId(), "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01").permitStatus())
                .isEqualTo("VALID");
        assertThat(realOutbox.listAll()).isEmpty();

        // 直接调 outbox.enqueueAndAttempt 传非 ASCII eventId 同样前置拦截
        var badRec = new RevocationRecord("REV-中文-DIRECT", "TL-P22-01", p1.permitId(), 2,
                "A1", "P01", "卸车", "撤销", "REVOKED", isoNow(), "r", "e", "op");
        assertThatThrownBy(() -> realOutbox.enqueueAndAttempt(badRec))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ASCII");

        // Part B: in-flight 互斥防止定时任务/手动 dispatchDue 在外呼进行中并发重投
        CountDownLatch enteredHandler = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        AtomicInteger callbackHits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/integrations/scs/permit-revocations", exchange -> {
            callbackHits.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var node = mapper.readTree(body);
            enteredHandler.countDown();
            try {
                releaseHandler.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            String resp = "{\"ok\":true,\"eventId\":\"" + node.path("eventId").asText()
                    + "\",\"permitId\":\"" + node.path("permitId").asText()
                    + "\",\"subsequentActionBlocked\":true}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        var pool = Executors.newFixedThreadPool(2);
        try {
            props.setAllowLoopbackHttp(true);
            props.setRevocationCallbackUrl("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/api/integrations/scs/permit-revocations");
            var validRec = new RevocationRecord("REV-INFLIGHT-01", "TL-P22-01", p1.permitId(), 2,
                    "A1", "P01", "卸车", "撤销", "REVOKED", isoNow(), "r", "e", "op");

            Future<?> first = pool.submit(() -> realOutbox.enqueueAndAttempt(validRec));
            assertThat(enteredHandler.await(3, TimeUnit.SECONDS)).isTrue();

            // 首次外呼尚在进行中，连续并发触发 dispatchDue -> 必须全部跳过，不得并发重投
            realOutbox.dispatchDue();
            realOutbox.dispatchDue();
            releaseHandler.countDown();
            first.get(5, TimeUnit.SECONDS);

            assertThat(callbackHits.get()).isEqualTo(1);
            var view = realOutbox.findByEventId("REV-INFLIGHT-01").orElseThrow();
            assertThat(view.deliveryState()).isEqualTo("ACKNOWLEDGED");
            assertThat(view.attemptCount()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("P2-3：PsmsEndpointGuard 拦截非压缩 IPv6 回环、点分 IPv4 映射回环、未指定与链路本地地址，正常放行可信内网/公网 HTTPS")
    void endpointGuardBlocksExpandedIpv6AndDottedIpv4MappedLoopback() {
        List<String> blockedUrls = List.of(
                "https://[0:0:0:0:0:0:0:1]:8443",
                "https://[0000:0000:0000:0000:0000:0000:0000:0001]:8443",
                "https://[0::1]:8443",
                "https://[::ffff:127.0.0.1]:8443",
                "https://[::ffff:127.255.0.1]:8443",
                "https://[0:0:0:0:0:ffff:127.0.0.1]:8443",
                "https://[0000:0000:0000:0000:0000:ffff:7f00:0001]:8443",
                "https://[::ffff:7f00:1]:8443",
                "https://[::127.0.0.1]:8443",
                "https://[::]:8443",
                "https://[0:0:0:0:0:0:0:0]:8443",
                "https://0.1.2.3:8443",
                "https://169.254.169.254:8443",
                "https://[fe80::1]:8443",
                "https://[::ffff:169.254.169.254]:8443"
        );
        for (String url : blockedUrls) {
            assertThatThrownBy(() -> PsmsEndpointGuard.validateProcessBaseUrl(url, false))
                    .as("processBaseUrl should reject %s", url)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PsmsEndpointGuard.validateRevocationCallbackUrl(
                    url + PsmsEndpointGuard.REVOCATION_CALLBACK_PATH, false))
                    .as("callbackUrl should reject %s", url)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // 合法内网域名 / 私网 IP / 公网 IPv6 照常放行
        assertThat(PsmsEndpointGuard.validateProcessBaseUrl("https://psms.bpoc.internal:8443", false))
                .isEqualTo("https://psms.bpoc.internal:8443");
        assertThat(PsmsEndpointGuard.validateProcessBaseUrl("https://10.24.1.10:8443", false))
                .isEqualTo("https://10.24.1.10:8443");
        assertThat(PsmsEndpointGuard.validateProcessBaseUrl("https://[2001:db8::1]:8443", false))
                .isEqualTo("https://[2001:db8::1]:8443");
    }

    @Test
    @DisplayName("P2-4：SecurityInterceptor 与 PsmsScopeValidator 前置防令牌复用口径完全一致（覆及 DTS/GY_DTS_READ/IAM/SYS/另两向 PSMS）")
    void securityInterceptorAndScopeValidatorEnforceIdenticalTokenIsolationUpfront() throws Exception {
        SecurityInterceptor interceptor = new SecurityInterceptor(
                true, "edge-key-0123456789abcdef0123456789", "",
                "jwt-secret-0123456789abcdef0123456789", "iam-test", 60,
                "", "", "scs", 3000, mapper);
        ReflectionTestUtils.setField(interceptor, "psmsIntegrationEnabled", true);
        ReflectionTestUtils.setField(interceptor, "psmsScopeValidator", scopeValidator);

        // 1. 正常独立令牌 -> 放行
        MockHttpServletRequest okReq = new MockHttpServletRequest("POST", "/api/v1/psms/zone-signals");
        okReq.addHeader("Authorization", "Bearer " + props.getInboundServiceToken());
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(okReq, okResp, new Object())).isTrue();

        // 2. 分别让 inboundServiceToken 复用以下 6 类禁止复用的令牌 -> 前置拦截器均直接 403（绝不放进 Controller/@Valid）
        List<String> forbiddenTargets = List.of(
                "dts-in-token-p2-0123456789",
                "dts-read-env-p2-0123456789",
                "iam-svc-token-p2-0123456789",
                "sys-svc-token-p2-0123456789",
                props.getProcessReadToken(),
                props.getRevocationCallbackToken());
        for (String reused : forbiddenTargets) {
            props.setInboundServiceToken(reused);
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/psms/zone-signals");
            req.addHeader("Authorization", "Bearer " + reused);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(req, resp, new Object()))
                    .as("reused token %s must be blocked at SecurityInterceptor", reused)
                    .isFalse();
            assertThat(resp.getStatus()).isEqualTo(403);
            assertThat(resp.getContentAsString()).contains("禁止复用");
        }

        // 3. 无注入 PsmsScopeValidator 的兜底静态路径同样覆盖全部 6 类令牌
        ReflectionTestUtils.setField(interceptor, "psmsScopeValidator", null);
        ReflectionTestUtils.setField(interceptor, "psmsInboundServiceToken", "iam-svc-token-p2-0123456789");
        ReflectionTestUtils.setField(interceptor, "iamServiceToken", "iam-svc-token-p2-0123456789");
        MockHttpServletRequest fallbackReq = new MockHttpServletRequest("POST", "/api/v1/psms/zone-signals");
        fallbackReq.addHeader("Authorization", "Bearer iam-svc-token-p2-0123456789");
        MockHttpServletResponse fallbackResp = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(fallbackReq, fallbackResp, new Object())).isFalse();
        assertThat(fallbackResp.getStatus()).isEqualTo(403);
        assertThat(fallbackResp.getContentAsString()).contains("IAM/SYS");
    }

    @Test
    @DisplayName("P2-5：fieldVerifiedAt 未来容差可配置（默认 10s），且 OCCUPIED 拒签与复查阻断文案完整包含车辆/缓冲区占用原因")
    void configurableFutureClockSkewAndDetailedOccupiedWording() {
        ZoneStateService zoneStateService = newZoneStateService();
        FenceRepository fenceRepo = mockEffectiveFences("FENCE-REBAR-CRANE-ZONE", "FENCE-REBAR-HANDOVER");
        ZonePresenceService presenceService = mock(ZonePresenceService.class);
        when(presenceService.list()).thenReturn(List.of());
        PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, clock);
        PsmsRevocationOutboxService outbox = mock(PsmsRevocationOutboxService.class);
        PsmsPermitLedgerService ledger = new PsmsPermitLedgerService(
                props, scopeValidator, catalog, signalService, outbox, zoneStateService, presenceService, fenceRepo, clock);

        signalService.receive(new ZoneSignalInput(
                "SIG-P25-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "TL-P25-01", 1, "A1", "P01", FenceOperation.ENABLE, isoNow(), null));

        // 1. 车辆占用 + 缓冲区人数占用 -> requestPermit 的 condition 与 reasons 均明确列出车辆和缓冲区具体字段
        when(presenceService.list()).thenReturn(List.of(
                ZonePresence.fence("FENCE-REBAR-CRANE-ZONE", "龙门吊区", 0, 2, "已生效")));
        zoneStateService.apply("LOADING-A", false, true, null, "检测到车辆入场", true, true, true);
        var occResp = ledger.requestPermit(permitInput("REQ-P25-OCC", "TL-P25-01", "A1", "P01", "CRANE-01", null));
        assertThat(occResp.permitStatus()).isEqualTo("REJECTED");
        assertThat(occResp.reasonCodes()).contains("ZONE_OCCUPIED");
        String occConditionDetail = occResp.conditions().stream()
                .filter(c -> "AUTHORITATIVE_CLEARANCE".equals(c.key()))
                .findFirst().orElseThrow().detail();
        assertThat(occConditionDetail)
                .contains("缓冲区人数=2")
                .contains("缓冲区人员占用")
                .contains("vehiclePresent=true")
                .contains("车辆占用");
        assertThat(occResp.reasons().get(0))
                .contains("缓冲区人数=2")
                .contains("vehiclePresent=true")
                .contains("车辆占用");

        // 2. 清场签发并撤销，用于测试复查阶段的 OCCUPIED 文案与可配置未来时钟容差
        when(presenceService.list()).thenReturn(List.of());
        zoneStateService.apply("LOADING-A", false, null, null, "清场确认", true, true, true);
        var issued = ledger.requestPermit(permitInput("REQ-P25-OK", "TL-P25-01", "A1", "P01", "CRANE-01", null));
        clock.advance(Duration.ofSeconds(5));
        ledger.revokePermit(issued.permitId(), new RevokePermitInput(
                "REV-P25-1", "P2-5 复查验证", "EV-P25-1", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "安全员"));

        clock.advance(Duration.ofSeconds(5));
        // 复查时车辆占用 -> OBSERVED_OCCUPANCY condition 也必须包含具体车辆/缓冲区字段
        zoneStateService.apply("LOADING-A", false, true, null, "复查时车辆未撤离", true, true, true);
        var occReview = ledger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                "REVW-P25-OCC", "TL-P25-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全核验岗",
                isoNow(), "复核单-P25-OCC", 300));
        assertThat(occReview.reviewStatus()).isEqualTo("REJECTED_OCCUPANCY_PRESENT");
        String revOccDetail = occReview.continuousConditions().stream()
                .filter(c -> "OBSERVED_OCCUPANCY".equals(c.key()))
                .findFirst().orElseThrow().detail();
        assertThat(revOccDetail)
                .contains("vehiclePresent=true")
                .contains("车辆占用")
                .contains("缓冲区人数=0");

        // 3. fieldVerifiedAt 未来时钟容差：默认 10s 拒绝 +25s；配置为 60s 后 +25s 通过，+65s 仍拒绝
        zoneStateService.apply("LOADING-A", false, null, null, "复查清场完成", true, true, true);
        assertThat(props.getFieldVerifiedFutureSkewSeconds()).isEqualTo(10L);
        String future25s = OffsetDateTime.ofInstant(clock.instant().plusSeconds(25), SHANGHAI).toString();
        var rejectedAtDefault = ledger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                "REVW-P25-SKEW-DEF", "TL-P25-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全核验岗",
                future25s, "复核单-P25-SKEW1", 300));
        assertThat(rejectedAtDefault.reapplyAllowed()).isFalse();
        assertThat(rejectedAtDefault.blockingReasons()).contains("FIELD_VERIFIED_AT_IN_FUTURE");

        props.setFieldVerifiedFutureSkewSeconds(60L);
        var passedAt60s = ledger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                "REVW-P25-SKEW-60", "TL-P25-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全核验岗",
                future25s, "复核单-P25-SKEW2", 300));
        assertThat(passedAt60s.reapplyAllowed()).isTrue();
        assertThat(passedAt60s.reviewStatus()).isEqualTo("CLOSED_READY_FOR_REAPPLY");

        String future65s = OffsetDateTime.ofInstant(clock.instant().plusSeconds(65), SHANGHAI).toString();
        var rejectedAt65s = ledger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                "REVW-P25-SKEW-65", "TL-P25-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全核验岗",
                future65s, "复核单-P25-SKEW3", 300));
        assertThat(rejectedAt65s.reapplyAllowed()).isFalse();
        assertThat(rejectedAt65s.blockingReasons()).contains("FIELD_VERIFIED_AT_IN_FUTURE");
    }

    private ZoneStateService newZoneStateService() {
        return new ZoneStateService(
                new DomainLivePublisher(new WebSocketSessionRegistry(), mapper, clock, new LiveEventGate()),
                clock);
    }

    private static FenceRepository mockEffectiveFences(String... fenceIds) {
        FenceRepository repo = mock(FenceRepository.class);
        List<DemoFence> fences = java.util.Arrays.stream(fenceIds).map(id -> {
            DemoFence f = new DemoFence();
            f.id = id;
            f.statusCode = FenceStatuses.EFFECTIVE;
            return f;
        }).toList();
        when(repo.findAll()).thenReturn(fences);
        return repo;
    }

    private PermitRequestInput permitInput(String requestId, String taskId, String areaCode,
                                           String workPosition, String deviceId, String originalPermitId) {
        return new PermitRequestInput(
                requestId, taskId, 1, "工序组织", "卸车",
                areaCode, workPosition, deviceId,
                "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                isoNow(), originalPermitId);
    }

    private String isoNow() {
        return OffsetDateTime.ofInstant(clock.instant(), SHANGHAI).toString();
    }
}
