package com.bproject.ehm.monitoring.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.alarm.domain.model.AlarmStatus;
import com.bproject.ehm.asset.domain.model.Asset;
import com.bproject.ehm.health.domain.model.HealthAssessment;
import com.bproject.ehm.platform.persistence.opengauss.OpenGaussJsonStore;
import com.bproject.ehm.platform.security.EhmFeatureRoutes;
import com.bproject.ehm.shared.page.PageQuery;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CockpitSiteHealthServiceTest {
    @TempDir Path tmp;
    private final Instant now=Instant.now();
    private final Asset asset=Asset.create("EQ-01","翻箱机","翻箱机","粉料",null,"设备组",now);

    HealthAssessment health(int score,String source,Instant validUntil){
        return HealthAssessment.completed("H-01",asset.code(),asset.name(),score,98,source,
                "v1","v1",98,List.of(),null,List.of(),now.minusSeconds(60),now,validUntil);
    }

    @Test void freshAssessmentAndAlarmSetSeparateTones(){
        var good=health(96,"规则",now.plusSeconds(60));
        assertEquals("GOOD",CockpitSiteHealthService.card("A",asset,good,0,0,null,now).band());
        assertEquals("WATCH",CockpitSiteHealthService.card("A",asset,good,1,0,null,now).band());
        assertEquals("RISK",CockpitSiteHealthService.card("A",asset,good,1,1,null,now).band());
        assertEquals("UNKNOWN",CockpitSiteHealthService.card("A",asset,health(96,"规则",now.minusSeconds(1)),0,0,null,now).band());
        assertNull(CockpitSiteHealthService.card("A",asset,health(96,"回放",now.plusSeconds(60)),0,0,null,now).score());
    }

    @Test void sameCodeInTwoRegionsCannotShareAlarmOrPlacement() throws Exception {
        var file=tmp.resolve("bindings.json");
        Files.writeString(file,"""
            [{"projectId":"PROJECT_B","regionId":"A","assetCode":"EQ-01","sceneId":"dts-site-layout-v3",
              "cadX":3600.67,"cadY":1673.433975,"evidence":"已核定位置"}]
            """);
        var store=mock(OpenGaussJsonStore.class);
        when(store.findAllWithRegion("asset",Asset.class)).thenReturn(List.of(
                new OpenGaussJsonStore.Regional<>("A",asset),new OpenGaussJsonStore.Regional<>("B",asset)));
        var alarm=new Alarm("AL-01",asset.code(),asset.name(),"电机","严重","critical","示例",
                AlarmStatus.NEW,null,"规则",now,null,null,null,List.of(),1L);
        when(store.findAllWithRegion("alarm",Alarm.class)).thenReturn(List.of(new OpenGaussJsonStore.Regional<>("B",alarm)));
        when(store.findAllWithRegion("health-assessment",HealthAssessment.class)).thenReturn(
                List.of(new OpenGaussJsonStore.Regional<>("A",health(96,"规则",now.plusSeconds(90)))));
        var service=new CockpitSiteHealthService(store,new ObjectMapper(),"PROJECT_B",file.toString());
        var data=service.list(new PageQuery(0,20));
        assertEquals("CONFIGURED",data.placementStatus());
        assertEquals("GOOD",data.devices().content().get(0).band());
        assertNotNull(data.devices().content().get(0).position());
        assertEquals("RISK",data.devices().content().get(1).band());
        assertNull(data.devices().content().get(1).position());
        Files.writeString(file,"[{\"regionId\":\"A\"}]");
        var invalid=service.list(new PageQuery(0,20));
        assertEquals("INVALID",invalid.placementStatus());
        assertTrue(invalid.devices().content().stream().allMatch(row->row.position()==null));
    }

    @Test void mapUsesAnExistingReadPermissionOnly(){
        var rule=EhmFeatureRoutes.resolve("GET","/api/ehm/v1/dashboard/site-health");
        assertEquals(List.of("cockpit"),rule.menus());
        assertEquals("ehealth:wb:cockpit:view",rule.nativePermission());
        assertNull(EhmFeatureRoutes.resolve("POST","/api/ehm/v1/dashboard/site-health"));
    }
}
