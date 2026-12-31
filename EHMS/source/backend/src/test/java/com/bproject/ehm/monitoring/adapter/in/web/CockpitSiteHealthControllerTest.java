package com.bproject.ehm.monitoring.adapter.in.web;

import com.bproject.ehm.monitoring.application.CockpitSiteHealthService;
import com.bproject.ehm.platform.security.ProjectContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class CockpitSiteHealthControllerTest {
    @TempDir Path temp;

    @Test void sendsGeometryButNoInternalCadMetadata() throws Exception {
        var stored=temp.resolve("layout.json");
        Files.writeString(stored,"""
                {"id":"scene","name":"货场","projectId":"PROJECT_B","bounds":[1,2,3,4],"views":[],
                 "cadPaths":{"rail":[]},"source":"内部图纸文件名.dwg","sourceSha256":"private",
                 "provenance":"内部工作记录"}
                """);
        var controller=new CockpitSiteHealthController(mock(CockpitSiteHealthService.class),new ObjectMapper(),
                stored.toString(),"PROJECT_B");
        var response=controller.layout();
        assertEquals(HttpStatus.OK,response.getStatusCode());
        assertEquals("private, no-store",response.getHeaders().getCacheControl());
        var payload=response.getBody();
        assertNotNull(payload);
        assertTrue(payload.has("cadPaths"));
        assertFalse(payload.has("source"));
        assertFalse(payload.has("sourceSha256"));
        assertFalse(payload.has("provenance"));
        try(var scope=ProjectContext.bind("PROJECT_C")) {
            assertEquals(HttpStatus.NO_CONTENT,controller.layout().getStatusCode());
        }
    }
}
