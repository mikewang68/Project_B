package com.bproject.ehm.health.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.alarm.domain.model.AlarmStatus;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.AssetRepository;
import com.bproject.ehm.asset.ports.ComponentRepository;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.assistant.ports.AssistantModelPort;
import com.bproject.ehm.health.adapter.in.web.DeviceAiAnalysisController;
import com.bproject.ehm.health.application.DeviceAiAnalysisService.*;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort;
import com.bproject.ehm.monitoring.ports.TelemetrySeriesPort.TelemetrySample;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.EhmSsoSessions;
import com.bproject.ehm.shared.error.ResourceNotFoundException;
import com.bproject.ehm.shared.error.ValidationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeviceAiAnalysisServiceTest {
    private static final Instant NOW=Instant.parse("2026-12-17T09:00:00Z");
    private static final Instant START=NOW.minus(Duration.ofDays(90));
    private static final String DEVICE="SAMPLE-TEMP-01", FIRST="POINT-CODE-T", SECOND="POINT-CODE-V";
    private final AssetRepository assets=mock(AssetRepository.class);
    private final ComponentRepository components=mock(ComponentRepository.class);
    private final MeasurementPointRepository points=mock(MeasurementPointRepository.class);
    private final TelemetrySeriesPort telemetry=mock(TelemetrySeriesPort.class);
    private final OpenGaussJsonStore store=mock(OpenGaussJsonStore.class);
    private final AssistantModelPort registry=mock(AssistantModelPort.class), model=mock(AssistantModelPort.class);
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();

    @BeforeEach void configure(){
        when(assets.findByCode(DEVICE)).thenReturn(Optional.of(Asset.create(DEVICE,"PrivateName","起重机","PrivateArea",null,"PrivateTeam",START)));
        when(points.findEnabledCodesByAssetCode(DEVICE)).thenReturn(List.of(FIRST,SECOND));
        when(points.findActiveByCodes(List.of(FIRST,SECOND))).thenReturn(List.of(point(FIRST,"℃",DEVICE),point(SECOND,"mm/s",DEVICE)));
        when(model.status()).thenReturn(new AssistantModelPort.ModelStatus(true,true,true,"DeepSeek","deepseek-chat","anonymized",""));
        when(registry.select("deepseek")).thenReturn(model);
    }

    private static MeasurementPoint point(String code,String unit,String device){
        return MeasurementPoint.create(code,device,"PRIVATE-COMPONENT","PrivatePoint","PrivateMetric",unit,
                "SYNTHETIC","private/secret/tag",30,null,null,true,START.minusSeconds(1));
    }
    private static List<TelemetrySample> samples(String code,String unit,String asset,boolean sim){
        return IntStream.range(0,5).mapToObj(i->new TelemetrySample(code,asset,"PRIVATE-METRIC",unit,
                2.5+i,"GOOD",NOW.minusSeconds(1200-60*i),NOW.minusSeconds(1100-60*i),
                "PRIVATE-EVENT",sim,"PRIVATE-REFERENCE")).toList();
    }
    private DeviceAiAnalysisService service(boolean enabled,boolean real){
        return new DeviceAiAnalysisService(assets,components,points,telemetry,store,registry,json,
                enabled,real,"SIM_EHM",Clock.fixed(NOW,ZoneOffset.UTC));
    }
    private static Request diagnosis(){
        return new Request(NOW.minusSeconds(3600),NOW,List.of(FIRST,SECOND),"LOADED");
    }
    private void useModel(String output){
        when(model.complete(anyList(),eq(List.of()),any(Duration.class)))
                .thenReturn(new AssistantModelPort.Completion(output,List.of(),Map.of(),0,0));
    }

    @Test void defaultHealthWindowQueriesPersistedDataAndDisabledProviderDoesNotSend(){
        when(telemetry.history(eq(FIRST),eq(START),eq(NOW),anyInt())).thenReturn(samples(FIRST,"℃",DEVICE,true));
        when(telemetry.history(eq(SECOND),eq(START),eq(NOW),anyInt())).thenReturn(samples(SECOND,"mm/s",DEVICE,true));
        var result=service(false,false).health(DEVICE,Access.local());
        assertEquals(Mode.HEALTH,result.mode());
        assertEquals(START,result.from());assertEquals(NOW,result.to());
        assertEquals("FEATURE_DISABLED",result.reasonCode());assertNull(result.report());
        assertEquals(2,result.citations().stream().filter(c->c.category().equals("TELEMETRY")).count());
        verify(store).recent("alarm","deviceCode",DEVICE,"occurredAt",START,NOW,201,Alarm.class);
        verify(store).recent("work-order","deviceCode",DEVICE,"updatedAt",START,NOW,201,
                com.bproject.ehm.maintenance.domain.model.WorkOrder.class);
        verifyNoInteractions(registry,model);
    }

    @Test void diagnosisUsesBothSelectedParametersAndSendsOnlySummaryAliases(){
        var from=diagnosis().from();
        when(telemetry.history(eq(FIRST),eq(from),eq(NOW),anyInt())).thenReturn(samples(FIRST,"℃",DEVICE,true));
        when(telemetry.history(eq(SECOND),eq(from),eq(NOW),anyInt())).thenReturn(samples(SECOND,"mm/s",DEVICE,true));
        var capture=new ArrayList<String>();
        when(model.complete(anyList(),eq(List.of()),any(Duration.class))).thenAnswer(invocation->{
            List<Map<String,Object>> messages=invocation.getArgument(0);
            capture.add(messages.get(1).get("content").toString());
            return new AssistantModelPort.Completion("""
              {"summary":"温度和振动升高，需复核工况","risk":"WATCH","findings":[{"title":"候选异常",
               "reasoning":"所选数据只能反映当前趋势","support":["E1","E2"],"contradict":[]}],
               "checks":["BASELINE"],"missing":["CONDITION"]}
              """,List.of(),Map.of(),1,1);
        });
        var result=service(true,false).diagnosis(DEVICE,diagnosis(),Access.local());
        assertEquals("MODEL_RESULT",result.status());
        assertTrue(result.reviewRequired());assertEquals("WATCH",result.report().risk());
        assertEquals(List.of("E1","E2"),result.report().findings().get(0).supportingEvidenceIds());
        assertEquals(List.of(FIRST,SECOND),result.citations().stream().map(Citation::pointCode).toList());
        assertTrue(result.citations().stream().allMatch(c->Boolean.TRUE.equals(c.simulated())));
        assertEquals(1,capture.size());
        assertTrue(capture.get(0).contains("\"TEMPERATURE\"")&&capture.get(0).contains("\"VIBRATION\""));
        for(String hidden:List.of(FIRST,SECOND,DEVICE,"PRIVATE","private/secret","Private","2026-12"))
            assertFalse(capture.get(0).contains(hidden),hidden);
        verifyNoInteractions(store);
    }

    @Test void confirmedEventsContributeToHealthWithoutFreeTextAndWithoutPretendingMeasuredRisk(){
        var alarm=new Alarm("SAMPLE-ALARM-ID",DEVICE,"PrivateName","PrivateComponent","L3","severe","PrivateNote",AlarmStatus.NEW,
                "", "模拟",NOW.minusSeconds(5),null,null,"PrivateOwner",List.of(),null);
        when(store.recent("alarm","deviceCode",DEVICE,"occurredAt",START,NOW,201,Alarm.class)).thenReturn(List.of(alarm));
        useModel("""
           {"summary":"记录到告警","risk":"LOW","findings":[{"title":"待核告警","reasoning":"缺参数事实",
           "support":["E1"],"contradict":[]}],"checks":["QUALITY"],"missing":[]}
           """);
        var result=service(true,false).health(DEVICE,Access.local());
        assertEquals("MODEL_RESULT",result.status());
        assertEquals("UNKNOWN",result.report().risk());
        assertEquals("ALARMS",result.citations().get(0).category());
        verify(model).complete(argThat(messages->!messages.toString().contains("Private")&&!messages.toString().contains("SAMPLE-ALARM-ID")),
                eq(List.of()),any(Duration.class));
    }

    @Test void badTimeWrongAssetAndDisabledEvidenceCategoryDoNotCrossScope(){
        when(points.findActiveByCodes(List.of(FIRST,SECOND)))
                .thenReturn(List.of(point(FIRST,"℃",DEVICE),point(SECOND,"mm/s","OTHER-ASSET")));
        var svc=service(true,false);
        assertThrows(ValidationException.class,()->svc.diagnosis(DEVICE,diagnosis(),Access.local()));
        assertThrows(ValidationException.class,()->svc.diagnosis(DEVICE,
                new Request(START.minusSeconds(1),NOW,List.of(FIRST),"UNKNOWN"),Access.local()));
        assertThrows(ResourceNotFoundException.class,()->svc.health("OTHER-ASSET",Access.local()));
        var low=new Access(true,false,false,false,false,false,false,false);
        var result=svc.health(DEVICE,low);
        assertEquals("NO_EVIDENCE",result.reasonCode());
        assertTrue(result.coverage().stream().anyMatch(c->c.category().equals("WORK_ORDERS")&&c.status().equals("NOT_AUTHORIZED")));
        verifyNoInteractions(registry,model,telemetry);
        verify(store,never()).recent(anyString(),anyString(),anyString(),anyString(),any(),any(),anyInt(),any());
    }

    @Test void cappedHealthSelectionIsDisclosedAndDoesNotCallModelWithoutData(){
        var many=IntStream.range(0,29).mapToObj(i->"PT-"+String.format("%02d",i)).toList();
        when(points.findEnabledCodesByAssetCode(DEVICE)).thenReturn(many);
        when(points.findActiveByCodes(many.subList(0,24))).thenReturn(many.subList(0,24).stream().map(c->point(c,"℃",DEVICE)).toList());
        var coverage=service(true,false).health(DEVICE,Access.local()).coverage();
        var selected=coverage.stream().filter(c->c.category().equals("TELEMETRY_POINTS")).findFirst().orElseThrow();
        assertTrue(selected.label().contains("24 / 29"));
        assertTrue(selected.possiblyTruncated());
        verify(telemetry,times(24)).history(anyString(),eq(START),eq(NOW),eq(601));
        verifyNoInteractions(registry,model);
    }

    @Test void hallucinatedCitationsAndUnsupportedModelReadinessFallBack(){
        var from=diagnosis().from();
        when(telemetry.history(eq(FIRST),eq(from),eq(NOW),anyInt())).thenReturn(samples(FIRST,"℃",DEVICE,true));
        useModel("""
           {"summary":"未获证据的断言","risk":"HIGH","findings":[{"title":"注入",
           "reasoning":"不合法","support":["E99"],"contradict":[]}],"checks":["QUALITY"],"missing":[]}
           """);
        var svc=service(true,false);
        var invalid=svc.diagnosis(DEVICE,diagnosis(),Access.local());
        assertEquals("MODEL_INVALID_OUTPUT",invalid.reasonCode());assertNull(invalid.report());
        when(model.status()).thenReturn(new AssistantModelPort.ModelStatus(true,true,true,"DeepSeek","deepseek-chat","disabled",""));
        assertEquals("MODEL_NOT_CONFIGURED",svc.diagnosis(DEVICE,diagnosis(),Access.local()).reasonCode());
        verify(model,times(1)).complete(anyList(),anyList(),any(Duration.class));
    }

    @Test void capturedSourceMismatchOrInsufficientSamplesNeverUsesModel(){
        var from=diagnosis().from();
        when(telemetry.history(eq(FIRST),eq(from),eq(NOW),anyInt())).thenReturn(samples(FIRST,"℃","OTHER-ASSET",true));
        when(telemetry.history(eq(SECOND),eq(from),eq(NOW),anyInt())).thenReturn(samples(SECOND,"mm/s",DEVICE,true).subList(0,2));
        var result=service(true,false).diagnosis(DEVICE,diagnosis(),Access.local());
        assertEquals("NO_EVIDENCE",result.reasonCode());assertTrue(result.citations().isEmpty());
        verifyNoInteractions(registry,model);
    }

    @Test void rejectsLegacyIamEvenWhenTheUserHasAHighRole(){
        var controller=new DeviceAiAnalysisController(service(true,false));
        var req=new MockHttpServletRequest();
        req.setUserPrincipal(new EhmSsoSessions.Actor("legacy","legacy","SUPER_ADMIN","session",false,
                Set.of("SIM_EHM"),Set.of("ehealth:health:score:execute"),false,null));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.health(DEVICE,req)).getStatusCode().value());
        verifyNoInteractions(assets,points,store,registry);
    }
}
