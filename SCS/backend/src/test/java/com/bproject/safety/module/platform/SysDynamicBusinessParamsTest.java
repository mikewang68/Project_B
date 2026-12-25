package com.bproject.safety.module.platform;

import static org.assertj.core.api.Assertions.assertThat;

import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.collision.model.PairState;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.collision.service.CollisionService;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.personnel.service.PersonnelPositionService;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

/** P1-B SYS 动态业务参数：碰撞阈值与人员位置 TTL 从 SYS 动态拉取、边界保护及本地回退。 */
class SysDynamicBusinessParamsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer startServer(String valuesJson) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sys/configs/business-params", ex -> {
            String body = "{\"code\":0,\"data\":{\"projectId\":\"PROJECT_B\",\"regionId\":\"SHEN_TIE\",\"values\":" + valuesJson + "}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        return server;
    }

    @Test
    @DisplayName("SYS 配置合法碰撞阈值与人员 TTL 生效，SYS 覆盖本地默认")
    void sysOverridesBusinessThresholds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = startServer("""
                {"collision.distance.warningThresholdM":"12",
                 "collision.distance.severeThresholdM":"8",
                 "collision.distance.urgentThresholdM":"4",
                 "collision.distance.severeAlertThresholdM":"6.5",
                 "personnel.position.ttlSeconds":"45"}
                """);
        try {
            SysEffectiveConfigClient client = new SysEffectiveConfigClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "svc-tok", "SCS", 1500, 30, MAPPER);
            assertThat(client.collisionDistanceThresholds("PROJECT_B", "SHEN_TIE")).containsExactly(12.0, 8.0, 4.0);
            assertThat(client.collisionSevereAlertThresholdM("PROJECT_B", "SHEN_TIE")).isEqualTo(6.5);
            assertThat(client.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE")).isEqualTo(45L);

            // CollisionService 使用注入的 sysClient 进行风险分级（按 4/8/12 而不是默认 3/6/10）
            com.bproject.safety.module.collision.repository.CollisionRepository repo =
                    Mockito.mock(com.bproject.safety.module.collision.repository.CollisionRepository.class);
            AlertRepository alertRepo = Mockito.mock(AlertRepository.class);
            Clock clock = Clock.system(ZoneId.of("Asia/Shanghai"));
            CollisionService collision = new CollisionService(repo, Mockito.mock(com.bproject.safety.module.alert.service.AlertService.class),
                    new DomainLivePublisher(new WebSocketSessionRegistry(), MAPPER, clock, new LiveEventGate()), clock, new LiveEventGate());
            ReflectionTestUtils.setField(collision, "sysEffectiveConfigClient", client);
            collision.resetAllPairs();

            String riskAt11 = ReflectionTestUtils.invokeMethod(collision, "riskCodeOf", 11.0);
            String riskAt7 = ReflectionTestUtils.invokeMethod(collision, "riskCodeOf", 7.0);
            String riskAt3_5 = ReflectionTestUtils.invokeMethod(collision, "riskCodeOf", 3.5);
            String riskAt12_5 = ReflectionTestUtils.invokeMethod(collision, "riskCodeOf", 12.5);
            assertThat(riskAt11).isEqualTo("WARNING");
            assertThat(riskAt7).isEqualTo("SEVERE");
            assertThat(riskAt3_5).isEqualTo("URGENT");
            assertThat(riskAt12_5).isEqualTo("SAFE");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("SYS 阈值倒挂或非法值拒绝生效，自动回退默认 10/6/3 与默认 TTL 30s")
    void invertedOrInvalidThresholdsFallBack() throws Exception {
        HttpServer inverted = startServer("""
                {"collision.distance.warningThresholdM":"2",
                 "collision.distance.severeThresholdM":"8",
                 "collision.distance.urgentThresholdM":"5",
                 "personnel.position.ttlSeconds":"999"}
                """);
        try {
            SysEffectiveConfigClient client = new SysEffectiveConfigClient(
                    "http://127.0.0.1:" + inverted.getAddress().getPort(), "", "SCS", 1000, 30, MAPPER);
            assertThat(client.collisionDistanceThresholds("PROJECT_B", "SHEN_TIE")).containsExactly(10.0, 6.0, 3.0);
            assertThat(client.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE")).isEqualTo(30L);
        } finally {
            inverted.stop(0);
        }
    }

    @Test
    @DisplayName("SYS 不可达时人员位置 TTL 无痛回退本地默认")
    void personnelTtlFallsBackWhenSysUnreachable() {
        SysEffectiveConfigClient unreachable = new SysEffectiveConfigClient("http://127.0.0.1:1", "", "SCS", 300, 0, MAPPER);
        PersonnelRepository repo = Mockito.mock(PersonnelRepository.class);
        DemoPersonnel p = new DemoPersonnel();
        p.id = "P-1";
        p.x = 10; p.y = 20;
        Mockito.when(repo.findById("P-1")).thenReturn(Optional.of(p));
        Clock clock = Clock.systemUTC();
        DomainLivePublisher pub = new DomainLivePublisher(new WebSocketSessionRegistry(), MAPPER, clock, new LiveEventGate());
        PersonnelPositionService service = new PersonnelPositionService(repo, pub, clock, null, 30L);
        ReflectionTestUtils.setField(service, "sysEffectiveConfigClient", unreachable);

        assertThat(service.apply("P-1", 15.0, 25.0, null, null)).isTrue();
        assertThat(service.get("P-1").x()).isEqualTo(15.0);
        unreachable.shutdown();
    }

    @Test
    @DisplayName("P0-07 失败负缓存防雪崩：SYS 500 抖动下高频碰撞/人员热路径只触发 1 次外呼且毫秒级返回")
    void negativeCachePreventsAvalancheOnSysFailure() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer failing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        failing.createContext("/api/v1/sys/configs/business-params", ex -> {
            hits.incrementAndGet();
            byte[] bytes = "{\"code\":500,\"message\":\"sys overloaded\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(500, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        failing.start();
        SysEffectiveConfigClient client = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + failing.getAddress().getPort(), "svc-tok", "SCS", 1500, 30, 15, MAPPER);
        try {
            PersonnelRepository pRepo = Mockito.mock(PersonnelRepository.class);
            java.util.List<DemoPersonnel> crowd = new java.util.ArrayList<>();
            for (int i = 1; i <= 20; i++) {
                DemoPersonnel p = new DemoPersonnel();
                p.id = "P-" + i;
                p.x = 10 + i;
                p.y = 20;
                crowd.add(p);
                Mockito.when(pRepo.findById(p.id)).thenReturn(Optional.of(p));
            }
            Clock clock = Clock.systemUTC();
            DomainLivePublisher pub = new DomainLivePublisher(new WebSocketSessionRegistry(), MAPPER, clock, new LiveEventGate());
            PersonnelPositionService posService = new PersonnelPositionService(pRepo, pub, clock, null, 30L);
            ReflectionTestUtils.setField(posService, "sysEffectiveConfigClient", client);

            CollisionService collision = new CollisionService(
                    Mockito.mock(com.bproject.safety.module.collision.repository.CollisionRepository.class),
                    Mockito.mock(com.bproject.safety.module.alert.service.AlertService.class),
                    pub, clock, new LiveEventGate());
            ReflectionTestUtils.setField(collision, "sysEffectiveConfigClient", client);
            collision.resetAllPairs();

            long startNs = System.nanoTime();
            // 触发多轮高频调用：20 人位置上报 + 全员重评估 + 10 帧雷达读取（均落在默认作用域）
            for (DemoPersonnel p : crowd) {
                posService.apply(p.id, p.x + 1, p.y, null, null);
            }
            posService.reEvaluateAllOnline();
            for (int i = 0; i < 10; i++) {
                collision.visiblePairs(java.util.Set.of("VEH-07", "TIP-02"));
            }
            assertThat(hits.get()).as("默认作用域 50+ 次高频调用在退避窗口内仅允许 1 次失败请求").isEqualTo(1);

            // 显式指定租户作用域重复调用 20 次：同样仅触发 1 次失败请求
            for (int i = 0; i < 10; i++) {
                assertThat(client.collisionDistanceThresholds("PROJECT_B", "SHEN_TIE")).containsExactly(10.0, 6.0, 3.0);
                assertThat(client.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE")).isEqualTo(30L);
            }
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

            assertThat(hits.get()).as("两个独立作用域各自仅允许 1 次失败请求").isEqualTo(2);
            assertThat(elapsedMs).as("不得在热路径上反复阻塞超时").isLessThan(1000L);
        } finally {
            client.shutdown();
            failing.stop(0);
        }
    }

    @Test
    @DisplayName("P0-07 过期缓存走非阻塞 Stale-While-Revalidate：热路径立返旧值，后台异步刷新")
    void staleWhileRevalidateDoesNotBlockHotPath() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer slowRefresh = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowRefresh.createContext("/api/v1/sys/configs/business-params", ex -> {
            int n = hits.incrementAndGet();
            if (n >= 2) {
                try { Thread.sleep(600L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            String ttl = n == 1 ? "50" : "60";
            String body = "{\"code\":0,\"data\":{\"projectId\":\"PROJECT_B\",\"regionId\":\"SHEN_TIE\",\"values\":{\"personnel.position.ttlSeconds\":\"" + ttl + "\"}}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        slowRefresh.start();
        SysEffectiveConfigClient client = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + slowRefresh.getAddress().getPort(), "svc-tok", "SCS", 2000, 1, 10, MAPPER);
        try {
            // 首次冷启动预热
            assertThat(client.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE")).isEqualTo(50L);
            assertThat(hits.get()).isEqualTo(1);

            // 等待 1s TTL 过期
            Thread.sleep(1150L);

            // 过期后再次读取：热路径立返旧快照 50，不阻塞等待 600ms 远端慢响应
            long t0 = System.nanoTime();
            long immediate = client.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE");
            long callMs = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(immediate).isEqualTo(50L);
            assertThat(callMs).as("热路径不得阻塞等待远端慢刷新").isLessThan(200L);

            // 等待后台异步刷新落盘后，读到新值 60
            long deadline = System.currentTimeMillis() + 2500L;
            long updated = immediate;
            while (System.currentTimeMillis() < deadline) {
                updated = client.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE");
                if (updated == 60L) break;
                Thread.sleep(80L);
            }
            assertThat(updated).isEqualTo(60L);
        } finally {
            client.shutdown();
            slowRefresh.stop(0);
        }
    }

    @Test
    @DisplayName("P1-12 / HC-03 CollisionService 联动步骤严格跟随 SYS 动态 warningThresholdM，不再写死 9.2m")
    void collisionLinkageFollowsDynamicWarningThreshold() throws Exception {
        HttpServer highWarn = startServer("""
                {"collision.distance.warningThresholdM":"15",
                 "collision.distance.severeThresholdM":"8",
                 "collision.distance.urgentThresholdM":"4"}
                """);
        HttpServer lowWarn = startServer("""
                {"collision.distance.warningThresholdM":"8",
                 "collision.distance.severeThresholdM":"5",
                 "collision.distance.urgentThresholdM":"2.5"}
                """);
        SysEffectiveConfigClient highClient = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + highWarn.getAddress().getPort(), "", "SCS", 1500, 30, MAPPER);
        SysEffectiveConfigClient lowClient = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + lowWarn.getAddress().getPort(), "", "SCS", 1500, 30, MAPPER);
        try {
            Clock clock = Clock.system(ZoneId.of("Asia/Shanghai"));
            DomainLivePublisher pub = new DomainLivePublisher(new WebSocketSessionRegistry(), MAPPER, clock, new LiveEventGate());
            var repo = Mockito.mock(com.bproject.safety.module.collision.repository.CollisionRepository.class);
            DemoCollisionDevice dev = new DemoCollisionDevice();
            dev.id = "VEH-07"; dev.name = "转运车"; dev.area = "作业区";
            DemoCollisionDevice rel = new DemoCollisionDevice();
            rel.id = "TIP-02"; rel.name = "自卸车"; rel.area = "作业区";
            Mockito.when(repo.findById("VEH-07")).thenReturn(Optional.of(dev));
            Mockito.when(repo.findById("TIP-02")).thenReturn(Optional.of(rel));
            Mockito.when(repo.save(Mockito.any())).thenAnswer(i -> i.getArgument(0));

            // warningM=15m 时，12.0m（> 9.2m 但 < 15.0m）必须触发 detect/alarm/driver
            CollisionService cHigh = new CollisionService(repo, Mockito.mock(com.bproject.safety.module.alert.service.AlertService.class),
                    pub, clock, new LiveEventGate());
            ReflectionTestUtils.setField(cHigh, "sysEffectiveConfigClient", highClient);
            cHigh.resetAllPairs();
            cHigh.applyExternalRadar(java.util.List.of(
                    new CollisionService.ExternalRadarReading("VEH-07", 12.0, 0.5, 90.0, "NORMAL")));
            var highSteps = cHigh.pair("VEH-07", null).steps();
            assertThat(highSteps).anyMatch(s -> "detect".equals(s.id()) && "success".equals(s.state()));

            // warningM=8m 时，9.0m（<= 9.2m 但 >= 8.0m 属 SAFE）不得误触发 detect
            CollisionService cLow = new CollisionService(repo, Mockito.mock(com.bproject.safety.module.alert.service.AlertService.class),
                    pub, clock, new LiveEventGate());
            ReflectionTestUtils.setField(cLow, "sysEffectiveConfigClient", lowClient);
            cLow.resetAllPairs();
            cLow.applyExternalRadar(java.util.List.of(
                    new CollisionService.ExternalRadarReading("VEH-07", 9.0, 0.5, 90.0, "NORMAL")));
            var lowSteps = cLow.pair("VEH-07", null).steps();
            assertThat(lowSteps).noneMatch(s -> "detect".equals(s.id()) && "success".equals(s.state()));
        } finally {
            highClient.shutdown();
            lowClient.shutdown();
            highWarn.stop(0);
            lowWarn.stop(0);
        }
    }

    @Test
    @DisplayName("P1-13 / HC-06 SYS 未下发 personnel.position.ttlSeconds 时保留本地 app.personnel.position-ttl-seconds，不被硬默认 30s 反杀")
    void sysWithoutPersonnelTtlKeyPreservesLocalConfiguredTtl() throws Exception {
        HttpServer partialSys = startServer("{\"monitor.heartbeat.intervalMs\":\"3000\"}");
        SysEffectiveConfigClient client = new SysEffectiveConfigClient(
                "http://127.0.0.1:" + partialSys.getAddress().getPort(), "", "SCS", 1500, 30, MAPPER);
        try {
            PersonnelRepository repo = Mockito.mock(PersonnelRepository.class);
            Clock clock = Clock.systemUTC();
            DomainLivePublisher pub = new DomainLivePublisher(new WebSocketSessionRegistry(), MAPPER, clock, new LiveEventGate());
            PersonnelPositionService service = new PersonnelPositionService(repo, pub, clock, null, 75L);
            ReflectionTestUtils.setField(service, "sysEffectiveConfigClient", client);

            Long effectiveMs = ReflectionTestUtils.invokeMethod(service, "effectiveTtlMillis");
            assertThat(effectiveMs).as("SYS 未下发 TTL 键时必须保留本地配置 75s").isEqualTo(75_000L);
        } finally {
            client.shutdown();
            partialSys.stop(0);
        }
    }

    @Test
    @DisplayName("契约一：业务隔离专口、独立令牌优先/兜底、configVersion/items 解析、7 项 scs.* 与 video.* 动态消费")
    void contract1BusinessParamsEndpointTokenFallbackAndAllScsVideoKeys() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> receivedToken = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> receivedPath = new java.util.concurrent.atomic.AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/sys/configs/business-params", ex -> {
            receivedToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            receivedPath.set(ex.getRequestURI().getPath());
            String body = """
                    {
                      "code": 0,
                      "data": {
                        "projectId": "PROJECT_B",
                        "regionId": "SHEN_TIE",
                        "subsystemCode": "SCS",
                        "configVersion": 1794677211000,
                        "items": [
                          {"key": "video.record.preEventSec", "value": "25"},
                          {"key": "video.record.postEventSec", "value": "45"}
                        ],
                        "values": {
                          "scs.collision.distance.warningThresholdM": "14.5",
                          "scs.collision.distance.severeThresholdM": "7.5",
                          "scs.collision.distance.urgentThresholdM": "3.5",
                          "scs.collision.distance.severeAlertThresholdM": "6.2",
                          "scs.personnel.position.ttlSeconds": "55",
                          "scs.alarm.pushMinLevel": "SERIOUS",
                          "scs.dts.pushMinLevel": "CRITICAL",
                          "collision.distance.warningThresholdM": "9.0",
                          "video.stream.preferProtocol": "WEBRTC",
                          "video.live.profile": "MAIN"
                        }
                      }
                    }
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.createContext("/api/v1/sys/configs/effective", ex -> {
            receivedToken.set(ex.getRequestHeaders().getFirst("X-SSO-Service-Token"));
            receivedPath.set(ex.getRequestURI().getPath());
            String body = "{\"code\":0,\"data\":{\"values\":{\"scs.alarm.pushMinLevel\":\"INFO\"}}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        SysEffectiveConfigClient primaryClient = new SysEffectiveConfigClient(
                base, "dedicated-sys-token", "legacy-iam-token",
                SysEffectiveConfigClient.DEFAULT_CONFIG_ENDPOINT, "SCS", 1500, 30, 10, MAPPER);
        SysEffectiveConfigClient fallbackTokenClient = new SysEffectiveConfigClient(
                base, "", "legacy-iam-token",
                "/api/v1/sys/configs/effective", "SCS", 1500, 30, 10, MAPPER);
        try {
            var snap = primaryClient.resolve("PROJECT_B", "SHEN_TIE", null);
            assertThat(receivedPath.get()).isEqualTo("/api/v1/sys/configs/business-params");
            assertThat(receivedToken.get()).isEqualTo("dedicated-sys-token");
            assertThat(snap.configVersion()).isEqualTo(1794677211000L);
            // scs.* 键优先于旧无前缀键
            assertThat(primaryClient.collisionDistanceThresholds("PROJECT_B", "SHEN_TIE"))
                    .containsExactly(14.5, 7.5, 3.5);
            assertThat(primaryClient.collisionSevereAlertThresholdM("PROJECT_B", "SHEN_TIE")).isEqualTo(6.2);
            assertThat(primaryClient.personnelPositionTtlSeconds("PROJECT_B", "SHEN_TIE", 30L)).isEqualTo(55L);
            assertThat(primaryClient.alarmPushMinLevel("PROJECT_B", "SHEN_TIE")).isEqualTo("SERIOUS");
            assertThat(primaryClient.dtsPushMinLevel("PROJECT_B", "SHEN_TIE")).isEqualTo("CRITICAL");
            assertThat(primaryClient.isAlarmPushEligible("WARNING", "PROJECT_B", "SHEN_TIE")).isFalse();
            assertThat(primaryClient.isAlarmPushEligible("SEVERE", "PROJECT_B", "SHEN_TIE")).isTrue();
            assertThat(primaryClient.isDtsPopupEligible("SEVERE", "PROJECT_B", "SHEN_TIE")).isFalse();
            assertThat(primaryClient.isDtsPopupEligible("URGENT", "PROJECT_B", "SHEN_TIE")).isTrue();
            // items 解析出的 video.record.preEventSec / postEventSec 生效并接入 VideoSegmentService
            assertThat(primaryClient.videoRecordPreEventSeconds("PROJECT_B", "SHEN_TIE", 15L)).isEqualTo(25L);
            assertThat(primaryClient.videoRecordPostEventSeconds("PROJECT_B", "SHEN_TIE", 30L)).isEqualTo(45L);
            assertThat(primaryClient.videoLiveProfile("PROJECT_B", "SHEN_TIE")).isEqualTo("MAIN");
            assertThat(primaryClient.videoPreferProtocol("PROJECT_B", "SHEN_TIE")).isEqualTo("WEBRTC");

            var videoSvc = new com.bproject.safety.module.video.VideoSegmentService(
                    null, MAPPER, Clock.systemUTC(), "CAD-ZSB-V1.1");
            ReflectionTestUtils.setField(videoSvc, "sysEffectiveConfigClient", primaryClient);
            var occurred = java.time.OffsetDateTime.parse("2026-12-25T10:00:00+08:00");
            var enriched = videoSvc.enrichReviewVideoIndex(java.util.Map.of(), "CR-02", occurred);
            assertThat(enriched.path("cameras").get(0).path("startTime").asText())
                    .isEqualTo(occurred.minusSeconds(25).toString());
            assertThat(enriched.path("cameras").get(0).path("endTime").asText())
                    .isEqualTo(occurred.plusSeconds(45).toString());

            // 独立令牌为空时回退 iam-service-token，且支持自定义 /configs/effective 向后兼容
            fallbackTokenClient.resolve("PROJECT_B", "SHEN_TIE", null);
            assertThat(receivedPath.get()).isEqualTo("/api/v1/sys/configs/effective");
            assertThat(receivedToken.get()).isEqualTo("legacy-iam-token");
            assertThat(fallbackTokenClient.alarmPushMinLevel("PROJECT_B", "SHEN_TIE")).isEqualTo("INFO");
        } finally {
            primaryClient.shutdown();
            fallbackTokenClient.shutdown();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("契约一：AlertLevelCompat 1:1 枚举兼容映射（INFO/NORMAL/LOW ~ CRITICAL/URGENT）")
    void alertLevelCompatMappings() {
        assertThat(AlertLevelCompat.toSysLevel("NORMAL")).isEqualTo("INFO");
        assertThat(AlertLevelCompat.toSysLevel("LOW")).isEqualTo("INFO");
        assertThat(AlertLevelCompat.toSysLevel("WARNING")).isEqualTo("WARNING");
        assertThat(AlertLevelCompat.toSysLevel("MEDIUM")).isEqualTo("WARNING");
        assertThat(AlertLevelCompat.toSysLevel("SEVERE")).isEqualTo("SERIOUS");
        assertThat(AlertLevelCompat.toSysLevel("HIGH")).isEqualTo("SERIOUS");
        assertThat(AlertLevelCompat.toSysLevel("URGENT")).isEqualTo("CRITICAL");
        assertThat(AlertLevelCompat.toSysLevel("CRITICAL")).isEqualTo("CRITICAL");

        assertThat(AlertLevelCompat.toScsRiskCode("INFO")).isEqualTo("NORMAL");
        assertThat(AlertLevelCompat.toScsRiskCode("WARNING")).isEqualTo("WARNING");
        assertThat(AlertLevelCompat.toScsRiskCode("SERIOUS")).isEqualTo("SEVERE");
        assertThat(AlertLevelCompat.toScsRiskCode("CRITICAL")).isEqualTo("URGENT");

        assertThat(AlertLevelCompat.toDtsSeverity("NORMAL")).isEqualTo("LOW");
        assertThat(AlertLevelCompat.toDtsSeverity("WARNING")).isEqualTo("MEDIUM");
        assertThat(AlertLevelCompat.toDtsSeverity("SEVERE")).isEqualTo("HIGH");
        assertThat(AlertLevelCompat.toDtsSeverity("URGENT")).isEqualTo("CRITICAL");

        assertThat(AlertLevelCompat.meetsMinLevel("NORMAL", "WARNING")).isFalse();
        assertThat(AlertLevelCompat.meetsMinLevel("WARNING", "WARNING")).isTrue();
        assertThat(AlertLevelCompat.meetsMinLevel("SEVERE", "SERIOUS")).isTrue();
        assertThat(AlertLevelCompat.meetsMinLevel("HIGH", "CRITICAL")).isFalse();
        assertThat(AlertLevelCompat.meetsMinLevel("URGENT", "CRITICAL")).isTrue();
    }

    @Test
    @DisplayName("P2 防御：callInBackgroundScope 异常时完整恢复外层请求上下文；triggerAsyncRefresh 拒收返回 null 不污染 inflight")
    void p2MicroDefensesScopeRestoreAndRejectedRefresh() {
        var outerReq = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/alerts");
        var attrs = new org.springframework.web.context.request.ServletRequestAttributes(outerReq);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(attrs);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    com.bproject.safety.config.ScsCentralScope.callInBackgroundScope(
                            new com.bproject.iam.context.ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS"),
                            () -> { throw new IllegalStateException("boom"); }))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(org.springframework.web.context.request.RequestContextHolder.getRequestAttributes())
                    .isSameAs(attrs);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }

        SysEffectiveConfigClient client = new SysEffectiveConfigClient(
                "http://127.0.0.1:1", "", "SCS", 300, 1, 10, MAPPER);
        java.util.concurrent.ExecutorService rejecting = Mockito.mock(java.util.concurrent.ExecutorService.class);
        Mockito.when(rejecting.isShutdown()).thenReturn(false);
        Mockito.doThrow(new java.util.concurrent.RejectedExecutionException("pool full"))
                .when(rejecting).execute(Mockito.any());
        ReflectionTestUtils.setField(client, "refreshExecutor", rejecting);
        ReflectionTestUtils.invokeMethod(client, "triggerAsyncRefresh", "PROJECT_B|SHEN_TIE|SCS", "PROJECT_B", "SHEN_TIE");
        @SuppressWarnings("unchecked")
        var inflight = (java.util.Map<?, ?>) ReflectionTestUtils.getField(client, "inflight");
        assertThat(inflight).isEmpty();
        client.shutdown();
    }
}
