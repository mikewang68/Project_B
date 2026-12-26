package com.bproject.safety.module.wms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.config.JwtVerifier;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsLocalPolicy;
import com.bproject.safety.config.ScsRoutePermissions;
import com.bproject.safety.module.wms.WmsDtos.Direction;
import com.bproject.safety.module.wms.WmsDtos.HttpReadOutcome;
import com.bproject.safety.module.wms.WmsDtos.SiloCheckKind;
import com.bproject.safety.module.wms.WmsDtos.SiloQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.SteelQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.VerdictDecision;
import com.bproject.safety.module.wms.WmsDtos.WmsEvidenceVerdict;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@DisplayName("第四阶段 R4 WMS 正式只读接口客户端与判定器全场景单测")
class WmsR4ReadOnlyClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant FIXED_NOW = Instant.parse("2026-12-26T12:00:00.000Z");

    private String testSecret;
    private HttpServer server;
    private AtomicReference<HandlerSpec> nextHandler;
    private AtomicInteger requestCount;
    private AtomicReference<CapturedRequest> lastRequest;
    private MutableClock clock;
    private WmsIntegrationProperties props;
    private WmsEvidenceService service;

    private record CapturedRequest(
            String method,
            String path,
            Map<String, String> query,
            String authorization,
            String traceId,
            String cacheControl) {
    }

    private record HandlerSpec(
            int status,
            String body,
            String echoTraceOverride,
            boolean omitEchoTrace,
            long delayMs,
            String redirectLocation,
            List<String> extraEchoTraces) {
        HandlerSpec(int status, String body, String echoTraceOverride,
                    boolean omitEchoTrace, long delayMs, String redirectLocation) {
            this(status, body, echoTraceOverride, omitEchoTrace, delayMs, redirectLocation, List.of());
        }

        static HandlerSpec json200(ObjectNode node) {
            return new HandlerSpec(200, node.toString(), null, false, 0L, null, List.of());
        }

        static HandlerSpec error(int status, String code) {
            String body = code == null ? "" : "{\"code\":\"" + code + "\"}";
            return new HandlerSpec(status, body, null, false, 0L, null, List.of());
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void set(Instant instant) {
            this.current = instant;
        }

        void plusMillis(long ms) {
            this.current = this.current.plusMillis(ms);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return Clock.fixed(current, zone);
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        byte[] raw = new byte[36];
        new SecureRandom().nextBytes(raw);
        testSecret = Base64.getEncoder().encodeToString(raw);
        clock = new MutableClock(FIXED_NOW);
        nextHandler = new AtomicReference<>();
        requestCount = new AtomicInteger();
        lastRequest = new AtomicReference<>();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/wms/", this::handle);
        server.start();

        props = new WmsIntegrationProperties();
        props.setEnabled(true);
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setJwtSecret(testSecret);
        props.setJwtIssuer("scs");
        props.setJwtSubject("svc-scs");
        props.setJwtAudience("wms");
        props.setJwtScope("wms:scs:read");
        props.setJwtTtlSeconds(120);
        props.setTimeoutMs(1000);
        rebuildService();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        if (server != null) {
            server.stop(0);
        }
    }

    private void rebuildService() {
        WmsReadOnlyClient client = new WmsReadOnlyClient(props, MAPPER, clock);
        WmsEvidenceEvaluator evaluator = new WmsEvidenceEvaluator(props, clock);
        service = new WmsEvidenceService(props, client, evaluator);
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String trace = exchange.getRequestHeaders().getFirst("X-Trace-Id");
        lastRequest.set(new CapturedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                query,
                exchange.getRequestHeaders().getFirst("Authorization"),
                trace,
                exchange.getRequestHeaders().getFirst("Cache-Control")));
        HandlerSpec spec = nextHandler.get();
        if (spec == null) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        if (spec.delayMs() > 0) {
            try {
                Thread.sleep(spec.delayMs());
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (!spec.omitEchoTrace()) {
            String echo = spec.echoTraceOverride() != null ? spec.echoTraceOverride() : trace;
            if (echo != null) {
                exchange.getResponseHeaders().add("X-Trace-Id", echo);
            }
            if (spec.extraEchoTraces() != null) {
                for (String extra : spec.extraEchoTraces()) {
                    exchange.getResponseHeaders().add("X-Trace-Id", "__ECHO_SELF__".equals(extra) ? trace : extra);
                }
            }
        }
        if (spec.redirectLocation() != null) {
            exchange.getResponseHeaders().set("Location", spec.redirectLocation());
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = spec.body() == null ? new byte[0] : spec.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(spec.status(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            String k = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
            String v = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
            map.put(k, v);
        }
        return map;
    }

    // ==================== 1. JWT 签发、配置校验与 fail-closed ====================

    @Test
    @DisplayName("1. 短效 HS256 JWT 包含 iss=scs/sub=svc-scs/aud=wms/scope=wms:scs:read 且真实 UTC TTL<=120s")
    void jwtSigningAndClaimsConformToR4() {
        WmsServiceJwtSigner signer = new WmsServiceJwtSigner(MAPPER, Clock.systemUTC());
        String token = signer.sign(props);
        JwtVerifier verifier = new JwtVerifier(testSecret, "scs", 0, MAPPER, Set.of("HS256"), null, null);
        JsonNode claims = verifier.verify(token);

        assertThat(claims.path("iss").asText()).isEqualTo("scs");
        assertThat(claims.path("sub").asText()).isEqualTo("svc-scs");
        assertThat(claims.path("aud").isTextual()).isTrue();
        assertThat(claims.path("aud").asText()).isEqualTo("wms");
        assertThat(claims.path("scope").asText()).isEqualTo("wms:scs:read");
        long iat = claims.path("iat").asLong();
        long exp = claims.path("exp").asLong();
        assertThat(exp - iat).isEqualTo(120L);
        assertThat(Math.abs(Instant.now().getEpochSecond() - iat)).isLessThanOrEqualTo(5L);
    }

    @Test
    @DisplayName("2. 短密钥(<32B)、超长 TTL(>120s)、未启用态均 fail-closed 且零外呼")
    void failClosedWhenDisabledOrMisconfigured() {
        props.setEnabled(false);
        rebuildService();
        WmsEvidenceVerdict disabledVerdict = service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03"));
        assertThat(disabledVerdict.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(disabledVerdict.reasonCode()).isEqualTo("WMS_NOT_CONFIGURED");
        assertThat(disabledVerdict.permitIssued()).isFalse();
        assertThat(disabledVerdict.callbackSent()).isFalse();
        assertThat(disabledVerdict.deviceActionDispatched()).isFalse();
        assertThat(requestCount.get()).isZero();
        assertThat(service.status().configured()).isFalse();
        assertThat(service.status().readOnly()).isTrue();

        props.setEnabled(true);
        props.setJwtSecret("too-short-secret-under-32-bytes");
        rebuildService();
        WmsEvidenceVerdict shortKey = service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03"));
        assertThat(shortKey.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(shortKey.reasonCode()).isEqualTo("WMS_CONFIG_INVALID");
        assertThat(requestCount.get()).isZero();

        props.setJwtSecret(testSecret);
        props.setJwtTtlSeconds(121);
        rebuildService();
        WmsEvidenceVerdict badTtl = service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03"));
        assertThat(badTtl.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(badTtl.reasonCode()).isEqualTo("WMS_CONFIG_INVALID");
        assertThat(requestCount.get()).isZero();
    }

    @Test
    @DisplayName("3. 非回环集群内网与 HTTPS 源合法，含账号口令/查询串地址被拒")
    void acceptsClusterOriginAndRejectsUnsafeUrls() {
        assertThat(WmsReadOnlyClient.parseBaseUri("http://wms.bpoc-cloud.svc.cluster.local:18090").getHost())
                .isEqualTo("wms.bpoc-cloud.svc.cluster.local");
        assertThat(WmsReadOnlyClient.parseBaseUri("https://wms.bpoc.internal").getScheme()).isEqualTo("https");
        assertThatThrownBy(() -> WmsReadOnlyClient.parseBaseUri("http://user:pass@wms.bpoc.internal"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WmsReadOnlyClient.parseBaseUri("ftp://wms.bpoc.internal"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ==================== 2. 钢材入库与出库（R4 §2） ====================

    @Test
    @DisplayName("4. 钢材入库正常（无 available_for_picking，无 task_revision，独立 Trace-Id 回显）-> PASS")
    void steelInboundNormalWithoutPickableFieldPasses() {
        ObjectNode body = steelBody("T1", "INBOUND", "SP-07", "07-03", FIXED_NOW, 101);
        body.remove("available_for_picking");
        nextHandler.set(HandlerSpec.json200(body));

        WmsEvidenceVerdict v = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T1", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "B", "L2", new BigDecimal("2000"), null, "trace-r4-steel-in-01"));

        assertThat(v.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(v.reasonCode()).isNull();
        assertThat(v.httpStatus()).isEqualTo(200);
        assertThat(v.traceId()).isEqualTo("trace-r4-steel-in-01");
        assertThat(v.echoedTraceId()).isEqualTo("trace-r4-steel-in-01");
        assertThat(v.permitIssued()).isFalse();
        assertThat(v.callbackSent()).isFalse();
        assertThat(v.deviceActionDispatched()).isFalse();

        CapturedRequest req = lastRequest.get();
        assertThat(req.method()).isEqualTo("GET");
        assertThat(req.cacheControl()).isEqualTo("no-store");
        assertThat(req.authorization()).startsWith("Bearer ");
        assertThat(req.query()).containsOnlyKeys("project_id", "site_id", "task_id", "direction", "span_code", "location_code");
        assertThat(req.query()).doesNotContainKey("task_revision");
    }

    @Test
    @DisplayName("5. 钢材出库正常（available_for_picking=true）与不可拣选/缺失布尔字段")
    void steelOutboundPickableCases() {
        nextHandler.set(HandlerSpec.json200(steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101)));
        assertThat(service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03")).decision())
                .isEqualTo(VerdictDecision.PASS);

        ObjectNode notPickable = steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 102);
        notPickable.put("available_for_picking", false);
        nextHandler.set(HandlerSpec.json200(notPickable));
        WmsEvidenceVerdict v1 = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(v1.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(v1.reasonCode()).isEqualTo("WMS_STEEL_NOT_PICKABLE");

        ObjectNode missingPickable = steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 103);
        missingPickable.remove("available_for_picking");
        nextHandler.set(HandlerSpec.json200(missingPickable));
        WmsEvidenceVerdict v2 = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(v2.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(v2.reasonCode()).isEqualTo("WMS_INVALID_RESPONSE");
    }

    @Test
    @DisplayName("6. 钢材 3000ms 时效边界（3000ms PASS / 3001ms STALE / 未来时间 INVALID）与质量 STALE/UNCERTAIN")
    void steelFreshnessBoundaryAndQuality() {
        // 恰好 3000ms -> PASS
        nextHandler.set(HandlerSpec.json200(steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW.minusMillis(3000), 101)));
        assertThat(service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03")).decision())
                .isEqualTo(VerdictDecision.PASS);

        // 3001ms -> UNKNOWN / WMS_STEEL_STALE
        nextHandler.set(HandlerSpec.json200(steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW.minusMillis(3001), 102)));
        WmsEvidenceVerdict stale = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(stale.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(stale.reasonCode()).isEqualTo("WMS_STEEL_STALE");

        // quality_code=UNCERTAIN -> UNKNOWN / WMS_QUALITY_UNCERTAIN
        ObjectNode uncertainBody = steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 103);
        uncertainBody.put("quality_code", "UNCERTAIN");
        nextHandler.set(HandlerSpec.json200(uncertainBody));
        WmsEvidenceVerdict unc = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(unc.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(unc.reasonCode()).isEqualTo("WMS_QUALITY_UNCERTAIN");

        // ts_event 晚于当前 UTC -> UNKNOWN / WMS_SAMPLE_TIME_INVALID
        nextHandler.set(HandlerSpec.json200(steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW.plusMillis(1), 104)));
        WmsEvidenceVerdict future = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(future.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(future.reasonCode()).isEqualTo("WMS_SAMPLE_TIME_INVALID");
    }

    @Test
    @DisplayName("7. 钢材锁过期(EXPIRED)、承重不足、缺失承重字段不按0、07-11转接位拦截与整跨隔离解除复核")
    void steelLockBearingTransferAndIsolationLifecycle() {
        // 07-11 转接位禁止作为存储位查询
        WmsEvidenceVerdict transfer = service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-11"));
        assertThat(transfer.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(transfer.reasonCode()).isEqualTo("WMS_TRANSFER_LOCATION_NOT_STORABLE");
        assertThat(requestCount.get()).isZero();

        // 锁状态 EXPIRED -> FAIL / WMS_STEEL_LOCK_INVALID
        ObjectNode expiredLock = steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101);
        ((ObjectNode) expiredLock.path("lock")).put("status", "EXPIRED");
        nextHandler.set(HandlerSpec.json200(expiredLock));
        WmsEvidenceVerdict expV = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(expV.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(expV.reasonCode()).isEqualTo("WMS_STEEL_LOCK_INVALID");

        // 缺失 remaining_bearing_kg 绝不按 0 -> UNKNOWN / WMS_INVALID_RESPONSE
        ObjectNode missingBearing = steelBody("T1", "INBOUND", "SP-07", "07-03", FIXED_NOW, 102);
        missingBearing.remove("remaining_bearing_kg");
        nextHandler.set(HandlerSpec.json200(missingBearing));
        WmsEvidenceVerdict mb = service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03"));
        assertThat(mb.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(mb.reasonCode()).isEqualTo("WMS_INVALID_RESPONSE");

        // 剩余承重不足 -> FAIL / WMS_BEARING_LIMIT
        ObjectNode lowBearing = steelBody("T1", "INBOUND", "SP-07", "07-03", FIXED_NOW, 103);
        lowBearing.put("remaining_bearing_kg", 1500);
        nextHandler.set(HandlerSpec.json200(lowBearing));
        WmsEvidenceVerdict lb = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T1", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, new BigDecimal("2000"), null, null));
        assertThat(lb.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(lb.reasonCode()).isEqualTo("WMS_BEARING_LIMIT");

        // 隔离生效 -> 同跨另一货位也受隔离 -> 无清场/无版次递增拦截 -> 版本递增+晚于隔离时刻清场放行 -> 版本回退拦截
        ObjectNode iso = steelBody("T1", "INBOUND", "SP-07", "07-03", FIXED_NOW, 104);
        iso.put("isolation_active", true);
        nextHandler.set(HandlerSpec.json200(iso));
        assertThat(service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03")).reasonCode())
                .isEqualTo("WMS_SPAN_ISOLATED");

        nextHandler.set(HandlerSpec.json200(steelBody("T1-OTHER", "INBOUND", "SP-07", "07-04", FIXED_NOW, 200)));
        assertThat(service.checkSteelLocation(steelReq("T1-OTHER", Direction.INBOUND, "SP-07", "07-04")).reasonCode())
                .isEqualTo("WMS_SPAN_ISOLATED");

        clock.plusMillis(500);
        nextHandler.set(HandlerSpec.json200(steelBody("T1", "INBOUND", "SP-07", "07-03", clock.instant(), 104)));
        assertThat(service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03")).reasonCode())
                .isEqualTo("WMS_SPAN_ISOLATION_RELEASE_PENDING");

        nextHandler.set(HandlerSpec.json200(steelBody("T1", "INBOUND", "SP-07", "07-03", clock.instant(), 105)));
        WmsEvidenceVerdict released = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T1", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, FIXED_NOW.plusMillis(200), null));
        assertThat(released.decision()).isEqualTo(VerdictDecision.PASS);

        nextHandler.set(HandlerSpec.json200(steelBody("T1", "INBOUND", "SP-07", "07-03", clock.instant(), 104)));
        assertThat(service.checkSteelLocation(steelReq("T1", Direction.INBOUND, "SP-07", "07-03")).reasonCode())
                .isEqualTo("WMS_STOCK_VERSION_REGRESSED");
    }

    // ==================== 3. 筒仓进料、出库、皮重先到与复磅（R4 §3） ====================

    @Test
    @DisplayName("8. 筒仓入库正常(7800kg 匹配)、数量错配、5000ms/5001ms 料位边界与方向冲突")
    void siloInboundQuantityFreshnessAndConflict() {
        nextHandler.set(HandlerSpec.json200(siloInboundBody("T3", "S02", FIXED_NOW.minusMillis(5000), 7800)));
        WmsEvidenceVerdict ok = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T3", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, new BigDecimal("7800"), null, null, null, null, null, null, null));
        assertThat(ok.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(lastRequest.get().query()).containsOnlyKeys("project_id", "site_id", "task_id", "direction", "silo_id");

        // 5001ms -> WMS_LEVEL_STALE
        nextHandler.set(HandlerSpec.json200(siloInboundBody("T3", "S02", FIXED_NOW.minusMillis(5001), 7800)));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_LEVEL_STALE");

        // 数量错配 -> WMS_INCOMING_QUANTITY_MISMATCH
        nextHandler.set(HandlerSpec.json200(siloInboundBody("T3", "S02", FIXED_NOW, 12000)));
        WmsEvidenceVerdict mismatch = service.checkSiloMetering(siloInReq("T3", "S02", 7800));
        assertThat(mismatch.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(mismatch.reasonCode()).isEqualTo("WMS_INCOMING_QUANTITY_MISMATCH");

        // 缺失 incoming_expected_kg 不按 0 处理 -> UNKNOWN / WMS_INVALID_RESPONSE
        ObjectNode missingIncoming = siloInboundBody("T3", "S02", FIXED_NOW, 7800);
        missingIncoming.remove("incoming_expected_kg");
        nextHandler.set(HandlerSpec.json200(missingIncoming));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_INVALID_RESPONSE");

        // 底部发料中 -> FAIL / WMS_SILO_DIRECTION_CONFLICT
        ObjectNode conflict = siloInboundBody("T3", "S02", FIXED_NOW, 7800);
        conflict.put("bottom_discharge_state", "ACTIVE");
        nextHandler.set(HandlerSpec.json200(conflict));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_SILO_DIRECTION_CONFLICT");

        // 入库误传车辆参数 -> 本地拦截 WMS_INVALID_QUERY
        int before = requestCount.get();
        WmsEvidenceVerdict badVeh = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T3", Direction.INBOUND, "S02", "V", "TRIP",
                SiloCheckKind.INBOUND, null, null, null, null, null, null, null, null));
        assertThat(badVeh.reasonCode()).isEqualTo("WMS_INVALID_QUERY");
        assertThat(requestCount.get()).isEqualTo(before);
    }

    @Test
    @DisplayName("9. 筒仓出库：皮重先到省略实装/称重时间(不按0)、无有效皮/毛重票、1000ms边界与±60kg复磅容差")
    void siloOutboundTareFirstMissingTicketsFreshnessAndReweighTolerance() {
        // 场景 A：皮重先到且无实装采样（meter_valid=false, weight_quality_code=UNCERTAIN，省略 loaded_qty_kg/weight_ts_event/gross_*）
        ObjectNode tareFirst = siloOutboundBase("T4", "S03", "V", "TRIP", FIXED_NOW);
        tareFirst.put("meter_valid", false);
        tareFirst.put("weight_quality_code", "UNCERTAIN");
        tareFirst.put("tare_ticket_id", "tare");
        tareFirst.put("tare_weight_kg", 12500);
        tareFirst.put("tare_ts_event", FIXED_NOW.minusSeconds(300).toString());
        tareFirst.put("tare_quality_code", "GOOD");
        tareFirst.put("gross_quality_code", "UNCERTAIN");
        nextHandler.set(HandlerSpec.json200(tareFirst));

        // 锁仓/预订阶段只需料位与账面库存 -> PASS（兼容无 incoming_expected_kg 且省略称重字段）
        WmsEvidenceVerdict booking = service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.OUTBOUND_BOOKING));
        assertThat(booking.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(lastRequest.get().query()).containsOnlyKeys(
                "project_id", "site_id", "task_id", "direction", "silo_id", "vehicle_id", "vehicle_trip_id");

        // 装车核表阶段遇到皮重先到缺实装 -> UNKNOWN / WMS_WEIGHT_QUALITY_UNCERTAIN（绝不按 0 放行）
        WmsEvidenceVerdict loadingBeforeSample = service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.LOADING));
        assertThat(loadingBeforeSample.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(loadingBeforeSample.reasonCode()).isEqualTo("WMS_WEIGHT_QUALITY_UNCERTAIN");

        // 场景 B：无有效皮重票（tare_quality_code=UNCERTAIN，省略 tare_ticket_id/tare_weight_kg/tare_ts_event）
        ObjectNode noTare = siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW, 12040);
        noTare.remove(List.of("tare_ticket_id", "tare_weight_kg", "tare_ts_event"));
        noTare.put("tare_quality_code", "UNCERTAIN");
        nextHandler.set(HandlerSpec.json200(noTare));
        WmsEvidenceVerdict noTareV = service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.LOADING));
        assertThat(noTareV.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(noTareV.reasonCode()).isEqualTo("WMS_WEIGHT_QUALITY_UNCERTAIN");

        // 场景 C：称重 1000ms 边界 PASS，1001ms 边界 WMS_WEIGHT_STALE
        nextHandler.set(HandlerSpec.json200(siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW.minusMillis(1000), 12000)));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.LOADING)).decision())
                .isEqualTo(VerdictDecision.PASS);

        nextHandler.set(HandlerSpec.json200(siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW.minusMillis(1001), 12000)));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.LOADING)).reasonCode())
                .isEqualTo("WMS_WEIGHT_STALE");

        // 场景 D：无有效毛重票（gross_quality_code=UNCERTAIN，省略 gross_* 与 vehicle_net_kg）-> UNKNOWN / WMS_WEIGHT_EVIDENCE_MISSING
        ObjectNode noGross = siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW, 12040);
        noGross.put("gross_quality_code", "UNCERTAIN");
        nextHandler.set(HandlerSpec.json200(noGross));
        WmsEvidenceVerdict noGrossV = service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.REWEIGH));
        assertThat(noGrossV.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(noGrossV.reasonCode()).isEqualTo("WMS_WEIGHT_EVIDENCE_MISSING");

        // 场景 E：R4 复磅示例（loaded=12040, tare=12500, gross=24520, net=12020，差 20kg <= 60kg）-> PASS
        nextHandler.set(HandlerSpec.json200(siloOutboundReweigh("T4", "S03", "V", "TRIP", FIXED_NOW, 12040, 24520, 12020)));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.REWEIGH)).decision())
                .isEqualTo(VerdictDecision.PASS);

        // 场景 F：复磅 ±60kg 边界（差 60kg PASS / 差 61kg FAIL）
        nextHandler.set(HandlerSpec.json200(siloOutboundReweigh("T4", "S03", "V", "TRIP", FIXED_NOW, 12000, 24560, 12060)));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.REWEIGH)).decision())
                .isEqualTo(VerdictDecision.PASS);

        nextHandler.set(HandlerSpec.json200(siloOutboundReweigh("T4", "S03", "V", "TRIP", FIXED_NOW, 12000, 24561, 12061)));
        WmsEvidenceVerdict overTol = service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.REWEIGH));
        assertThat(overTol.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(overTol.reasonCode()).isEqualTo("WMS_REWEIGH_MISMATCH");

        // 场景 G：出库缺少车辆参数 -> 本地拦截 WMS_INVALID_QUERY
        int before = requestCount.get();
        WmsEvidenceVerdict missingVeh = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T4", Direction.OUTBOUND, "S03", null, "TRIP",
                SiloCheckKind.OUTBOUND_BOOKING, null, null, null, null, null, null, null, null));
        assertThat(missingVeh.reasonCode()).isEqualTo("WMS_INVALID_QUERY");
        assertThat(requestCount.get()).isEqualTo(before);
    }

    @Test
    @DisplayName("9b. 筒仓细分异常：缺失实装量不按0、毛皮差不符、停用/冻结/维保/未知流态、容量/库存不足与装车量错配")
    void siloAdditionalEdgeAndErrorScenarios() {
        // 缺失 loaded_qty_kg（即使 meter_valid=true 且 quality=GOOD）绝不按 0 -> WMS_WEIGHT_EVIDENCE_MISSING
        ObjectNode missingLoaded = siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW, 12000);
        missingLoaded.remove("loaded_qty_kg");
        nextHandler.set(HandlerSpec.json200(missingLoaded));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.LOADING)).reasonCode())
                .isEqualTo("WMS_WEIGHT_EVIDENCE_MISSING");

        // 毛重 - 皮重 != 净重 -> FAIL / WMS_REWEIGH_MISMATCH
        nextHandler.set(HandlerSpec.json200(siloOutboundReweigh("T4", "S03", "V", "TRIP", FIXED_NOW, 12000, 24520, 12000)));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.REWEIGH)).reasonCode())
                .isEqualTo("WMS_REWEIGH_MISMATCH");

        // 现场实装量与 WMS loaded_qty_kg 不一致 -> FAIL / WMS_LOADING_QUANTITY_MISMATCH
        nextHandler.set(HandlerSpec.json200(siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW, 12040)));
        WmsEvidenceVerdict loadDiff = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T4", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.LOADING, null, BigDecimal.valueOf(12000), "tare", BigDecimal.valueOf(12500),
                BigDecimal.valueOf(11500), null, null, null));
        assertThat(loadDiff.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(loadDiff.reasonCode()).isEqualTo("WMS_LOADING_QUANTITY_MISMATCH");

        // 皮重票号不符 -> FAIL / WMS_WEIGHT_TICKET_MISMATCH
        nextHandler.set(HandlerSpec.json200(siloOutboundLoading("T4", "S03", "V", "TRIP", FIXED_NOW, 12000)));
        WmsEvidenceVerdict tareMismatch = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T4", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.LOADING, null, BigDecimal.valueOf(12000), "other-tare", BigDecimal.valueOf(12500),
                null, null, null, null));
        assertThat(tareMismatch.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(tareMismatch.reasonCode()).isEqualTo("WMS_WEIGHT_TICKET_MISMATCH");

        // 停用 / 冻结 / 维保 / 未知流态
        ObjectNode disabled = siloInboundBody("T3", "S02", FIXED_NOW, 7800).put("silo_enabled", false);
        nextHandler.set(HandlerSpec.json200(disabled));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_SILO_DISABLED");

        ObjectNode frozen = siloInboundBody("T3", "S02", FIXED_NOW, 7800).put("stock_frozen", true);
        nextHandler.set(HandlerSpec.json200(frozen));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_SILO_ISOLATED");

        ObjectNode maint = siloInboundBody("T3", "S02", FIXED_NOW, 7800).put("maintenance_active", true);
        nextHandler.set(HandlerSpec.json200(maint));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_SILO_ISOLATED");

        ObjectNode badFlow = siloInboundBody("T3", "S02", FIXED_NOW, 7800).put("top_feed_state", "UNKNOWN");
        nextHandler.set(HandlerSpec.json200(badFlow));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode()).isEqualTo("WMS_FLOW_UNKNOWN");

        // 满仓/余量不足 & 出库库存不足 & 顶部进料中禁止出库
        ObjectNode full = siloInboundBody("T3", "S02", FIXED_NOW, 7800).put("level_pct", 100).put("available_capacity_kg", 0);
        nextHandler.set(HandlerSpec.json200(full));
        assertThat(service.checkSiloMetering(siloInReq("T3", "S02", 7800)).reasonCode())
                .isEqualTo("WMS_SILO_CAPACITY_INSUFFICIENT");

        ObjectNode lowStock = siloOutboundBase("T4", "S03", "V", "TRIP", FIXED_NOW).put("book_inventory_kg", 8000);
        nextHandler.set(HandlerSpec.json200(lowStock));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.OUTBOUND_BOOKING)).reasonCode())
                .isEqualTo("WMS_INVENTORY_INSUFFICIENT");

        ObjectNode topActive = siloOutboundBase("T4", "S03", "V", "TRIP", FIXED_NOW).put("top_feed_state", "ACTIVE");
        nextHandler.set(HandlerSpec.json200(topActive));
        assertThat(service.checkSiloMetering(siloOutReq("T4", "S03", "V", "TRIP", SiloCheckKind.OUTBOUND_BOOKING)).reasonCode())
                .isEqualTo("WMS_SILO_DIRECTION_CONFLICT");
    }

    // ==================== 4. HTTP 400/401/403/404/405/503、Trace-Id、超时与响应上限 ====================

    @Test
    @DisplayName("10. HTTP 400/401/403/404/405/503 精确解析上游 code 并保持 fail-closed")
    void httpErrorsAndCodeExtraction() {
        Map<Integer, String[]> cases = new LinkedHashMap<>();
        cases.put(400, new String[]{"SCS_INVALID_QUERY", "WMS_BAD_REQUEST"});
        cases.put(401, new String[]{"SCS_UNAUTHENTICATED", "WMS_UNAUTHENTICATED"});
        cases.put(403, new String[]{"SCS_SCOPE_DENIED", "WMS_SCOPE_DENIED"});
        cases.put(404, new String[]{"SCS_TASK_LOCATION_NOT_FOUND", "WMS_RESOURCE_NOT_FOUND"});
        cases.put(405, new String[]{"SCS_READ_ONLY", "WMS_METHOD_NOT_ALLOWED"});
        cases.put(503, new String[]{"SCS_EVIDENCE_UNAVAILABLE", "WMS_EVIDENCE_UNAVAILABLE"});

        for (Map.Entry<Integer, String[]> e : cases.entrySet()) {
            nextHandler.set(HandlerSpec.error(e.getKey(), e.getValue()[0]));
            WmsEvidenceVerdict v = service.checkSteelLocation(steelReq("T-ERR-" + e.getKey(), Direction.INBOUND, "SP-07", "07-03"));
            assertThat(v.decision()).isEqualTo(VerdictDecision.UNKNOWN);
            assertThat(v.httpStatus()).isEqualTo(e.getKey());
            assertThat(v.upstreamCode()).isEqualTo(e.getValue()[0]);
            assertThat(v.reasonCode()).isEqualTo(e.getValue()[1]);
            assertThat(v.permitIssued()).isFalse();
        }
    }

    @Test
    @DisplayName("11. Trace-Id 回显不符、重定向拒绝、64KB 响应上限、端到端超时与作用域回显错配")
    void transportHardeningChecks() {
        // Trace-Id 回显不符
        nextHandler.set(new HandlerSpec(200, steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101).toString(),
                "wrong-echo-trace", false, 0L, null));
        WmsEvidenceVerdict badTrace = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(badTrace.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(badTrace.reasonCode()).isEqualTo("WMS_TRACE_MISMATCH");

        // 重定向不跟随（HTTP 302）
        nextHandler.set(new HandlerSpec(302, "", null, false, 0L, "http://127.0.0.1:9999/hijack"));
        WmsEvidenceVerdict redir = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(redir.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(redir.httpStatus()).isEqualTo(302);

        // 响应超过 64KB
        String oversized = "{\"pad\":\"" + "x".repeat(70 * 1024) + "\"}";
        nextHandler.set(new HandlerSpec(200, oversized, null, false, 0L, null));
        WmsEvidenceVerdict big = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(big.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(big.reasonCode()).isEqualTo("WMS_RESPONSE_TOO_LARGE");

        // 作用域字段回显错配
        ObjectNode wrongTask = steelBody("OTHER-TASK", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101);
        nextHandler.set(HandlerSpec.json200(wrongTask));
        WmsEvidenceVerdict scopeMismatch = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(scopeMismatch.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(scopeMismatch.reasonCode()).isEqualTo("WMS_SCOPE_MISMATCH");

        // 端到端超时
        props.setTimeoutMs(300);
        rebuildService();
        nextHandler.set(new HandlerSpec(200, steelBody("T2", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101).toString(),
                null, false, 700L, null));
        WmsEvidenceVerdict timeout = service.checkSteelLocation(steelReq("T2", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(timeout.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(timeout.reasonCode()).isEqualTo("WMS_QUERY_TIMEOUT");
    }

    // ==================== 5. 编码目录、对账记录、路由权限与多租户隔离 ====================

    @Test
    @DisplayName("12. 跨位编码映射 SP-01..SP-13 <-> REBAR-BAY-01..13、对账台账与路由权限/多租户隔离")
    void catalogVerdictsAndSecurityBoundaries() {
        assertThat(WmsSiteCodeCatalog.toRebarBayCode("SP-07")).contains("REBAR-BAY-07");
        assertThat(WmsSiteCodeCatalog.toSpanCode("REBAR-BAY-13")).contains("SP-13");
        assertThat(WmsSiteCodeCatalog.toSpanCode("BAY-07")).contains("SP-07");
        assertThat(WmsSiteCodeCatalog.isTransferPosition("07-11")).isTrue();
        assertThat(WmsSiteCodeCatalog.isTransferPosition("07-03")).isFalse();

        // 路由权限与中央范围（只读 GET 放行，写方法拒绝）
        assertThat(ScsRoutePermissions.required("GET", "/api/v1/wms/status")).isEqualTo("safety:module:ops:view");
        assertThat(ScsRoutePermissions.required("GET", "/api/v1/wms/evidence/steel-location")).isEqualTo("safety:module:ops:view");
        assertThat(ScsRoutePermissions.required("GET", "/api/v1/wms/evidence/silo-metering")).isEqualTo("safety:module:ops:view");
        assertThat(ScsRoutePermissions.required("GET", "/api/v1/wms/verdicts")).isEqualTo("safety:module:ops:view");
        assertThat(ScsRoutePermissions.required("POST", "/api/v1/wms/status")).isNull();

        ScopeTriple bScope = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(bScope));
        UserContext opsReader = new UserContext(
                2, "auditor", "auditor", "auditor", "auditor", "L4_OPERATOR", true, "SCS",
                "PROJECT_B", "SHEN_TIE", "SCS", ScopeSql.Mode.SCOPED, List.of(bScope), List.of(bScope),
                Set.of("PLATFORM_AUDITOR_READONLY"), Set.of("SCS:operations"),
                Map.of("SCS:operations", Set.of("VIEW")), Set.of(), "1",
                filter.my_info(), filter.my_project_zone_info(), filter.my_info_template(),
                filter.my_project_zone_info_template(), filter.scope_params());
        assertThat(ScsCentralScope.permits(opsReader, "GET", "/api/v1/wms/evidence/steel-location")).isTrue();
        assertThat(ScsCentralScope.permits(opsReader, "POST", "/api/v1/wms/evidence/steel-location")).isFalse();

        // 多租户项目越权拦截：PROJECT_C 账号访问 PROJECT_B 证据被拒 403
        ScopeTriple cScope = new ScopeTriple("PROJECT_C", "WUHAN_TIE", "SCS");
        var cFilter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(cScope));
        UserContext cUser = new UserContext(
                2, "u-c", "u-c", "u-c", "u-c", "L4_OPERATOR", false, "SCS",
                "PROJECT_C", "WUHAN_TIE", "SCS", ScopeSql.Mode.SCOPED, List.of(cScope), List.of(cScope),
                Set.of("OPERATOR"), Set.of("SCS:operations"),
                Map.of("SCS:operations", Set.of("VIEW")), Set.of(), "1",
                cFilter.my_info(), cFilter.my_project_zone_info(), cFilter.my_info_template(),
                cFilter.my_project_zone_info_template(), cFilter.scope_params());
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/wms/status");
        ScsCentralScope.bind(req, cUser);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        WmsEvidenceController controller = new WmsEvidenceController(props, service);
        assertThatThrownBy(controller::status).isInstanceOf(ApiException.class)
                .hasMessageContaining("授权范围");

        // 切回 PROJECT_B 账号：成功查询并核对对账记录
        ScsCentralScope.bind(req, opsReader);
        nextHandler.set(HandlerSpec.json200(steelBody("T-AUDIT-1", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101)));
        WmsEvidenceVerdict audited = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-AUDIT-1", Direction.OUTBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-r4-audit-01");
        assertThat(audited.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(controller.recentVerdicts(10, "T-AUDIT-1")).hasSize(1);
    }

    @Test
    @DisplayName("13. 07 跨按任务分别传入入库 07-03 与出库 07-04 均动态放行，转接位 07-11 本地拦截零外呼")
    void steelSpan07Inbound03Outbound04AndTransfer0711Blocked() {
        assertThat(WmsSiteCodeCatalog.isTransferPosition("07-03")).isFalse();
        assertThat(WmsSiteCodeCatalog.isTransferPosition("07-04")).isFalse();
        assertThat(WmsSiteCodeCatalog.isTransferPosition("07-11")).isTrue();

        // 入库任务传 07-03 -> 动态放行且外呼参数严格对齐
        ObjectNode inBody = steelBody("T-07-IN", "INBOUND", "SP-07", "07-03", FIXED_NOW, 201);
        inBody.remove("available_for_picking");
        nextHandler.set(HandlerSpec.json200(inBody));
        WmsEvidenceVerdict inVerdict = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-07-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "B", "L2", new BigDecimal("2000"), null, "trace-07-in-03"));
        assertThat(inVerdict.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(inVerdict.reasonCode()).isNull();
        assertThat(inVerdict.targetCode()).isEqualTo("SP-07/07-03");
        assertThat(inVerdict.direction()).isEqualTo("INBOUND");
        assertThat(inVerdict.httpStatus()).isEqualTo(200);
        assertThat(inVerdict.permitIssued()).isFalse();
        assertThat(inVerdict.callbackSent()).isFalse();
        assertThat(inVerdict.deviceActionDispatched()).isFalse();
        assertThat(lastRequest.get().query()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "project_id", "PROJECT_B",
                "site_id", "SITE-ZSB-01",
                "task_id", "T-07-IN",
                "direction", "INBOUND",
                "span_code", "SP-07",
                "location_code", "07-03"));

        // 出库任务传 07-04 -> 动态放行且外呼参数严格对齐
        ObjectNode outBody = steelBody("T-07-OUT", "OUTBOUND", "SP-07", "07-04", FIXED_NOW, 301);
        nextHandler.set(HandlerSpec.json200(outBody));
        WmsEvidenceVerdict outVerdict = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-07-OUT", Direction.OUTBOUND, "SP-07", "07-04",
                "BAY-07", "B", "L2", null, null, "trace-07-out-04"));
        assertThat(outVerdict.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(outVerdict.reasonCode()).isNull();
        assertThat(outVerdict.targetCode()).isEqualTo("SP-07/07-04");
        assertThat(outVerdict.direction()).isEqualTo("OUTBOUND");
        assertThat(outVerdict.httpStatus()).isEqualTo(200);
        assertThat(outVerdict.permitIssued()).isFalse();
        assertThat(outVerdict.callbackSent()).isFalse();
        assertThat(outVerdict.deviceActionDispatched()).isFalse();
        assertThat(lastRequest.get().query()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "project_id", "PROJECT_B",
                "site_id", "SITE-ZSB-01",
                "task_id", "T-07-OUT",
                "direction", "OUTBOUND",
                "span_code", "SP-07",
                "location_code", "07-04"));

        // 转接位 07-11 无论入库还是出库均在本地拦截，零外呼
        int callsBeforeTransfer = requestCount.get();
        assertThat(callsBeforeTransfer).isEqualTo(2);

        WmsEvidenceVerdict xferIn = service.checkSteelLocation(steelReq("T-07-XFER-IN", Direction.INBOUND, "SP-07", "07-11"));
        assertThat(xferIn.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(xferIn.reasonCode()).isEqualTo("WMS_TRANSFER_LOCATION_NOT_STORABLE");
        assertThat(xferIn.httpStatus()).isNull();
        assertThat(xferIn.permitIssued()).isFalse();

        WmsEvidenceVerdict xferOut = service.checkSteelLocation(steelReq("T-07-XFER-OUT", Direction.OUTBOUND, "SP-07", "07-11"));
        assertThat(xferOut.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(xferOut.reasonCode()).isEqualTo("WMS_TRANSFER_LOCATION_NOT_STORABLE");
        assertThat(xferOut.httpStatus()).isNull();
        assertThat(requestCount.get()).isEqualTo(callsBeforeTransfer);
    }

    @Test
    @DisplayName("14. 首轮受控对照输入显式传 expected_bay_id/expected_batch_id/expected_lock_id/expected_load_kg：匹配 PASS，错配 FAIL 且未放松原校验")
    void steelControlledReferenceInputStrictValidation() {
        ScopeTriple bScope = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(bScope));
        UserContext opsReader = new UserContext(
                2, "auditor", "auditor", "auditor", "auditor", "L4_OPERATOR", true, "SCS",
                "PROJECT_B", "SHEN_TIE", "SCS", ScopeSql.Mode.SCOPED, List.of(bScope), List.of(bScope),
                Set.of("PLATFORM_AUDITOR_READONLY"), Set.of("SCS:operations"),
                Map.of("SCS:operations", Set.of("VIEW")), Set.of(), "1",
                filter.my_info(), filter.my_project_zone_info(), filter.my_info_template(),
                filter.my_project_zone_info_template(), filter.scope_params());
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/wms/evidence/steel-location");
        ScsCentralScope.bind(req, opsReader);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        WmsEvidenceController controller = new WmsEvidenceController(props, service);

        // 1) 四项受控对照输入全部匹配 -> PASS，且外呼仅携带 R4 6 项标准参数（不透传 expected_*）
        ObjectNode matchedBody = steelBody("T-CTRL-IN", "INBOUND", "SP-07", "07-03", FIXED_NOW, 401);
        matchedBody.put("bay_id", "BAY-07").put("batch_id", "BATCH-CTRL-01").put("remaining_bearing_kg", 38000);
        ((ObjectNode) matchedBody.path("lock")).put("lock_id", "LOCK-CTRL-01");
        matchedBody.remove("available_for_picking");
        nextHandler.set(HandlerSpec.json200(matchedBody));

        WmsEvidenceVerdict passV = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("25000"), null, "trace-ctrl-pass");
        assertThat(passV.decision()).isEqualTo(VerdictDecision.PASS);
        assertThat(passV.reasonCode()).isNull();
        assertThat(passV.permitIssued()).isFalse();
        assertThat(passV.callbackSent()).isFalse();
        assertThat(passV.deviceActionDispatched()).isFalse();
        assertThat(lastRequest.get().query()).containsOnlyKeys(
                "project_id", "site_id", "task_id", "direction", "span_code", "location_code");

        // 2) 批次不匹配 -> FAIL / WMS_LOCATION_OR_BATCH_MISMATCH
        ObjectNode wrongBatch = matchedBody.deepCopy().put("stock_revision", 402).put("batch_id", "BATCH-OTHER");
        nextHandler.set(HandlerSpec.json200(wrongBatch));
        WmsEvidenceVerdict batchFail = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("25000"), null, "trace-ctrl-bad-batch");
        assertThat(batchFail.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(batchFail.reasonCode()).isEqualTo("WMS_LOCATION_OR_BATCH_MISMATCH");

        // 3) 货位/跨位 bay_id 不匹配 -> FAIL / WMS_LOCATION_OR_BATCH_MISMATCH
        ObjectNode wrongBay = matchedBody.deepCopy().put("stock_revision", 403).put("bay_id", "BAY-08");
        nextHandler.set(HandlerSpec.json200(wrongBay));
        WmsEvidenceVerdict bayFail = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("25000"), null, "trace-ctrl-bad-bay");
        assertThat(bayFail.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(bayFail.reasonCode()).isEqualTo("WMS_LOCATION_OR_BATCH_MISMATCH");

        // 4) 上游回显货位 location_code 与请求不一致 -> UNKNOWN / WMS_SCOPE_MISMATCH
        ObjectNode wrongLoc = matchedBody.deepCopy().put("stock_revision", 404).put("location_code", "07-04");
        nextHandler.set(HandlerSpec.json200(wrongLoc));
        WmsEvidenceVerdict locMismatch = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("25000"), null, "trace-ctrl-bad-loc");
        assertThat(locMismatch.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(locMismatch.reasonCode()).isEqualTo("WMS_SCOPE_MISMATCH");

        // 5) expected_lock_id 不匹配 -> FAIL / WMS_STEEL_LOCK_INVALID
        ObjectNode wrongLock = matchedBody.deepCopy().put("stock_revision", 405);
        ((ObjectNode) wrongLock.path("lock")).put("lock_id", "LOCK-OTHER");
        nextHandler.set(HandlerSpec.json200(wrongLock));
        WmsEvidenceVerdict lockFail = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("25000"), null, "trace-ctrl-bad-lock");
        assertThat(lockFail.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(lockFail.reasonCode()).isEqualTo("WMS_STEEL_LOCK_INVALID");

        // 6) expected_load_kg 超出 remaining_bearing_kg -> FAIL / WMS_BEARING_LIMIT
        ObjectNode validBearing = matchedBody.deepCopy().put("stock_revision", 406);
        nextHandler.set(HandlerSpec.json200(validBearing));
        WmsEvidenceVerdict loadFail = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("40000"), null, "trace-ctrl-bad-load");
        assertThat(loadFail.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(loadFail.reasonCode()).isEqualTo("WMS_BEARING_LIMIT");

        // 7) 确认原有时效与出库可拣选/锁校验均未放松（即便受控对照字段完全匹配）
        ObjectNode staleMatched = matchedBody.deepCopy()
                .put("stock_revision", 407)
                .put("ts_event", FIXED_NOW.minusMillis(3001).toString());
        nextHandler.set(HandlerSpec.json200(staleMatched));
        WmsEvidenceVerdict staleV = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-IN", Direction.INBOUND, "SP-07", "07-03",
                "BAY-07", "BATCH-CTRL-01", "LOCK-CTRL-01", new BigDecimal("25000"), null, "trace-ctrl-stale");
        assertThat(staleV.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(staleV.reasonCode()).isEqualTo("WMS_STEEL_STALE");

        ObjectNode outNotPickable = steelBody("T-CTRL-OUT", "OUTBOUND", "SP-07", "07-04", FIXED_NOW, 501);
        outNotPickable.put("bay_id", "BAY-07").put("batch_id", "BATCH-CTRL-02").put("available_for_picking", false);
        ((ObjectNode) outNotPickable.path("lock")).put("lock_id", "LOCK-CTRL-02");
        nextHandler.set(HandlerSpec.json200(outNotPickable));
        WmsEvidenceVerdict outFail = controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-CTRL-OUT", Direction.OUTBOUND, "SP-07", "07-04",
                "BAY-07", "BATCH-CTRL-02", "LOCK-CTRL-02", null, null, "trace-ctrl-out-unpickable");
        assertThat(outFail.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(outFail.reasonCode()).isEqualTo("WMS_STEEL_NOT_PICKABLE");
    }

    @Test
    @DisplayName("15. EX02 一期 40 仓静态编码对照：40 仓不可变映射、01~08 水泥、09~40 粉煤灰与 A01/B20 别名反查")
    void ex02Phase1Silo40StaticCatalogAndAliasLookup() {
        Map<String, WmsSiteCodeCatalog.SiloMetadata> silos = WmsSiteCodeCatalog.phase1Silos();
        assertThat(silos).hasSize(40);
        assertThatThrownBy(() -> silos.put(
                "SILO-99",
                new WmsSiteCodeCatalog.SiloMetadata("SILO-99", "SILO-99", "A99", "CEMENT", "PHASE_1", false)))
                .isInstanceOf(UnsupportedOperationException.class);

        long cementCount = 0;
        long flyAshCount = 0;
        for (int i = 1; i <= 40; i++) {
            String expectedSiloId = String.format("SILO-%02d", i);
            String expectedAlias = ((i % 2 == 1) ? "A" : "B") + String.format("%02d", (i + 1) / 2);
            String expectedMaterial = i <= 8 ? WmsSiteCodeCatalog.MATERIAL_CEMENT : WmsSiteCodeCatalog.MATERIAL_FLY_ASH;

            WmsSiteCodeCatalog.SiloMetadata meta = WmsSiteCodeCatalog.siloMetadata(expectedSiloId).orElseThrow();
            assertThat(meta.siloId()).isEqualTo(expectedSiloId);
            assertThat(meta.ex02Code()).isEqualTo(expectedSiloId);
            assertThat(meta.dtsAlias()).isEqualTo(expectedAlias);
            assertThat(meta.material()).isEqualTo(expectedMaterial);
            assertThat(meta.phase()).isEqualTo(WmsSiteCodeCatalog.PHASE_1);
            assertThat(meta.reserved()).isFalse();

            assertThat(WmsSiteCodeCatalog.toSiloId(expectedSiloId)).contains(expectedSiloId);
            assertThat(WmsSiteCodeCatalog.toSiloId(expectedAlias)).contains(expectedSiloId);
            if (WmsSiteCodeCatalog.MATERIAL_CEMENT.equals(meta.material())) {
                cementCount++;
            } else if (WmsSiteCodeCatalog.MATERIAL_FLY_ASH.equals(meta.material())) {
                flyAshCount++;
            }
        }
        assertThat(cementCount).isEqualTo(8);
        assertThat(flyAshCount).isEqualTo(32);

        // 边界与大小写/空白别名反查（A01/B04/A05/B20）
        assertThat(WmsSiteCodeCatalog.toSiloId("A01")).contains("SILO-01");
        assertThat(WmsSiteCodeCatalog.siloMetadata("a01"))
                .contains(new WmsSiteCodeCatalog.SiloMetadata("SILO-01", "SILO-01", "A01", "CEMENT", "PHASE_1", false));
        assertThat(WmsSiteCodeCatalog.toSiloId("b04")).contains("SILO-08");
        assertThat(WmsSiteCodeCatalog.siloMetadata("B04").orElseThrow().material()).isEqualTo("CEMENT");
        assertThat(WmsSiteCodeCatalog.toSiloId(" A05 ")).contains("SILO-09");
        assertThat(WmsSiteCodeCatalog.siloMetadata("A05").orElseThrow().material()).isEqualTo("FLY_ASH");
        assertThat(WmsSiteCodeCatalog.toSiloId("B20")).contains("SILO-40");
        assertThat(WmsSiteCodeCatalog.siloMetadata("b20"))
                .contains(new WmsSiteCodeCatalog.SiloMetadata("SILO-40", "SILO-40", "B20", "FLY_ASH", "PHASE_1", false));
        assertThat(WmsSiteCodeCatalog.toSiloId("silo-40")).contains("SILO-40");

        // 非法或超范围编码返回 empty
        assertThat(WmsSiteCodeCatalog.toSiloId(null)).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("")).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("   ")).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("SILO-00")).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("SILO-41")).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("A00")).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("A21")).isEmpty();
        assertThat(WmsSiteCodeCatalog.toSiloId("C01")).isEmpty();
        assertThat(WmsSiteCodeCatalog.siloMetadata("S02")).isEmpty();
    }

    // ==================== 6. R4 独立复审 P1/P2 专项回归单测 ====================

    @Test
    @DisplayName("16. P1-01 跨区域三元组隔离：PROJECT_B/XIZANG_TIE 与异子系统全 4 接口 403，PROJECT_B/SHEN_TIE/SCS 放行")
    void p1_01_crossRegionAndSubsystemTenantIsolation() {
        WmsEvidenceController controller = new WmsEvidenceController(props, service, true);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/wms/status");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        // 1) 同项目异区 PROJECT_B/XIZANG_TIE/SCS 访问全部 4 个 /api/v1/wms/** 接口均 403 且零外呼
        UserContext xizangUser = scopedUser("u-xizang", "PROJECT_B", "XIZANG_TIE", "SCS");
        ScsCentralScope.bind(req, xizangUser);
        assertForbiddenScope(() -> controller.status());
        assertForbiddenScope(() -> controller.recentVerdicts(20, null));
        assertForbiddenScope(() -> controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-XZ-1", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-xz-1"));
        assertForbiddenScope(() -> controller.checkSiloMetering(
                "PROJECT_B", "SITE-ZSB-01", "T-XZ-2", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, null, null, null, null, null, null, null, "trace-xz-2"));
        assertThat(requestCount.get()).isZero();

        // 2) 同项目同区异子系统 PROJECT_B/SHEN_TIE/WMS 同样 403
        ScsCentralScope.bind(req, scopedUser("u-wms", "PROJECT_B", "SHEN_TIE", "WMS"));
        assertForbiddenScope(() -> controller.status());
        assertForbiddenScope(() -> controller.recentVerdicts(20, null));

        // 3) DENY 模式 403
        ScsCentralScope.bind(req, modeUser("u-deny", ScopeSql.Mode.DENY));
        assertForbiddenScope(() -> controller.status());

        // 4) 合法三元组 PROJECT_B/SHEN_TIE/SCS 全部 4 个接口放行，status 暴露 regionId=SHEN_TIE
        ScsCentralScope.bind(req, scopedUser("u-shentie", "PROJECT_B", "SHEN_TIE", "SCS"));
        var st = controller.status();
        assertThat(st.projectId()).isEqualTo("PROJECT_B");
        assertThat(st.regionId()).isEqualTo("SHEN_TIE");
        assertThat(st.siteId()).isEqualTo("SITE-ZSB-01");
        assertThat(st.configured()).isTrue();

        ObjectNode steelOk = steelBody("T-ST-1", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101);
        nextHandler.set(HandlerSpec.json200(steelOk));
        assertThat(controller.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-ST-1", Direction.OUTBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-st-1").decision()).isEqualTo(VerdictDecision.PASS);

        nextHandler.set(HandlerSpec.json200(siloInboundBody("T-ST-2", "S02", FIXED_NOW, 7800)));
        assertThat(controller.checkSiloMetering(
                "PROJECT_B", "SITE-ZSB-01", "T-ST-2", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, BigDecimal.valueOf(7800), null, null, null, null, null, null, "trace-st-2")
                .decision()).isEqualTo(VerdictDecision.PASS);

        assertThat(controller.recentVerdicts(20, null)).hasSize(2);

        // 5) GLOBAL 模式同样放行
        ScsCentralScope.bind(req, modeUser("u-global", ScopeSql.Mode.GLOBAL));
        assertThat(controller.status().regionId()).isEqualTo("SHEN_TIE");
    }

    @Test
    @DisplayName("17. P1-01 跨项目/错站参数直拒 403 且零污染对账台账，Service 层亦不录 WMS_SCOPE_DENIED")
    void p1_01_crossProjectAndSiteMismatchBlockedWithoutLedgerPollution() {
        WmsEvidenceController controller = new WmsEvidenceController(props, service, true);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/wms/evidence/steel-location");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        // 1) PROJECT_C 租户传 ?project_id=PROJECT_C 访问钢材/筒仓接口直接 403，绝不落入 recentVerdicts
        ScsCentralScope.bind(req, scopedUser("u-c", "PROJECT_C", "WUHAN_TIE", "SCS"));
        assertForbiddenScope(() -> controller.checkSteelLocation(
                "PROJECT_C", "SITE-ZSB-01", "T-C-SECRET", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-c-1"));
        assertForbiddenScope(() -> controller.checkSiloMetering(
                "PROJECT_C", "SITE-ZSB-01", "T-C-SECRET-2", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, null, null, null, null, null, null, null, "trace-c-2"));
        assertThat(requestCount.get()).isZero();
        assertThat(service.recentVerdicts(50, null)).isEmpty();
        assertThat(service.status().recordedVerdicts()).isZero();

        // 2) 合法 PROJECT_B/SHEN_TIE/SCS 租户传错 site_id 直接 403 且零入账
        ScsCentralScope.bind(req, scopedUser("u-b", "PROJECT_B", "SHEN_TIE", "SCS"));
        assertForbiddenScope(() -> controller.checkSteelLocation(
                "PROJECT_B", "SITE-OTHER-99", "T-BAD-SITE", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-bad-site"));
        assertForbiddenScope(() -> controller.checkSiloMetering(
                "PROJECT_B", "SITE-OTHER-99", "T-BAD-SITE-2", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, null, null, null, null, null, null, null, "trace-bad-site-2"));
        assertThat(requestCount.get()).isZero();
        assertThat(service.recentVerdicts(50, null)).isEmpty();

        // 3) 防御纵深：即使绕过 Controller 直调 Service 灌入 600 次 PROJECT_C 越界请求，也绝不挤占/污染本场站台账
        nextHandler.set(HandlerSpec.json200(steelBody("T-VALID-KEEP", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101)));
        assertThat(service.checkSteelLocation(steelReq("T-VALID-KEEP", Direction.OUTBOUND, "SP-07", "07-03")).decision())
                .isEqualTo(VerdictDecision.PASS);

        for (int i = 0; i < 600; i++) {
            WmsEvidenceVerdict denied = service.checkSteelLocation(new SteelQueryRequest(
                    "PROJECT_C", "SITE-ZSB-01", "T-FLOOD-" + i, Direction.INBOUND, "SP-07", "07-03",
                    null, null, null, null, null, null));
            assertThat(denied.reasonCode()).isEqualTo("WMS_SCOPE_DENIED");
        }
        List<WmsEvidenceVerdict> ledger = controller.recentVerdicts(50, null);
        assertThat(ledger).hasSize(1);
        assertThat(ledger.get(0).taskId()).isEqualTo("T-VALID-KEEP");
        assertThat(ledger.get(0).projectId()).isEqualTo("PROJECT_B");
        assertThat(ledger.get(0).siteId()).isEqualTo("SITE-ZSB-01");
    }

    @Test
    @DisplayName("18. P1-01 securityEnabled=true 且 ctx==null 时 fail-closed：普通/只读请求 403，显式原生非只读管理员放行")
    void p1_01_securityEnabledNullContextFailClosedExceptExplicitAdmin() {
        WmsEvidenceController secureController = new WmsEvidenceController(props, service, true);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/wms/status");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        // 1) ctx==null 且无 SCS_ACTOR（例如 JWT 模式未绑 UserContext）-> 全 4 接口 403
        assertForbiddenScope(secureController::status);
        assertForbiddenScope(() -> secureController.recentVerdicts(10, null));
        assertForbiddenScope(() -> secureController.checkSteelLocation(
                "PROJECT_B", "SITE-ZSB-01", "T-NOCTX-1", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-noctx-1"));
        assertForbiddenScope(() -> secureController.checkSiloMetering(
                "PROJECT_B", "SITE-ZSB-01", "T-NOCTX-2", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, null, null, null, null, null, null, null, "trace-noctx-2"));

        // 2) ctx==null 且原生 SSO 非管理员 -> 403
        req.setAttribute("SCS_ACTOR", new ScsLocalPolicy.Actor(
                "op-1", "op-1", Set.of("OPERATOR"), Set.of("safety:module:ops:view"), false, false, null));
        assertForbiddenScope(secureController::status);

        // 3) ctx==null 且只读管理员（readOnly=true）-> 403
        req.setAttribute("SCS_ACTOR", new ScsLocalPolicy.Actor(
                "ro-admin", "ro-admin", Set.of("PLATFORM_AUDITOR_READONLY"), Set.of("safety:module:ops:view"), true, true, null));
        assertForbiddenScope(secureController::status);

        // 4) ctx==null 且显式原生 SSO 非只读平台管理员（admin=true && !readOnly）-> 放行本场站，仍拦截跨项目参数
        req.setAttribute("SCS_ACTOR", new ScsLocalPolicy.Actor(
                "root-admin", "root-admin", Set.of("ADMIN"), Set.of("safety:module:ops:view"), false, true, null));
        assertThat(secureController.status().regionId()).isEqualTo("SHEN_TIE");
        assertThat(secureController.recentVerdicts(10, null)).isEmpty();
        assertForbiddenScope(() -> secureController.checkSteelLocation(
                "PROJECT_C", "SITE-ZSB-01", "T-ADMIN-X", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, null, "trace-admin-x"));

        // 5) securityEnabled=false（dev / 纯单测构造）ctx==null 放行
        RequestContextHolder.resetRequestAttributes();
        WmsEvidenceController devController = new WmsEvidenceController(props, service);
        assertThat(devController.status().regionId()).isEqualTo("SHEN_TIE");
    }

    @Test
    @DisplayName("19. P1-02 未来 field_clearance_at 拒绝解封且保留原隔离态，大小写混合跨位仍拦截同跨其他货位")
    void p1_02_futureClearanceRejectedAndCaseNormalizedSpanIsolation() {
        // 1) 建立 SP-07/07-03 活跃隔离态（rev=104）
        ObjectNode iso = steelBody("T-ISO", "INBOUND", "SP-07", "07-03", FIXED_NOW, 104);
        iso.put("isolation_active", true);
        nextHandler.set(HandlerSpec.json200(iso));
        assertThat(service.checkSteelLocation(steelReq("T-ISO", Direction.INBOUND, "SP-07", "07-03")).reasonCode())
                .isEqualTo("WMS_SPAN_ISOLATED");

        // 2) 传入未来 field_clearance_at（now + 10s）试图解封 rev=105 -> 拒绝且绝不改写原隔离态
        clock.plusMillis(500);
        Instant futureClearance = clock.instant().plusSeconds(10);
        nextHandler.set(HandlerSpec.json200(steelBody("T-ISO", "INBOUND", "SP-07", "07-03", clock.instant(), 105)));
        WmsEvidenceVerdict futureAttempt = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-ISO", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, null, futureClearance, "trace-future-clr"));
        assertThat(futureAttempt.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(futureAttempt.reasonCode()).isEqualTo("WMS_CLEARANCE_TIME_INVALID");

        // 3) 原隔离态完好：同跨另一货位（小写 sp-07 与大写 SP-07 混合）仍触发 WMS_SPAN_ISOLATED
        nextHandler.set(HandlerSpec.json200(steelBody("T-CASE", "INBOUND", "sp-07", "07-04", clock.instant(), 200)));
        WmsEvidenceVerdict lowerSpanCheck = service.checkSteelLocation(steelReq("T-CASE", Direction.INBOUND, "sp-07", "07-04"));
        assertThat(lowerSpanCheck.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(lowerSpanCheck.reasonCode()).isEqualTo("WMS_SPAN_ISOLATED");

        // 4) 07-03 不传合法清场时间仍为待清场（证明此前未来时间未清掉隔离态）
        nextHandler.set(HandlerSpec.json200(steelBody("T-ISO", "INBOUND", "SP-07", "07-03", clock.instant(), 105)));
        WmsEvidenceVerdict stillPending = service.checkSteelLocation(steelReq("T-ISO", Direction.INBOUND, "SP-07", "07-03"));
        assertThat(stillPending.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(stillPending.reasonCode()).isEqualTo("WMS_SPAN_ISOLATION_RELEASE_PENDING");

        // 5) 反向大小写测试：小写 sp-08 隔离后，大写 SP-08 其他货位同样触发 WMS_SPAN_ISOLATED
        ObjectNode isoLower = steelBody("T-ISO-8", "INBOUND", "sp-08", "08-01", clock.instant(), 10);
        isoLower.put("inventory_in_progress", true);
        nextHandler.set(HandlerSpec.json200(isoLower));
        assertThat(service.checkSteelLocation(steelReq("T-ISO-8", Direction.INBOUND, "sp-08", "08-01")).reasonCode())
                .isEqualTo("WMS_SPAN_ISOLATED");

        nextHandler.set(HandlerSpec.json200(steelBody("T-ISO-8B", "INBOUND", "SP-08", "08-02", clock.instant(), 20)));
        WmsEvidenceVerdict upperSpanCheck = service.checkSteelLocation(steelReq("T-ISO-8B", Direction.INBOUND, "SP-08", "08-02"));
        assertThat(upperSpanCheck.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(upperSpanCheck.reasonCode()).isEqualTo("WMS_SPAN_ISOLATED");
    }

    @Test
    @DisplayName("20. P1-02 并发乱序响应无法覆盖活跃隔离态，spanHistory 超限时优先淘汰非隔离条目并保留活跃隔离态")
    void p1_02_concurrentOutOfOrderPreservesIsolationAndBoundedEviction() throws Exception {
        // Part A: 并发乱序竞态压力验证（新版次 isolated=true 与旧版次 isolated=false 并发提交）
        WmsEvidenceEvaluator evaluator = new WmsEvidenceEvaluator(props, clock);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 50; round++) {
                String span = "SP-07";
                String locA = "07-03";
                String locB = "07-04";
                evaluator.clearSpanHistory();

                // 先建立基准版次 rev=103, isolated=false
                ObjectNode base = steelBody("T-BASE", "INBOUND", span, locA, FIXED_NOW.minusMillis(400), 103);
                assertThat(evaluator.evaluateSteel(steelReq("T-BASE", Direction.INBOUND, span, locA), okOutcome(base)).decision())
                        .isEqualTo(VerdictDecision.PASS);

                ObjectNode newerIso = steelBody("T-NEW", "INBOUND", span, locA, FIXED_NOW, 105)
                        .put("isolation_active", true);
                ObjectNode olderClear = steelBody("T-OLD", "INBOUND", span, locA, FIXED_NOW.minusMillis(100), 104);

                CountDownLatch startGate = new CountDownLatch(1);
                Future<WmsEvidenceVerdict> fNew = pool.submit(() -> {
                    startGate.await();
                    return evaluator.evaluateSteel(steelReq("T-NEW", Direction.INBOUND, span, locA), okOutcome(newerIso));
                });
                Future<WmsEvidenceVerdict> fOld = pool.submit(() -> {
                    startGate.await();
                    return evaluator.evaluateSteel(steelReq("T-OLD", Direction.INBOUND, span, locA), okOutcome(olderClear));
                });
                startGate.countDown();

                WmsEvidenceVerdict vNew = fNew.get(5, TimeUnit.SECONDS);
                WmsEvidenceVerdict vOld = fOld.get(5, TimeUnit.SECONDS);

                assertThat(vNew.decision()).isEqualTo(VerdictDecision.FAIL);
                assertThat(vNew.reasonCode()).isEqualTo("WMS_SPAN_ISOLATED");
                // 旧版次要么先到获 PASS 后被新版覆盖，要么后到被版次回退拦截
                assertThat(vOld.decision()).isIn(VerdictDecision.PASS, VerdictDecision.UNKNOWN);
                if (vOld.decision() == VerdictDecision.UNKNOWN) {
                    assertThat(vOld.reasonCode()).isEqualTo("WMS_STOCK_VERSION_REGRESSED");
                }

                // 无论线程调度顺序如何，最终同跨其他货位 07-04 必须始终看到活跃隔离态
                ObjectNode sibling = steelBody("T-SIB", "INBOUND", span, locB, FIXED_NOW, 200);
                WmsEvidenceVerdict sibVerdict = evaluator.evaluateSteel(
                        steelReq("T-SIB", Direction.INBOUND, span, locB), okOutcome(sibling));
                assertThat(sibVerdict.decision()).isEqualTo(VerdictDecision.FAIL);
                assertThat(sibVerdict.reasonCode()).isEqualTo("WMS_SPAN_ISOLATED");
            }
        } finally {
            pool.shutdownNow();
        }

        // Part B: 默认上限 4096 溢出时优先淘汰非隔离条目，保留最早录入的活跃隔离条目
        WmsEvidenceEvaluator bounded = new WmsEvidenceEvaluator(props, clock);
        ObjectNode isoFirst = steelBody("T-ISO-KEEP", "INBOUND", "SP-07", "07-03", FIXED_NOW, 1)
                .put("isolation_active", true);
        assertThat(bounded.evaluateSteel(steelReq("T-ISO-KEEP", Direction.INBOUND, "SP-07", "07-03"), okOutcome(isoFirst))
                .reasonCode()).isEqualTo("WMS_SPAN_ISOLATED");

        for (int i = 1; i <= WmsEvidenceEvaluator.MAX_SPAN_HISTORY + 100; i++) {
            String loc = "01-" + String.format("%04d", i);
            ObjectNode normal = steelBody("T-NORM-" + i, "INBOUND", "SP-01", loc, FIXED_NOW, 1);
            assertThat(bounded.evaluateSteel(steelReq("T-NORM-" + i, Direction.INBOUND, "SP-01", loc), okOutcome(normal))
                    .decision()).isEqualTo(VerdictDecision.PASS);
        }
        assertThat(bounded.spanHistorySize()).isEqualTo(WmsEvidenceEvaluator.MAX_SPAN_HISTORY);

        // 首条活跃隔离记录 SP-07/07-03 必须仍被保留 -> 同跨 SP-07/07-04 仍被拦截
        ObjectNode checkSibling = steelBody("T-CHK", "INBOUND", "SP-07", "07-04", FIXED_NOW, 1);
        WmsEvidenceVerdict keptIso = bounded.evaluateSteel(
                steelReq("T-CHK", Direction.INBOUND, "SP-07", "07-04"), okOutcome(checkSibling));
        assertThat(keptIso.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(keptIso.reasonCode()).isEqualTo("WMS_SPAN_ISOLATED");

        // 全隔离溢出时同样受上限约束，不会无界增长
        WmsEvidenceEvaluator smallCap = new WmsEvidenceEvaluator(props, clock, 3);
        for (int i = 1; i <= 5; i++) {
            String loc = "02-0" + i;
            ObjectNode isoItem = steelBody("T-ALLISO-" + i, "INBOUND", "SP-02", loc, FIXED_NOW, 1)
                    .put("stock_frozen", true);
            smallCap.evaluateSteel(steelReq("T-ALLISO-" + i, Direction.INBOUND, "SP-02", loc), okOutcome(isoItem));
        }
        assertThat(smallCap.spanHistorySize()).isEqualTo(3);
    }

    @Test
    @DisplayName("21. P2-01 OUTBOUND_BOOKING 目标量错配判 FAIL，非正期望载荷/票重与负实装量前置判 WMS_INVALID_QUERY")
    void p2_01_outboundBookingTargetMismatchAndInvalidExpectedQuantities() {
        // 1) OUTBOUND_BOOKING：WMS target_qty_kg=12000, book_inventory_kg=8000，请求 expectedTargetQtyKg=5000 -> FAIL
        ObjectNode bookingBody = siloOutboundBase("T-BK-1", "S03", "V", "TRIP", FIXED_NOW)
                .put("book_inventory_kg", 8000)
                .put("target_qty_kg", 12000);
        nextHandler.set(HandlerSpec.json200(bookingBody));
        WmsEvidenceVerdict mismatch = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BK-1", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.OUTBOUND_BOOKING, null, BigDecimal.valueOf(5000),
                null, null, null, null, null, "trace-bk-mismatch"));
        assertThat(mismatch.decision()).isEqualTo(VerdictDecision.FAIL);
        assertThat(mismatch.reasonCode()).isEqualTo("WMS_WEIGHT_TICKET_MISMATCH");

        // 2) 非法 <=0 期望量前置拦截 UNKNOWN / WMS_INVALID_QUERY 且零外呼
        int callsBefore = requestCount.get();
        WmsEvidenceVerdict badSteelLoad = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-1", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, BigDecimal.ZERO, null, null));
        assertThat(badSteelLoad.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(badSteelLoad.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict negSteelLoad = service.checkSteelLocation(new SteelQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-2", Direction.INBOUND, "SP-07", "07-03",
                null, null, null, BigDecimal.valueOf(-10), null, null));
        assertThat(negSteelLoad.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict badSiloLoad = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-3", Direction.INBOUND, "S02", null, null,
                SiloCheckKind.INBOUND, BigDecimal.ZERO, null, null, null, null, null, null, null));
        assertThat(badSiloLoad.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict badTarget = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-4", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.OUTBOUND_BOOKING, null, BigDecimal.valueOf(-1), null, null, null, null, null, null));
        assertThat(badTarget.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict badTare = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-5", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.LOADING, null, BigDecimal.valueOf(12000), null, BigDecimal.ZERO, null, null, null, null));
        assertThat(badTare.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict badGross = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-6", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.REWEIGH, null, BigDecimal.valueOf(12000), null, BigDecimal.valueOf(12500),
                null, null, BigDecimal.valueOf(-5), null));
        assertThat(badGross.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict negMeasured = service.checkSiloMetering(new SiloQueryRequest(
                "PROJECT_B", "SITE-ZSB-01", "T-BAD-7", Direction.OUTBOUND, "S03", "V", "TRIP",
                SiloCheckKind.LOADING, null, BigDecimal.valueOf(12000), null, BigDecimal.valueOf(12500),
                BigDecimal.valueOf(-0.5), null, null, null));
        assertThat(negMeasured.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        assertThat(requestCount.get()).isEqualTo(callsBefore);

        // 3) 直接调用 Evaluator（绕过 Client）同样拦截非正期望量
        WmsEvidenceEvaluator directEvaluator = new WmsEvidenceEvaluator(props, clock);
        WmsEvidenceVerdict directSteel = directEvaluator.evaluateSteel(
                new SteelQueryRequest("PROJECT_B", "SITE-ZSB-01", "T-DIR-1", Direction.INBOUND, "SP-07", "07-03",
                        null, null, null, BigDecimal.ZERO, null, null),
                okOutcome(steelBody("T-DIR-1", "INBOUND", "SP-07", "07-03", FIXED_NOW, 1)));
        assertThat(directSteel.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(directSteel.reasonCode()).isEqualTo("WMS_INVALID_QUERY");

        WmsEvidenceVerdict directSilo = directEvaluator.evaluateSilo(
                new SiloQueryRequest("PROJECT_B", "SITE-ZSB-01", "T-DIR-2", Direction.OUTBOUND, "S03", "V", "TRIP",
                        SiloCheckKind.LOADING, null, BigDecimal.valueOf(12000), null, null,
                        BigDecimal.valueOf(-1), null, null, null),
                okOutcome(siloOutboundLoading("T-DIR-2", "S03", "V", "TRIP", FIXED_NOW, 12000)));
        assertThat(directSilo.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(directSilo.reasonCode()).isEqualTo("WMS_INVALID_QUERY");
    }

    @Test
    @DisplayName("22. P2-02 重复/缺失 X-Trace-Id 响应头拒收，客户端超时上限硬钳制 <= 3000ms")
    void p2_02_duplicateTraceHeaderRejectedAndTimeoutCappedAt3000Ms() {
        // 1) 重复 X-Trace-Id（两个相同值）-> 拒收 WMS_TRACE_MISMATCH
        ObjectNode body = steelBody("T-DUP", "OUTBOUND", "SP-07", "07-03", FIXED_NOW, 101);
        nextHandler.set(new HandlerSpec(200, body.toString(), null, false, 0L, null, List.of("__ECHO_SELF__")));
        WmsEvidenceVerdict dupSame = service.checkSteelLocation(steelReq("T-DUP", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(dupSame.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(dupSame.reasonCode()).isEqualTo("WMS_TRACE_MISMATCH");

        // 2) 重复 X-Trace-Id（首值正确、次值伪造）-> 拒收 WMS_TRACE_MISMATCH
        nextHandler.set(new HandlerSpec(200, body.toString(), null, false, 0L, null, List.of("forged-second-trace")));
        WmsEvidenceVerdict dupMixed = service.checkSteelLocation(steelReq("T-DUP", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(dupMixed.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(dupMixed.reasonCode()).isEqualTo("WMS_TRACE_MISMATCH");

        // 3) 缺失 X-Trace-Id -> 拒收 WMS_TRACE_MISMATCH
        nextHandler.set(new HandlerSpec(200, body.toString(), null, true, 0L, null, List.of()));
        WmsEvidenceVerdict omitted = service.checkSteelLocation(steelReq("T-DUP", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(omitted.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(omitted.reasonCode()).isEqualTo("WMS_TRACE_MISMATCH");

        // 4) 超时上限钳制 <= 3000ms（配置 10000ms 实际硬限 3000ms）
        assertThat(WmsReadOnlyClient.effectiveDeadlineMs(10_000)).isEqualTo(3_000L);
        assertThat(WmsReadOnlyClient.effectiveDeadlineMs(3_001)).isEqualTo(3_000L);
        assertThat(WmsReadOnlyClient.effectiveDeadlineMs(2_000)).isEqualTo(2_000L);
        assertThat(WmsReadOnlyClient.effectiveDeadlineMs(50)).isEqualTo(200L);

        props.setTimeoutMs(10_000);
        rebuildService();
        nextHandler.set(new HandlerSpec(200, body.toString(), null, false, 3_400L, null, List.of()));
        WmsEvidenceVerdict cappedTimeout = service.checkSteelLocation(steelReq("T-DUP", Direction.OUTBOUND, "SP-07", "07-03"));
        assertThat(cappedTimeout.decision()).isEqualTo(VerdictDecision.UNKNOWN);
        assertThat(cappedTimeout.reasonCode()).isEqualTo("WMS_QUERY_TIMEOUT");
        assertThat(cappedTimeout.latencyMs()).isLessThan(5_000L);
    }

    // ==================== Fixture Helpers ====================

    private static UserContext scopedUser(String subject, String projectId, String regionId, String subsystem) {
        ScopeTriple scope = new ScopeTriple(projectId, regionId, subsystem);
        var filter = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(scope));
        return new UserContext(
                2, subject, subject, subject, subject, "L4_OPERATOR", false, "SCS",
                projectId, regionId, subsystem, ScopeSql.Mode.SCOPED, List.of(scope), List.of(scope),
                Set.of("OPERATOR"), Set.of("SCS:operations"),
                Map.of("SCS:operations", Set.of("VIEW")), Set.of(), "1",
                filter.my_info(), filter.my_project_zone_info(), filter.my_info_template(),
                filter.my_project_zone_info_template(), filter.scope_params());
    }

    private static UserContext modeUser(String subject, ScopeSql.Mode mode) {
        var filter = ScopeSql.build(mode, List.of());
        return new UserContext(
                2, subject, subject, subject, subject,
                mode == ScopeSql.Mode.GLOBAL ? "L1_SUPER" : "L4_OPERATOR", false, "SCS",
                null, null, "SCS", mode, List.of(), List.of(),
                Set.of("ADMIN"), Set.of("SCS:operations"),
                Map.of("SCS:operations", Set.of("VIEW")), Set.of(), "1",
                filter.my_info(), filter.my_project_zone_info(), filter.my_info_template(),
                filter.my_project_zone_info_template(), filter.scope_params());
    }

    private static void assertForbiddenScope(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action)
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.status()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(apiEx.code()).isEqualTo(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH);
                });
    }

    private static HttpReadOutcome okOutcome(ObjectNode body) {
        return new HttpReadOutcome(true, 200, "trace-direct", "trace-direct", null, null, null, body, 1L);
    }

    private static SteelQueryRequest steelReq(String taskId, Direction dir, String span, String loc) {
        return new SteelQueryRequest("PROJECT_B", "SITE-ZSB-01", taskId, dir, span, loc,
                null, null, null, null, null, null);
    }

    private static SiloQueryRequest siloInReq(String taskId, String siloId, int expectedLoadKg) {
        return new SiloQueryRequest("PROJECT_B", "SITE-ZSB-01", taskId, Direction.INBOUND, siloId,
                null, null, SiloCheckKind.INBOUND, BigDecimal.valueOf(expectedLoadKg),
                null, null, null, null, null, null, null);
    }

    private static SiloQueryRequest siloOutReq(String taskId, String siloId, String veh, String trip, SiloCheckKind kind) {
        return new SiloQueryRequest("PROJECT_B", "SITE-ZSB-01", taskId, Direction.OUTBOUND, siloId,
                veh, trip, kind, null, BigDecimal.valueOf(12000), null, null, null, null, null, null);
    }

    private static ObjectNode steelBody(String taskId, String direction, String span, String loc, Instant ts, long rev) {
        ObjectNode node = MAPPER.createObjectNode()
                .put("project_id", "PROJECT_B")
                .put("site_id", "SITE-ZSB-01")
                .put("task_id", taskId)
                .put("direction", direction)
                .put("span_code", span)
                .put("location_code", loc)
                .put("bay_id", "BAY-07")
                .put("batch_id", "B")
                .put("ts_event", ts.toString())
                .put("quality_code", "GOOD")
                .put("stock_revision", rev)
                .put("inventory_in_progress", false)
                .put("isolation_active", false)
                .put("stock_frozen", false)
                .put("remaining_bearing_kg", 38000)
                .put("available_for_picking", true);
        node.putObject("lock")
                .put("lock_id", "L2")
                .put("lock_revision", 2)
                .put("task_id", taskId)
                .put("direction", direction)
                .put("status", "LOCKED")
                .put("valid_until", FIXED_NOW.plusSeconds(20).toString());
        return node;
    }

    private static ObjectNode siloInboundBody(String taskId, String siloId, Instant levelTs, int incomingKg) {
        return MAPPER.createObjectNode()
                .put("project_id", "PROJECT_B")
                .put("site_id", "SITE-ZSB-01")
                .put("task_id", taskId)
                .put("direction", "INBOUND")
                .put("silo_id", siloId)
                .put("top_feed_state", "IDLE")
                .put("bottom_discharge_state", "IDLE")
                .put("silo_enabled", true)
                .put("stock_frozen", false)
                .put("maintenance_active", false)
                .put("book_inventory_kg", 15000)
                .put("available_capacity_kg", 85000)
                .put("level_pct", 15)
                .put("level_ts_event", levelTs.toString())
                .put("level_quality_code", "GOOD")
                .put("incoming_expected_kg", incomingKg);
    }

    private static ObjectNode siloOutboundBase(String taskId, String siloId, String veh, String trip, Instant levelTs) {
        return MAPPER.createObjectNode()
                .put("project_id", "PROJECT_B")
                .put("site_id", "SITE-ZSB-01")
                .put("task_id", taskId)
                .put("direction", "OUTBOUND")
                .put("silo_id", siloId)
                .put("top_feed_state", "IDLE")
                .put("bottom_discharge_state", "IDLE")
                .put("silo_enabled", true)
                .put("stock_frozen", false)
                .put("maintenance_active", false)
                .put("book_inventory_kg", 50000)
                .put("available_capacity_kg", 50000)
                .put("level_pct", 50)
                .put("level_ts_event", levelTs.toString())
                .put("level_quality_code", "GOOD")
                .put("vehicle_id", veh)
                .put("vehicle_trip_id", trip)
                .put("target_qty_kg", 12000);
    }

    private static ObjectNode siloOutboundLoading(String taskId, String siloId, String veh, String trip, Instant weightTs, int loadedKg) {
        return siloOutboundBase(taskId, siloId, veh, trip, FIXED_NOW)
                .put("loaded_qty_kg", loadedKg)
                .put("meter_valid", true)
                .put("weight_ts_event", weightTs.toString())
                .put("weight_quality_code", "GOOD")
                .put("tare_ticket_id", "tare")
                .put("tare_weight_kg", 12500)
                .put("tare_ts_event", FIXED_NOW.minusSeconds(300).toString())
                .put("tare_quality_code", "GOOD");
    }

    private static ObjectNode siloOutboundReweigh(String taskId, String siloId, String veh, String trip,
                                                  Instant ts, int loadedKg, int grossKg, int netKg) {
        return siloOutboundLoading(taskId, siloId, veh, trip, ts, loadedKg)
                .put("gross_ticket_id", "gross")
                .put("gross_weight_kg", grossKg)
                .put("gross_ts_event", ts.toString())
                .put("gross_quality_code", "GOOD")
                .put("vehicle_net_kg", netKg);
    }
}
