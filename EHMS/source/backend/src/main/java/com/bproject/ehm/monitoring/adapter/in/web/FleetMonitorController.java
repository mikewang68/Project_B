package com.bproject.ehm.monitoring.adapter.in.web;

import com.bproject.ehm.monitoring.application.FleetMonitorService;
import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.ehm.shared.page.PageQuery;
import com.bproject.ehm.shared.page.PageResult;
import com.bproject.iam.context.ScopeSql;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/ehm/v1/realtime/fleet")
public class FleetMonitorController {
    private final FleetMonitorService monitor;

    public FleetMonitorController(FleetMonitorService monitor) { this.monitor = monitor; }

    @GetMapping
    public PageResult<FleetMonitorService.Card> list(@RequestParam(defaultValue = "0") int page,
                                                    @RequestParam(defaultValue = "200") int size) {
        requireSingleRegion();
        return monitor.list(new PageQuery(page, size));
    }

    @GetMapping("/{code}/alarms")
    public PageResult<FleetMonitorService.AlarmRow> alarms(@PathVariable String code,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        requireSingleRegion();
        return monitor.detail(code, new PageQuery(page, size));
    }

    static void requireSingleRegion() {
        var context = EhmCentralScope.current();
        // Existing storage APIs hydrate payloads without their region. Avoid ever joining on
        // a bare device code across two tuples: that code may legally be reused across regions.
        if (context != null && (context.scopeMode() != ScopeSql.Mode.SCOPED || context.activeScope().size() != 1)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "FLEET_SINGLE_REGION_REQUIRED");
        }
    }
}
