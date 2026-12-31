package com.bproject.ehm.monitoring.adapter.in.web;

import com.bproject.ehm.monitoring.application.CockpitSiteHealthService;
import com.bproject.ehm.platform.security.ProjectContext;
import com.bproject.ehm.shared.page.PageQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@RestController @Profile("server") @RequestMapping("/api/ehm/v1/dashboard/site-health")
public class CockpitSiteHealthController {
    private final CockpitSiteHealthService site;
    private final ObjectMapper mapper;
    private final String planFile;
    private final String defaultProject;
    public CockpitSiteHealthController(CockpitSiteHealthService site,ObjectMapper mapper,
                                       @Value("${ehm.cockpit.site-plan-file:${EHM_COCKPIT_SITE_PLAN_FILE:}}") String planFile,
                                       @Value("${ehm.project.default-id:UNASSIGNED}") String defaultProject){
        this.site=site;this.mapper=mapper;this.planFile=planFile;this.defaultProject=defaultProject;
    }
    @GetMapping
    public CockpitSiteHealthService.Result list(@RequestParam(defaultValue="0") int page,
                                               @RequestParam(defaultValue="200") int size){
        return site.list(new PageQuery(page,size));
    }

    @GetMapping("/layout")
    public ResponseEntity<JsonNode> layout(){
        if(planFile.isBlank())return ResponseEntity.noContent().build();
        try(var input=Files.newInputStream(Path.of(planFile))) {
            byte[] data=input.readNBytes(3_000_001);
            if(data.length>3_000_000)throw new IOException("Oversize");
            var layout=mapper.readTree(data);
            if(layout==null||!layout.isObject()||!layout.path("id").isTextual()||!layout.path("projectId").isTextual()
                    ||!layout.path("bounds").isArray()||layout.path("bounds").size()!=4||!layout.path("views").isArray())
                throw new IOException("Invalid layout");
            if(!ProjectContext.require(defaultProject).equals(layout.path("projectId").asText()))
                return ResponseEntity.noContent().build();
            var publicLayout=mapper.createObjectNode();
            for(String field:java.util.List.of("id","projectId","name","bounds","views","cadPaths","cadLabels",
                    "roads","green","zones","tracks","bayBoundsX","bayBoundsY","conveyor","anchors","labels")){
                if(layout.has(field))publicLayout.set(field,layout.get(field));
            }
            return ResponseEntity.ok().header("Cache-Control","private, no-store").body(publicLayout);
        }catch(IOException|IllegalArgumentException ex){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"站场底图配置暂不可用");
        }
    }
}
