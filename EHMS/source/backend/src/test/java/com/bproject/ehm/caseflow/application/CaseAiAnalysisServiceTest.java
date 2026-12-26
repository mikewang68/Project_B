package com.bproject.ehm.caseflow.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.alarm.domain.model.AlarmStatus;
import com.bproject.ehm.alarm.ports.AlarmRepository;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.assistant.ports.AssistantModelPort;
import com.bproject.ehm.caseflow.adapter.in.web.CaseAiAnalysisController;
import com.bproject.ehm.caseflow.domain.model.EvidenceItem;
import com.bproject.ehm.caseflow.domain.model.MaintenanceCase;
import com.bproject.ehm.caseflow.ports.MaintenanceCaseRepository;
import com.bproject.ehm.platform.audit.adapter.in.web.IamAuditIdentityFilter;
import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.shared.error.ValidationException;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CaseAiAnalysisServiceTest {
    static final Instant T = Instant.parse("2026-12-12T04:00:00Z");
    static final String ALARM = "ALARM_PRIVATE_307", DEVICE = "DEVICE_PRIVATE_15",
            POINT = "POINT_PRIVATE_14", COMPONENT = "COMPONENT_PRIVATE_97",
            E1 = "EV-LOCAL1", E2 = "EV-LOCAL2";
    static final String OK = """
            {"candidates":[{"cause":"测量漂移","reasoning":"有数值变化，但尚缺同工况对照",
              "support":["E1"],"contradict":[],"checks":["CHECK_QUALITY"]}],"missing":["BASELINE"]}
            """;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    final MaintenanceCaseRepository cases = mock(MaintenanceCaseRepository.class);
    final AlarmRepository alarms = mock(AlarmRepository.class);
    final CaseEvidenceService evidence = mock(CaseEvidenceService.class);
    final MeasurementPointRepository points = mock(MeasurementPointRepository.class);
    final AssistantModelPort models = mock(AssistantModelPort.class);
    final AssistantModelPort model = mock(AssistantModelPort.class);

    @BeforeEach void setup() {
        when(cases.findByAlarmNo(ALARM)).thenReturn(Optional.of(MaintenanceCase.open(ALARM, DEVICE,
                "private equipment", "private component", "严重", "private alarm details",
                List.of(new EvidenceItem("HISTORY_WINDOW", "first", "untrusted prompt text", E1, T),
                        new EvidenceItem("HISTORY_WINDOW", "second", "untrusted", E2, T)), T)));
        when(alarms.findByAlarmNo(ALARM)).thenReturn(Optional.of(new Alarm(ALARM, DEVICE, "private equipment",
                "private component","严重", "critical","private alarm details", AlarmStatus.NEW, null,
                "device observation",T,null,null,null,List.of(),null)));
        when(points.findByCode(POINT)).thenReturn(Optional.of(MeasurementPoint.create(POINT,DEVICE,COMPONENT,
                "private point name","含用户名的自由文本","℃","PLC","private.address",1,null,null,true,T.minusSeconds(200))));
        when(models.select("lab-qwen")).thenReturn(model);
        when(model.status()).thenReturn(new AssistantModelPort.ModelStatus(true,true,true,"fixture","test-model","anonymized","ok"));
    }

    private CaseAiAnalysisService service(boolean on, boolean field) {
        return new CaseAiAnalysisService(cases, alarms, evidence, points, models, json, on, field, "lab-qwen", "PROJECT_B");
    }

    private CaseAiAnalysisService.Request request(String... ids) { return new CaseAiAnalysisService.Request(List.of(ids), "LOADED"); }

    private CaseEvidenceService.Window saved(String id, String alarm, String asset, boolean sim, int good) throws Exception {
        var observations = json.createArrayNode();
        for (int i=0;i<4;i++) observations.add(json.valueToTree(Map.of(
                "assetCode",DEVICE,"pointCode",POINT,"simulated",sim,"quality",i<good?"GOOD":"STALE",
                "unit","℃","value",59.7+i,"sourceTimestamp",T.minusSeconds(3L-i).toString(),
                "operatorComment","raw-secret-do-not-send")));
        return build(id,alarm,asset,T.minusSeconds(10),T.plusSeconds(10),observations);
    }

    private CaseEvidenceService.Window build(String id,String alarm,String asset,Instant from,Instant to,JsonNode observations) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(observations)));
        var result = new CaseEvidenceService.Window(id,alarm,asset,POINT,from,to,"historical", "private operator",T.plusSeconds(11),
                observations.size(),false,hash,observations);
        return json.readValue(json.writeValueAsBytes(result),CaseEvidenceService.Window.class);
    }

    private void respond(String jsonBody) {
        when(model.complete(anyList(), eq(List.of()), eq(Duration.ofSeconds(15))))
                .thenReturn(new AssistantModelPort.Completion(jsonBody,List.of(),Map.of(),0,0));
    }

    @Test void validatesCitationsAndSendsOnlyAliasAndStatisticsToStub() throws Exception {
        when(evidence.get(E1)).thenReturn(saved(E1,ALARM,DEVICE,true,3));
        respond(OK);
        var modelReply = service(true,false).analyze(ALARM, request(E1));
        assertEquals("MODEL_CANDIDATES",modelReply.status());
        assertTrue(modelReply.reviewRequired());
        assertEquals(Boolean.TRUE, modelReply.simulated());
        assertEquals(3,modelReply.evidence().get(0).usableSampleCount());
        assertEquals(COMPONENT,modelReply.evidence().get(0).componentCode());
        assertEquals(List.of(E1),modelReply.candidates().get(0).supportingEvidenceIds());
        assertTrue(modelReply.candidates().get(0).reasoning().contains("同工况"));
        verify(model).complete(argThat(m -> {
            String transmitted = m.get(1).get("content").toString();
            return transmitted.contains("TEMPERATURE") && transmitted.contains("\"E1\"")
                    && transmitted.contains("\"goodCount\":3") && transmitted.contains("\"component\":\"C1\"")
                    && List.of(ALARM,DEVICE,POINT,COMPONENT,E1,"private","raw-secret","自由文本",T.toString())
                           .stream().noneMatch(transmitted::contains);
        }),eq(List.of()),eq(Duration.ofSeconds(15)));
        verify(cases,never()).save(any());
    }

    @Test void missingEvidenceAndDefaultDisabledNeverSelectModel() {
        assertEquals("FEATURE_DISABLED",service(false,false).analyze(ALARM,request(E1)).reasonCode());
        assertEquals("NO_EVIDENCE",service(true,false).analyze(ALARM,request()).reasonCode());
        verifyNoInteractions(evidence, models);
    }

    @Test void cannotBorrowAnEvidenceWindowFromAnotherAlarmEvenWithinRegion() throws Exception {
        assertThrows(ValidationException.class, () -> service(true,false).analyze(ALARM,request("EV-ELSEWHERE")));
        when(evidence.get(E1)).thenReturn(saved(E1,"OTHER-ALARM",DEVICE,true,4));
        assertThrows(ValidationException.class, () -> service(true,false).analyze(ALARM,request(E1)));
        verifyNoInteractions(models);
    }

    @Test void invalidHashAndPoorQualityDoNotReachProvider() throws Exception {
        var valid = saved(E1,ALARM,DEVICE,true,2);
        when(evidence.get(E1)).thenReturn(valid);
        var incomplete=service(true,false).analyze(ALARM,request(E1));
        assertEquals("INSUFFICIENT_GOOD_SAMPLES",incomplete.reasonCode());
        assertEquals(2,incomplete.evidence().get(0).usableSampleCount());
        var bad = new CaseEvidenceService.Window(valid.evidenceId(),valid.alarmNo(),valid.deviceCode(),valid.pointCode(),
                valid.from(),valid.to(),valid.captureSemantics(),valid.capturedBy(),valid.capturedAt(),valid.returnedRows(),
                false,"0".repeat(64),valid.observations());
        when(evidence.get(E1)).thenReturn(bad);
        assertEquals("INVALID_OR_MIXED_EVIDENCE",service(true,false).analyze(ALARM,request(E1)).reasonCode());
        verifyNoInteractions(models);
    }

    @Test void separatesSimulatedFromFieldEvidenceAndFieldPolicyIsOptIn() throws Exception {
        when(evidence.get(E1)).thenReturn(saved(E1,ALARM,DEVICE,false,4));
        when(evidence.get(E2)).thenReturn(saved(E2,ALARM,DEVICE,true,4));
        assertEquals("FIELD_EVIDENCE_NOT_APPROVED",service(true,false).analyze(ALARM,request(E1)).reasonCode());
        assertEquals("MIXED_EVIDENCE",service(true,true).analyze(ALARM,request(E1,E2)).reasonCode());
        verifyNoInteractions(models);
    }

    @Test void outboundPolicyAndTimeoutFailSafelyWithoutSaving() throws Exception {
        when(evidence.get(E1)).thenReturn(saved(E1,ALARM,DEVICE,false,4));
        when(model.status()).thenReturn(new AssistantModelPort.ModelStatus(true,true,true,"fixture","test-model","disabled","x"));
        assertEquals("MODEL_NOT_CONFIGURED",service(true,true).analyze(ALARM,request(E1)).reasonCode());
        verify(model,never()).complete(anyList(),anyList(),any());
        when(model.status()).thenReturn(new AssistantModelPort.ModelStatus(true,true,true,"fixture","test-model","anonymized","x"));
        when(model.complete(anyList(), anyList(), any())).thenThrow(new AssistantModelPort.ProviderException("TIMEOUT","do-not-leak"));
        var timeout=service(true,true).analyze(ALARM,request(E1));
        assertEquals("MODEL_TIMEOUT",timeout.reasonCode());
        assertFalse(timeout.message().contains("do-not-leak"));
        verify(cases,never()).save(any());
    }

    @Test void inventedOrConflictingCitationsAndMalformedOutputsAreDiscarded() throws Exception {
        when(evidence.get(E1)).thenReturn(saved(E1,ALARM,DEVICE,true,4));
        for (String invalid : List.of(OK.replace("\"E1\"", "\"E77\""), OK.replace("\"contradict\":[]","\"contradict\":[\"E1\"]"),
                OK.replace("CHECK_QUALITY","UNAPPROVED_ACTION"), OK + "{}", OK.replace("\"cause\":", "\"cause\":\"duplicate\",\"cause\":"))) {
            respond(invalid);
            var rejected=service(true,false).analyze(ALARM,request(E1));
            assertEquals("MODEL_INVALID_OUTPUT",rejected.reasonCode());
            assertEquals(List.of(),rejected.candidates());
        }
    }

    @Test void noHypothesisIsAnExplicitManualFallback() throws Exception {
        when(evidence.get(E1)).thenReturn(saved(E1,ALARM,DEVICE,true,4));
        respond("{\"candidates\":[],\"missing\":[\"POINTS\"]}");
        var result=service(true,false).analyze(ALARM,request(E1));
        assertEquals("MODEL_NEEDS_MORE_EVIDENCE",result.reasonCode());
        assertEquals(1,result.missingData().size());
    }

    @Test void validatesExistingPointBindingAndEventWindow() throws Exception {
        var original=saved(E1,ALARM,DEVICE,true,4);
        when(evidence.get(E1)).thenReturn(build(E1,ALARM,DEVICE,T.minusSeconds(300000),T.minusSeconds(299000),original.observations()));
        assertEquals("INVALID_OR_MIXED_EVIDENCE",service(true,false).analyze(ALARM,request(E1)).reasonCode());
        when(evidence.get(E1)).thenReturn(original);
        when(points.findByCode(POINT)).thenReturn(Optional.of(MeasurementPoint.create(POINT,DEVICE,COMPONENT,
                "point","temp","℃","PLC","private",1,null,null,true,T.plusSeconds(60))));
        assertEquals("INVALID_OR_MIXED_EVIDENCE",service(true,false).analyze(ALARM,request(E1)).reasonCode());
        verifyNoInteractions(models);
    }

    @Test void qualityIssueIsNotUsedToDiagnoseMechanicalFailure() throws Exception {
        when(alarms.findByAlarmNo(ALARM)).thenReturn(Optional.of(new Alarm(ALARM,DEVICE,"device","采集链路","提示",
                "info","source quality",AlarmStatus.NEW,null,"PUBLIC_SIM_DATA_QUALITY",T,null,null,null,List.of(),null)));
        assertEquals("DATA_QUALITY_EVENT",service(true,false).analyze(ALARM,request(E1)).reasonCode());
        verifyNoInteractions(evidence,models);
    }

    @Test void preventsAnonymousReadOnlyAndCrossProjectRunsBeforeTouchingEvidence() throws Exception {
        var endpoint = new CaseAiAnalysisController(service(true,false));
        var http = new MockHttpServletRequest();
        assertEquals(401,assertThrows(ResponseStatusException.class,() -> endpoint.analyze(ALARM,request(E1),http)).getStatusCode().value());
        http.setUserPrincipal(() -> "verified");
        http.setAttribute(IamAuditIdentityFilter.VERIFIED_READ_ONLY,true);
        assertEquals(403,assertThrows(ResponseStatusException.class,() -> endpoint.analyze(ALARM,request(E1),http)).getStatusCode().value());
        http.setAttribute(IamAuditIdentityFilter.VERIFIED_READ_ONLY,false);
        http.setUserPrincipal(new com.bproject.ehm.platform.security.EhmSsoSessions.Actor(
                "legacy","legacy","SUPER_ADMIN","session",false,Set.of("PROJECT_B"),Set.of("ehealth:alert:rca:edit"),false,null));
        assertEquals(403,assertThrows(ResponseStatusException.class,() -> endpoint.analyze(ALARM,request(E1),http)).getStatusCode().value());
        var t = new ScopeTriple("OTHER_PROJECT", "REGION_A", "EHMS");
        var scoped = ScopeSql.build(ScopeSql.Mode.SCOPED,List.of(t));
        var c = new UserContext(2,"fixture","fixture","fixture","fixture","L4_OPERATOR",false,"EHMS","OTHER_PROJECT",
                "REGION_A","EHMS",ScopeSql.Mode.SCOPED,List.of(t),List.of(t),Set.of(),Set.of("EHMS:rootcause"),
                Map.of("EHMS:rootcause",Set.of("EDIT")),Set.of(),"1",scoped.my_info(),scoped.my_project_zone_info(),
                scoped.my_info_template(),scoped.my_project_zone_info_template(),scoped.scope_params());
        try (var project = ProjectContext.bind("PROJECT_B"); var ignored = EhmCentralScope.bind(c)) {
            assertEquals(403,assertThrows(ResponseStatusException.class,() -> service(true,false).analyze(ALARM,request(E1))).getStatusCode().value());
        }
        verifyNoInteractions(evidence,models);
    }
}
