package com.bproject.ehm.processflow.application;

import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.AssetRepository;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.monitoring.domain.model.PointQualitySnapshot;
import com.bproject.ehm.monitoring.domain.model.QualityStatus;
import com.bproject.ehm.monitoring.ports.PointQualityRepository;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.EhmBusinessPermissions;
import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.ehm.platform.security.EhmSsoSessions;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.processflow.adapter.out.opengauss.ScopedProcessCheckRepository;
import com.bproject.ehm.shared.error.DomainConflictException;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static com.bproject.ehm.processflow.application.ProcessCheck.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProcessCheckServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-12T03:00:00Z");
    private static final String ROUTE = "/api/ehm/v1/process-checks";
    private static final String REQUEST = "request-1001";
    private static final String TASK = "任务-8001";
    private static final String ASSET = "CRANE-01";
    private static final String POINT = "CRANE-01-TEMP";
    private static final String PROJECT = "PROJECT_B";
    private static final String OPERATOR = "operator-01";
    private AssetRepository assets;
    private MeasurementPointRepository points;
    private PointQualityRepository qualities;
    private ProcessCheckService service;

    @BeforeEach
    void h2Fixture() {
        var json = new ObjectMapper().findAndRegisterModules();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
            CREATE TABLE aggregate_store (project_id VARCHAR(64), region_id VARCHAR(64),
            subsystem_code VARCHAR(64), aggregate_type VARCHAR(64), aggregate_id VARCHAR(192),
            payload TEXT, updated_at TIMESTAMP WITH TIME ZONE,
            PRIMARY KEY (project_id, region_id, subsystem_code, aggregate_type, aggregate_id))
            """);
        var store = new OpenGaussJsonStore(jdbc, json, "PUBLIC", "aggregate_store", false);
        assets = mock(AssetRepository.class);
        points = mock(MeasurementPointRepository.class);
        qualities = mock(PointQualityRepository.class);
        service = new ProcessCheckService(json, new ScopedProcessCheckRepository(store), assets, points,
                qualities, "UNASSIGNED", Clock.fixed(NOW, ZoneOffset.UTC));
        when(assets.findByCode(ASSET)).thenReturn(Optional.of(Asset.create(ASSET,"样本安全检查设备","起重机","试验区",null,null,NOW)));
        when(points.findEnabledCodesByAssetCode(ASSET)).thenReturn(List.of(POINT));
        when(points.findActiveByCodes(List.of(POINT))).thenReturn(List.of(
                MeasurementPoint.create(POINT, ASSET, "MOTOR", "温度", "TEMP", "°C", "TEST",
                        "unmapped", 5, 0.0, 100.0, true, NOW)));
    }

    @Test
    void capturesOnlyServerEvidenceAndReplayUsesFrozenSnapshot() throws Exception {
        when(qualities.findByPointCodes(List.of(POINT))).thenReturn(List.of(quality(ASSET,NOW.minusSeconds(2),55)));
        try (var p=ProjectContext.bind(PROJECT); var c=EhmCentralScope.bind(context("ZONE_A",false))) {
            var actual = service.record(device(REQUEST,Line.STEEL,Node.EQUIPMENT_STATE_RECORD,""), OPERATOR);
            assertEquals(Status.OBSERVATION_RECORDED, actual.status());
            assertEquals(55d, actual.evidence().get(0).value());
            assertTrue(actual.advisoryOnly());
            assertEquals("ZONE_A", actual.regionId());
            assertEquals(NOW.minusSeconds(2), actual.evidence().get(0).sourceTimestamp());
            assertEquals(NOW.plusSeconds(28), actual.evidence().get(0).validUntil());
            assertEquals(List.of(Reason.EXTERNAL_TASK_NOT_VERIFIED), actual.reasonCodes());
            when(qualities.findByPointCodes(List.of(POINT))).thenReturn(List.of(quality(ASSET,NOW.minusSeconds(1),60)));
            assertEquals(actual, service.record(device(REQUEST,Line.STEEL,Node.EQUIPMENT_STATE_RECORD,""), OPERATOR));
            assertEquals(List.of(actual), service.recent(Line.STEEL,TASK,10));
            assertTrue(service.recent(Line.POWDER,TASK,10).isEmpty());
            assertTrue(service.recent(Line.STEEL,"任务-8002",10).isEmpty());
            assertThrows(DomainConflictException.class,
                    () -> service.record(device(REQUEST,Line.STEEL,Node.EQUIPMENT_STATE_RECORD,"changed"), OPERATOR));
            assertThrows(DomainConflictException.class,
                    () -> service.record(device(REQUEST,Line.STEEL,Node.EQUIPMENT_STATE_RECORD,""), "different-operator"));
        }
    }

    @Test
    void warehouseAndFieldChecksNeverInferApprovalOrFeedbackFromPointValues() {
        when(qualities.findByPointCodes(List.of(POINT))).thenReturn(List.of(quality(ASSET,NOW.minusSeconds(2),45)));
        for (var node:List.of(Node.UNLOADING_EQUIPMENT_CHECK,Node.LOADING_EQUIPMENT_CHECK,Node.SHUTDOWN_RESET_REVIEW,Node.CLOSURE_REVIEW)) {
            var result = service.record(device(REQUEST+"-"+node.name(),Line.STEEL,node,
                    "已下达关闭指令"), OPERATOR);
            assertEquals(Status.PENDING_REVIEW, result.status());
            assertTrue(result.reasonCodes().contains(Reason.FIELD_FEEDBACK_REQUIRED));
            assertTrue(result.advisoryOnly());
        }
        var result = service.record(device(REQUEST,Line.POWDER,Node.SILO_STATE_CHECK,""), OPERATOR);
        assertEquals(Status.PENDING_REVIEW,result.status());
        assertTrue(result.reasonCodes().contains(Reason.WAREHOUSE_FACT_REQUIRED));
        assertTrue(result.reasonCodes().contains(Reason.SILO_ASSET_TYPE_UNVERIFIED));
        assertTrue(result.evidence().isEmpty(), "Crane point evidence must not be attached as silo data");
    }

    @Test
    void missingStaleAndWrongAssetValuesCannotBePresentedAsGoodEvidence() {
        var input = device(REQUEST,Line.POWDER,Node.PROCESS_EQUIPMENT_RECORD,"");
        var missing = service.record(input,OPERATOR);
        assertEquals(Status.PENDING_REVIEW,missing.status());
        assertEquals("MISSING", missing.evidence().get(0).quality());
        assertNull(missing.evidence().get(0).value());
        when(qualities.findByPointCodes(List.of(POINT))).thenReturn(List.of(quality(ASSET,NOW.minusSeconds(31),83)));
        var stale = service.record(device(REQUEST+"-S",Line.POWDER,Node.EQUIPMENT_STATE_RECORD,""),OPERATOR);
        assertEquals(Status.PENDING_REVIEW,stale.status());
        assertTrue(stale.reasonCodes().contains(Reason.STALE_SOURCE_DATA));
        assertNull(stale.evidence().get(0).value());
        when(qualities.findByPointCodes(List.of(POINT))).thenReturn(List.of(quality("WRONG-ASSET",NOW.minusSeconds(1),83)));
        var conflict = service.record(device(REQUEST+"-C",Line.POWDER,Node.EQUIPMENT_STATE_RECORD,""),OPERATOR);
        assertEquals(Status.PENDING_REVIEW, conflict.status());
        assertTrue(conflict.reasonCodes().contains(Reason.CONFLICTING_SOURCE_DATA));
        assertNull(conflict.evidence().get(0).value());
        assertNull(conflict.evidence().get(0).sourceTimestamp());
    }

    @Test
    void regionHistoryReadonlyAndMultiregionAreEnforced() throws Exception {
        try (var p=ProjectContext.bind(PROJECT); var c=EhmCentralScope.bind(context("ZONE_A",false))) {
            service.record(vehicle(REQUEST,Inspection.DEFECT,NOW,"划痕待进一步检查"),OPERATOR);
        }
        try (var p=ProjectContext.bind(PROJECT); var c=EhmCentralScope.bind(context("ZONE_B",false))) {
            assertTrue(service.recent(Line.STEEL,TASK,10).isEmpty());
            service.record(vehicle(REQUEST,Inspection.NO_DEFECT,NOW,"本次外观未见明显异常"),OPERATOR);
        }
        try (var p=ProjectContext.bind(PROJECT); var c=EhmCentralScope.bind(context("ZONE_A",true))) {
            assertEquals(Status.EXCEPTION_RECORDED, service.recent(Line.STEEL,TASK,1).get(0).status());
            var exception = assertThrows(ResponseStatusException.class, () -> service.record(vehicle(REQUEST+"-1",
                    Inspection.NO_DEFECT,NOW,"外观记录"),OPERATOR));
            assertEquals(403,exception.getStatusCode().value());
        }
        try (var p=ProjectContext.bind(PROJECT); var c=EhmCentralScope.bind(context("ZONE_A",false,"ZONE_B"))) {
            assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.recent(Line.STEEL,TASK,10)).getStatusCode().value());
            assertEquals(403, assertThrows(ResponseStatusException.class, () -> service.record(vehicle(REQUEST,Inspection.DEFECT,NOW,"外观记录"),OPERATOR)).getStatusCode().value());
        }
        assertTrue(service.recent(Line.STEEL,TASK,10).isEmpty());
    }

    @Test
    void invalidLineFutureObservationAndArchivedAssetAreRejectedBeforeStore() {
        assertEquals(400, assertThrows(ResponseStatusException.class, () ->
            service.record(device(REQUEST,Line.POWDER,Node.CLOSURE_REVIEW,""),OPERATOR)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () ->
            service.record(vehicle(REQUEST,Inspection.NO_DEFECT,NOW.plusSeconds(1),"时间在未来"),OPERATOR)).getStatusCode().value());
        when(assets.findByCode(ASSET)).thenReturn(Optional.of(Asset.create(ASSET, "设备", "起重机","试验区",null,null,NOW).archive(NOW)));
        assertEquals(404, assertThrows(ResponseStatusException.class, () ->
            service.record(device(REQUEST,Line.STEEL,Node.EQUIPMENT_STATE_RECORD,""),OPERATOR)).getStatusCode().value());
        assertTrue(service.recent(Line.STEEL,TASK,10).isEmpty());
    }

    @Test
    void exactCentralAndNativePermissionsRequiredForTheLocalRoute() {
        var c = context("ZONE_A",false);
        var a = actor(c,Set.of("ehealth:maint:check:view","ehealth:maint:check:execute"));
        assertTrue(EhmBusinessPermissions.permits(a,"GET",ROUTE));
        assertTrue(EhmBusinessPermissions.permits(a,"POST",ROUTE));
        assertFalse(EhmBusinessPermissions.permits(a,"POST",ROUTE+"/release"));
        assertFalse(EhmBusinessPermissions.permits(a,"DELETE",ROUTE));
        assertFalse(EhmBusinessPermissions.permits(actor(c, Set.of("ehealth:maint:check:view")),"POST",ROUTE));
        assertFalse(EhmBusinessPermissions.permits(actor(context("ZONE_A",true),Set.of("ehealth:maint:check:execute")),"POST",ROUTE));
        assertFalse(EhmBusinessPermissions.permits(actor(c,Set.of("ehealth:asset:archive:view")),"GET",ROUTE));
    }

    private static EhmSsoSessions.Actor actor(UserContext c, Set<String> p) {
        return new EhmSsoSessions.Actor("subject",OPERATOR,"USER","session",c.readOnly(),Set.of(PROJECT),p,false,c);
    }

    private static PointQualitySnapshot quality(String asset, Instant source, double value) {
        return new PointQualitySnapshot(POINT,asset,QualityStatus.GOOD,value,source,source,NOW,"",0,1L);
    }

    private static Submission device(String id,Line line,Node node,String note) {
        return new Submission(id,line,node,TASK,ASSET,null,null,null,note);
    }

    private static Submission vehicle(String id,Inspection inspection,Instant observed,String note) {
        return new Submission(id,Line.STEEL,Node.VEHICLE_EXTERIOR_INSPECTION,TASK,null,"TRAIN-BOX-01",inspection,observed,note);
    }

    private static UserContext context(String region, boolean readOnly, String... otherRegions) {
        List<ScopeTriple> tuples = new ArrayList<>(List.of(new ScopeTriple(PROJECT,region,"EHMS")));
        for (String item : otherRegions) tuples.add(new ScopeTriple(PROJECT,item,"EHMS"));
        var f = ScopeSql.build(ScopeSql.Mode.SCOPED,tuples);
        return new UserContext(2,"subject",OPERATOR,"subject",OPERATOR,"L4_OPERATOR",readOnly,"EHMS",PROJECT,region,"EHMS",ScopeSql.Mode.SCOPED,
                tuples,tuples,Set.of(),Set.of("EHMS:inspection"),Map.of("EHMS:inspection",Set.of("VIEW","CONFIRM")), Set.of(),"1",
                f.my_info(),f.my_project_zone_info(),f.my_info_template(),f.my_project_zone_info_template(),f.scope_params());
    }
}
