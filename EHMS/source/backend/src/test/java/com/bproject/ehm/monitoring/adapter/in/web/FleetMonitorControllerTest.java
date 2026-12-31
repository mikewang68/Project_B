package com.bproject.ehm.monitoring.adapter.in.web;

import com.bproject.ehm.platform.security.EhmCentralScope;
import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FleetMonitorControllerTest {
    @Test void aGlobalOrMultiRegionSessionCannotJoinByBareAssetCode() throws Exception {
        var ctx = mock(UserContext.class);
        when(ctx.scopeMode()).thenReturn(ScopeSql.Mode.GLOBAL);
        try (var ignored = EhmCentralScope.bind(ctx)) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    FleetMonitorController::requireSingleRegion).getStatusCode());
        }
        when(ctx.scopeMode()).thenReturn(ScopeSql.Mode.SCOPED);
        when(ctx.activeScope()).thenReturn(List.of(new com.bproject.iam.context.ScopeTriple("PROJECT_B","A","EHMS"),
                new com.bproject.iam.context.ScopeTriple("PROJECT_B","B","EHMS")));
        try (var ignored = EhmCentralScope.bind(ctx)) {
            assertThrows(ResponseStatusException.class, FleetMonitorController::requireSingleRegion);
        }
        when(ctx.activeScope()).thenReturn(List.of(new com.bproject.iam.context.ScopeTriple("PROJECT_B","A","EHMS")));
        try (var ignored = EhmCentralScope.bind(ctx)) {
            assertDoesNotThrow(FleetMonitorController::requireSingleRegion);
        }
    }
}
