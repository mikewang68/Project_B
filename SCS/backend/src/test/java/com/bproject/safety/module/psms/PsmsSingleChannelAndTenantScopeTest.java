package com.bproject.safety.module.psms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventGate;
import com.bproject.safety.common.realtime.WebSocketSessionRegistry;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.module.fence.repository.FenceRepository;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.FenceOperation;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OriginalOrderReviewInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.PermitRequestInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RevokePermitInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalInput;
import com.bproject.safety.module.zone.model.ZoneSnapshot;
import com.bproject.safety.module.zone.service.ZonePresenceService;
import com.bproject.safety.module.zone.service.ZoneStateService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * 方案 A 两项 P1 专项回归单测：
 * <ol>
 *   <li>P1-1：{@link PsmsPermitLedgerService#observeOccupancy} 单通道传感建模（LOADING-A 限位开关仅报
 *       {@code personnelWorking}；LOADING-B 位置传感器仅报 {@code vehiclePresent}）清场与占用/未知判定；</li>
 *   <li>P1-2：{@code svc-psms} 入站读库（{@link PsmsInspectionService} 与 {@link PsmsPermitLedgerService}）
 *       在 {@link ScsCentralScope#callInBackgroundScope} 隔离作用域内执行，且避开 {@link ZoneStateService#list()}
 *       的 JDBC 探测。</li>
 * </ol>
 */
@DisplayName("PSMS P1-1 单通道传感清场与 P1-2 svc-psms 多租户作用域回归测试")
class PsmsSingleChannelAndTenantScopeTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ScopeTriple EXPECTED_SCOPE = new ScopeTriple("PROJECT_B", "SHEN_TIE", "SCS");

    private static final class MutableClock extends Clock {
        private Instant current;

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

    @BeforeEach
    void setUp() {
        RequestContextHolder.resetRequestAttributes();
        clock = new MutableClock(Instant.parse("2026-12-28T04:00:00Z"));
        props = new PsmsIntegrationProperties();
        props.setEnabled(true);
        props.setProjectId("PROJECT_B");
        props.setRegionId("SHEN_TIE");
        props.setSiteId("SITE-ZSB-01");
        props.setPermitTtlSeconds(120);
        props.setSensorMaxAgeMs(30_000L);
        catalog = new PsmsSiteCatalog();
        scopeValidator = new PsmsScopeValidator(props);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        assertThat(ScsCentralScope.current()).isNull();
    }

    @Test
    @DisplayName("P1-1：LOADING-A 真实单通道快照（personnelWorking=false, vehiclePresent=null）正常发证与复查闭环，vehiclePresent=true 判占用，双 null 判未知")
    void loadingASingleChannelClearanceAndReview() {
        ZoneStateService zoneStateService = newZoneStateService();
        FenceRepository fenceRepo = mockEffectiveFences("FENCE-REBAR-CRANE-ZONE", "FENCE-REBAR-HANDOVER");
        ZonePresenceService presenceService = mock(ZonePresenceService.class);
        when(presenceService.list()).thenReturn(List.of());
        PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, clock);
        PsmsRevocationOutboxService outbox = mock(PsmsRevocationOutboxService.class);
        PsmsPermitLedgerService ledger = new PsmsPermitLedgerService(
                props, scopeValidator, catalog, signalService, outbox, zoneStateService, presenceService, fenceRepo, clock);

        signalService.receive(new ZoneSignalInput(
                "SIG-SC-A-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "TL-SC-A-01", 1, "A1", "P01", FenceOperation.ENABLE, "2026-12-28T12:00:00+08:00", null));

        // 1. 双 null -> UNKNOWN / INDETERMINATE
        zoneStateService.apply("LOADING-A", null, null, null, "限位开关未上报", true, true, true);
        var indet = ledger.requestPermit(permitInput("REQ-SC-A-NULL", "TL-SC-A-01", "A1", "P01", "CRANE-01", null));
        assertThat(indet.clearanceConclusion()).isEqualTo("UNKNOWN");
        assertThat(indet.permitStatus()).isEqualTo("INDETERMINATE");
        assertThat(indet.permitId()).isNull();

        // 2. LOADING-A 权威通道缺失（personnelWorking=null, vehiclePresent=false）-> 仍判 UNKNOWN
        zoneStateService.apply("LOADING-A", null, false, null, "权威人员通道缺失", true, true, true);
        var missingAuth = ledger.requestPermit(permitInput("REQ-SC-A-NOAUTH", "TL-SC-A-01", "A1", "P01", "CRANE-01", null));
        assertThat(missingAuth.clearanceConclusion()).isEqualTo("UNKNOWN");
        assertThat(missingAuth.permitStatus()).isEqualTo("INDETERMINATE");

        // 3. LOADING-A 真实单通道快照（personnelWorking=false, vehiclePresent=null）-> CLEAR / VALID
        zoneStateService.apply("LOADING-A", false, null, null, "限位开关单通道确认无人", true, true, true);
        var issued = ledger.requestPermit(permitInput("REQ-SC-A-OK", "TL-SC-A-01", "A1", "P01", "CRANE-01", null));
        assertThat(issued.clearanceConclusion()).isEqualTo("CLEAR");
        assertThat(issued.permitStatus()).isEqualTo("VALID");
        assertThat(issued.permitId()).isNotBlank();

        // 4. 撤销后以 LOADING-A 单通道快照复查 -> CLOSED_READY_FOR_REAPPLY
        clock.advance(Duration.ofSeconds(5));
        ledger.revokePermit(issued.permitId(), new RevokePermitInput(
                "REV-SC-A-1", "单通道复查验证撤销", "EV-SC-A-1", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "安全员"));
        clock.advance(Duration.ofSeconds(5));
        zoneStateService.apply("LOADING-A", false, null, null, "限位开关复查确认无人", true, true, true);
        String verifiedAt = OffsetDateTime.ofInstant(clock.instant(), SHANGHAI).toString();
        var review = ledger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                "REVW-SC-A-1", "TL-SC-A-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全复核岗",
                verifiedAt, "复核单-SC-01", 300));
        assertThat(review.reviewStatus()).isEqualTo("CLOSED_READY_FOR_REAPPLY");
        assertThat(review.reapplyAllowed()).isTrue();
        assertThat(review.observedOccupancy().occupancyConclusion()).isEqualTo("CLEAR");
        assertThat(review.observedOccupancy().personnelWorking()).isFalse();
        assertThat(review.observedOccupancy().vehiclePresent()).isNull();

        // 5. vehiclePresent=true（即使 personnelWorking=false）仍严格判 OCCUPIED / REJECTED
        zoneStateService.apply("LOADING-A", false, true, null, "车辆占用异常", true, true, true);
        var vehOcc = ledger.requestPermit(permitInput("REQ-SC-A-VEH", "TL-SC-A-01", "A1", "P01", "CRANE-01", issued.permitId()));
        assertThat(vehOcc.clearanceConclusion()).isEqualTo("OCCUPIED");
        assertThat(vehOcc.permitStatus()).isEqualTo("REJECTED");
        assertThat(vehOcc.permitId()).isNull();
    }

    @Test
    @DisplayName("P1-1：LOADING-B 真实单通道快照（personnelWorking=null, vehiclePresent=false）正常发证，权威通道缺失判未知，personnelWorking=true 判占用")
    void loadingBSingleChannelClearanceAndGuards() {
        ZoneStateService zoneStateService = newZoneStateService();
        FenceRepository fenceRepo = mockEffectiveFences("FENCE-TIPPER-ZONE", "FENCE-TIPPER-02", "FENCE-BULK-CRANE-ZONE");
        ZonePresenceService presenceService = mock(ZonePresenceService.class);
        when(presenceService.list()).thenReturn(List.of());
        PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, clock);
        PsmsRevocationOutboxService outbox = mock(PsmsRevocationOutboxService.class);
        PsmsPermitLedgerService ledger = new PsmsPermitLedgerService(
                props, scopeValidator, catalog, signalService, outbox, zoneStateService, presenceService, fenceRepo, clock);

        signalService.receive(new ZoneSignalInput(
                "SIG-SC-B-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "TL-SC-B-01", 1, "B1", "P03", FenceOperation.ENABLE, "2026-12-28T12:00:00+08:00", null));

        // 1. LOADING-B 权威车辆通道缺失（personnelWorking=false, vehiclePresent=null）-> UNKNOWN
        zoneStateService.apply("LOADING-B", false, null, null, "位置传感器无车辆状态", true, true, true);
        var missingVehicle = ledger.requestPermit(permitInput("REQ-SC-B-NOAUTH", "TL-SC-B-01", "B1", "P03", "TIP-02", null));
        assertThat(missingVehicle.clearanceConclusion()).isEqualTo("UNKNOWN");
        assertThat(missingVehicle.permitStatus()).isEqualTo("INDETERMINATE");

        // 2. LOADING-B 人员异常（personnelWorking=true, vehiclePresent=false）-> OCCUPIED
        zoneStateService.apply("LOADING-B", true, false, 3200, "人员信号异常", true, true, true);
        var personOcc = ledger.requestPermit(permitInput("REQ-SC-B-POCC", "TL-SC-B-01", "B1", "P03", "TIP-02", null));
        assertThat(personOcc.clearanceConclusion()).isEqualTo("OCCUPIED");
        assertThat(personOcc.permitStatus()).isEqualTo("REJECTED");

        // 3. LOADING-B 真实单通道快照（personnelWorking=null, vehiclePresent=false）-> CLEAR / VALID
        zoneStateService.apply("LOADING-B", null, false, 8500, "位置传感器单通道确认无车", true, true, true);
        var issued = ledger.requestPermit(permitInput("REQ-SC-B-OK", "TL-SC-B-01", "B1", "P03", "TIP-02", null));
        assertThat(issued.clearanceConclusion()).isEqualTo("CLEAR");
        assertThat(issued.permitStatus()).isEqualTo("VALID");
        assertThat(issued.permitId()).isNotBlank();

        // 4. 未知/未归类双通道区域：保守要求双通道均为 false
        ZoneSnapshot genericOnlyOne = new ZoneSnapshot("CUSTOM-Z", "自定义区", "双通道", false, null, null, "ok", "2026-12-28T12:00:00+08:00", true);
        ZoneSnapshot genericBothFalse = new ZoneSnapshot("CUSTOM-Z", "自定义区", "双通道", false, false, null, "ok", "2026-12-28T12:00:00+08:00", true);
        assertThat(PsmsPermitLedgerService.isAuthoritativeSensorClear(null, genericOnlyOne, true)).isFalse();
        assertThat(PsmsPermitLedgerService.isAuthoritativeSensorClear(null, genericBothFalse, true)).isTrue();
    }

    @Test
    @DisplayName("P1-2：svc-psms 入站调用（ScsCentralScope.current()==null）查询告警、围栏、在场人数均绑定 (PROJECT_B, SHEN_TIE, SCS) 作用域，且不波及 ZoneStateService.list()")
    void svcPsmsReadsExecuteInsideScopedBackgroundContextWithoutBreakingZoneState() {
        assertThat(ScsCentralScope.current()).isNull();

        // 1. PsmsInspectionService：findBySourceEventId（含 id 命中、dedupKey 命中、404 异常）与 list 均在目标租户作用域执行
        List<UserContext> alertContexts = new ArrayList<>();
        AlertRepository alertRepo = mock(AlertRepository.class);
        DemoAlert inspAlert = new DemoAlert();
        inspAlert.id = "ALM-SCOPE-01";
        inspAlert.source = "现场上报";
        inspAlert.ruleId = "MOBILE_HAZARD";
        inspAlert.dedupKey = "MOBILE_HAZARD:SCOPE-EV-01";
        inspAlert.statusCode = "PENDING_CONFIRM";
        inspAlert.area = "龙门吊作业区";
        inspAlert.target = "CRANE-01";
        inspAlert.title = "作用域隔离巡检测试";

        when(alertRepo.findById(anyString())).thenAnswer(inv -> {
            alertContexts.add(ScsCentralScope.current());
            return "ALM-SCOPE-01".equals(inv.getArgument(0)) ? Optional.of(inspAlert) : Optional.empty();
        });
        when(alertRepo.findInspectionCandidates(any())).thenAnswer(inv -> {
            alertContexts.add(ScsCentralScope.current());
            String key = inv.getArgument(0);
            return key == null || key.equals(inspAlert.dedupKey) ? List.of(inspAlert) : List.of();
        });

        PsmsInspectionService inspectionService = new PsmsInspectionService(alertRepo, catalog, scopeValidator);
        var byId = inspectionService.findBySourceEventId("ALM-SCOPE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01");
        assertThat(byId.sourceEventId()).isEqualTo("ALM-SCOPE-01");
        assertThat(ScsCentralScope.current()).isNull();

        var byDedup = inspectionService.findBySourceEventId("MOBILE_HAZARD:SCOPE-EV-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01");
        assertThat(byDedup.sourceEventId()).isEqualTo("MOBILE_HAZARD:SCOPE-EV-01");
        assertThat(ScsCentralScope.current()).isNull();

        var listed = inspectionService.list("PROJECT_B", "SHEN_TIE", "SITE-ZSB-01");
        assertThat(listed).hasSize(1);
        assertThat(ScsCentralScope.current()).isNull();

        assertThatThrownBy(() -> inspectionService.findBySourceEventId("NON-EXISTENT", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01"))
                .isInstanceOf(ApiException.class);
        assertThat(ScsCentralScope.current()).isNull();

        verify(alertRepo, never()).findAll();
        // 每次 AlertRepository 读取都必须处于 SCOPED (PROJECT_B, SHEN_TIE, SCS) 作用域
        assertThat(alertContexts).hasSizeGreaterThanOrEqualTo(5);
        for (UserContext ctx : alertContexts) {
            assertExpectedPsmsScope(ctx);
        }

        // 2. PsmsPermitLedgerService：fenceRepository.findAll() 与 zonePresenceService.list() 绑定目标租户作用域，
        //    同时 ZoneStateService.list()（无 centralReferences Bean 时）不受背景作用域干扰
        List<UserContext> fenceContexts = new ArrayList<>();
        List<UserContext> presenceContexts = new ArrayList<>();
        AtomicReference<UserContext> zoneStateContext = new AtomicReference<>();

        FenceRepository fenceRepo = mock(FenceRepository.class);
        when(fenceRepo.findAll()).thenAnswer(inv -> {
            fenceContexts.add(ScsCentralScope.current());
            DemoFence f = new DemoFence();
            f.id = "FENCE-REBAR-CRANE-ZONE";
            f.statusCode = FenceStatuses.EFFECTIVE;
            return List.of(f);
        });

        ZonePresenceService presenceService = mock(ZonePresenceService.class);
        when(presenceService.list()).thenAnswer(inv -> {
            presenceContexts.add(ScsCentralScope.current());
            return List.of();
        });

        ZoneStateService zoneStateService = new ZoneStateService(
                new DomainLivePublisher(new WebSocketSessionRegistry(), new ObjectMapper(), clock, new LiveEventGate()),
                clock) {
            @Override
            public synchronized List<ZoneSnapshot> list() {
                zoneStateContext.set(ScsCentralScope.current());
                return super.list();
            }
        };
        zoneStateService.apply("LOADING-A", false, null, null, "限位开关确认无人", true, true, true);

        PsmsZoneSignalService signalService = new PsmsZoneSignalService(scopeValidator, catalog, clock);
        signalService.receive(new ZoneSignalInput(
                "SIG-SCOPE-1", "PSMS", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "TL-SCOPE-01", 1, "A1", "P01", FenceOperation.ENABLE, "2026-12-28T12:00:00+08:00", null));
        PsmsRevocationOutboxService outbox = mock(PsmsRevocationOutboxService.class);
        PsmsPermitLedgerService ledger = new PsmsPermitLedgerService(
                props, scopeValidator, catalog, signalService, outbox, zoneStateService, presenceService, fenceRepo, clock);

        var issued = ledger.requestPermit(permitInput("REQ-SCOPE-1", "TL-SCOPE-01", "A1", "P01", "CRANE-01", null));
        assertThat(issued.permitStatus()).isEqualTo("VALID");
        assertThat(ScsCentralScope.current()).isNull();
        assertThat(zoneStateContext.get()).isNull();
        assertThat(fenceContexts).hasSize(1);
        assertExpectedPsmsScope(fenceContexts.get(0));
        assertThat(presenceContexts).hasSize(1);
        assertExpectedPsmsScope(presenceContexts.get(0));

        // 撤销后原单复查同样绑定作用域查询 zonePresenceService，且不干扰 zoneStateService
        clock.advance(Duration.ofSeconds(5));
        ledger.revokePermit(issued.permitId(), new RevokePermitInput(
                "REV-SCOPE-1", "作用域复查撤销", "EV-SCOPE-1", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01", "安全员"));
        clock.advance(Duration.ofSeconds(5));
        zoneStateService.apply("LOADING-A", false, null, null, "复查确认无人", true, true, true);
        String verifiedAt = OffsetDateTime.ofInstant(clock.instant(), SHANGHAI).toString();
        var review = ledger.submitOriginalOrderReview(issued.permitId(), new OriginalOrderReviewInput(
                "REVW-SCOPE-1", "TL-SCOPE-01", "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                List.of("RECT-1"), List.of("FIELD-1"), "安全主管", "现场安全复核岗",
                verifiedAt, "复核单-SCOPE-01", 300));
        assertThat(review.reapplyAllowed()).isTrue();
        assertThat(ScsCentralScope.current()).isNull();
        assertThat(zoneStateContext.get()).isNull();
        assertThat(presenceContexts).hasSize(2);
        assertExpectedPsmsScope(presenceContexts.get(1));
    }

    private ZoneStateService newZoneStateService() {
        return new ZoneStateService(
                new DomainLivePublisher(new WebSocketSessionRegistry(), new ObjectMapper(), clock, new LiveEventGate()),
                clock);
    }

    private static FenceRepository mockEffectiveFences(String... fenceIds) {
        FenceRepository repo = mock(FenceRepository.class);
        List<DemoFence> fences = new ArrayList<>();
        for (String id : fenceIds) {
            DemoFence f = new DemoFence();
            f.id = id;
            f.statusCode = FenceStatuses.EFFECTIVE;
            fences.add(f);
        }
        when(repo.findAll()).thenReturn(fences);
        return repo;
    }

    private static PermitRequestInput permitInput(String requestId, String taskId, String areaCode,
                                                  String workPosition, String deviceId, String originalPermitId) {
        return new PermitRequestInput(
                requestId, taskId, 1, "工序组织", "卸车",
                areaCode, workPosition, deviceId,
                "PROJECT_B", "SHEN_TIE", "SITE-ZSB-01",
                "2026-12-28T12:00:00+08:00", originalPermitId);
    }

    private static void assertExpectedPsmsScope(UserContext ctx) {
        assertThat(ctx).isNotNull();
        assertThat(ctx.scopeMode()).isEqualTo(ScopeSql.Mode.SCOPED);
        assertThat(ctx.activeScope()).containsExactly(EXPECTED_SCOPE);
    }
}
