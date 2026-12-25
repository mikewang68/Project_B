package com.mt.wms.dts;

import com.mt.wms.auth.AuthRepository;
import com.mt.wms.auth.WmsPrincipal;
import com.mt.wms.auth.sso.WmsSsoExchangeService;
import com.mt.wms.common.config.SecurityConfiguration;
import com.mt.wms.common.web.RequestIdFilter;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {DtsInventoryController.class})
@Import({SecurityConfiguration.class, DtsSecurityConfiguration.class, RequestIdFilter.class, DtsInventoryEndpointTest.Config.class})
class DtsInventoryEndpointTest {
    private static final String PATH = "/api/v1/integrations/dts/inventory-balances";
    private static final String TOKEN = "synthetic-dts-readonly-token-for-tests-0123456789";

    @Autowired MockMvc mvc;
    @MockitoBean DtsInventoryService service;
    @MockitoBean AuthRepository authRepository;
    @MockitoBean WmsSsoExchangeService sso;

    @TestConfiguration
    static class Config {
        @Bean
        DtsIntegrationSettings dtsSettings() {
            return new DtsIntegrationSettings(true, TOKEN, DtsIntegrationSettings.DEFAULT_ALLOWED_CIDRS, "");
        }
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpSession browserSession() {
        var principal = new WmsPrincipal(7L, 1L, "default", "默认公司", "admin", "管理员",
                List.of("ADMIN"), Set.of("inventory:read", "inventory:write"), false, false);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        when(authRepository.refreshPrincipal(any())).thenReturn(Optional.of(principal));
        return session;
    }

    @Test
    void bearerAndServiceTokenReadBalancesSuccessfullyWithExecTimeHeader() throws Exception {
        var item = DtsInventoryModels.fromRow(
                new DtsInventoryModels.BalanceRow("default", "SILO-01", "SILO", "ENABLED",
                        new BigDecimal("3000000"), "B-20261224", "CEM-425", "P·O 42.5 散装水泥", "t",
                        new BigDecimal("1850.250"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        Instant.parse("2026-12-24T01:00:00Z")),
                "PROJECT_B", "SHEN_TIE", Instant.parse("2026-12-24T01:00:00Z"));
        when(service.balances("PROJECT_B", "SHEN_TIE", List.of(), true)).thenReturn(List.of(item));

        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE")
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Exec-Time-Ms"))
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data[0].locationCode").value("SILO-01"))
                .andExpect(jsonPath("$.data[0].wmsLocationRef").value("WMSLOC:default:SILO-01"))
                .andExpect(jsonPath("$.data[0].availableTon").value(1850.25))
                .andExpect(jsonPath("$.data[0].unit").value("t"))
                .andExpect(jsonPath("$.data[0].batchNo").value("B-20261224"))
                .andExpect(jsonPath("$.data[0].capacityTon").value(3000))
                .andExpect(jsonPath("$.data[0].physicalLevelM").doesNotExist())
                .andExpect(jsonPath("$.data[0].physicalLevelSource").value("UNBOUND_NO_SENSOR"));

        mvc.perform(get(PATH).param("project_id", "PROJECT_B").param("region_id", "SHEN_TIE")
                        .header("X-SSO-Service-Token", TOKEN)
                        .with(req -> { req.setRemoteAddr("10.244.1.18"); return req; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].locationCode").value("SILO-01"));

        verifyNoInteractions(authRepository, sso);
    }

    @Test
    void nonGetRequestsAreRejectedWith405EvenWithValidToken() throws Exception {
        for (var builder : List.of(post(PATH), put(PATH), delete(PATH))) {
            mvc.perform(builder.header("Authorization", "Bearer " + TOKEN))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(header().string("Allow", "GET"))
                    .andExpect(jsonPath("$.code").value("DTS_READ_ONLY"));
        }
        verifyNoInteractions(service);
    }

    @Test
    void unauthenticatedAndBrowserSessionAreDenied() throws Exception {
        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("DTS_UNAUTHENTICATED"));
        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE")
                        .header("Authorization", "Bearer wrong-token"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE")
                        .session(browserSession()).with(csrf()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void publicRemoteAddrOrForwardedHeadersAreForbidden() throws Exception {
        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE")
                        .header("Authorization", "Bearer " + TOKEN)
                        .with(req -> { req.setRemoteAddr("8.8.8.8"); return req; }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("DTS_SOURCE_FORBIDDEN"));
        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE")
                        .header("Authorization", "Bearer " + TOKEN)
                        .header("X-Forwarded-For", "127.0.0.1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("DTS_SOURCE_FORBIDDEN"));
        verifyNoInteractions(service);
    }

    @Test
    void missingScopeOrInvalidLocationCodesReturn400AndSnakeCaseWorks() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("DTS_INVALID_QUERY"));
        mvc.perform(get(PATH).param("projectId", "PROJECT_B").param("regionId", "SHEN_TIE")
                        .param("locationCodes", "SILO-01,BAD CODE!")
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("DTS_INVALID_QUERY"));

        when(service.balances("PROJECT_B", "XIZANG_TIE", List.of("SILO-01", "SILO-02"), false)).thenReturn(List.of());
        mvc.perform(get(PATH)
                        .param("project_id", "PROJECT_B")
                        .param("region_id", "XIZANG_TIE")
                        .param("location_codes", "SILO-01, SILO-02")
                        .param("include_zero", "false")
                        .header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void unitConversionAndEmptySiloSemanticsStayAccurate() {
        Instant now = Instant.parse("2026-12-24T02:00:00Z");

        // Empty silo returns availableTon=0 and physicalLevelM=null
        var emptySilo = DtsInventoryModels.fromRow(
                new DtsInventoryModels.BalanceRow("default", "SILO-09", "SILO", "ENABLED",
                        new BigDecimal("3000000"), null, null, null, null,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null),
                "PROJECT_B", "SHEN_TIE", now);
        assertEquals(BigDecimal.ZERO, emptySilo.availableTon());
        assertNull(emptySilo.physicalLevelM());
        assertNull(emptySilo.batchNo());
        assertEquals("WMSLOC:default:SILO-09", emptySilo.wmsLocationRef());

        // kg converts to tons by dividing 1000
        assertEquals(new BigDecimal("24.12"), DtsInventoryModels.toTons(new BigDecimal("24120"), "kg", null));

        // Piece unit (bundles) uses actual serialWeightKg instead of treating bundle count as tons
        var steelWeighed = DtsInventoryModels.fromRow(
                new DtsInventoryModels.BalanceRow("default", "REBAR-BAY-01", "STEEL_STORAGE", "ENABLED",
                        new BigDecimal("1800000"), "B-STL-01", "R16", "螺纹钢 HRB400E Φ16", "捆",
                        new BigDecimal("8"), new BigDecimal("4"), BigDecimal.ZERO, new BigDecimal("24120"), now),
                "PROJECT_B", "SHEN_TIE", now);
        assertEquals(new BigDecimal("24.12"), steelWeighed.totalTon());
        assertEquals(new BigDecimal("16.08"), steelWeighed.availableTon());
        assertEquals(new BigDecimal("8.04"), steelWeighed.allocatedTon());
        assertEquals(new BigDecimal("8"), steelWeighed.rawAvailableQty());
        assertEquals("捆", steelWeighed.rawUnit());

        // Piece unit without serial weight returns 0 ton (never conflates 12 bundles with 12 tons)
        assertEquals(BigDecimal.ZERO, DtsInventoryModels.toTons(new BigDecimal("12"), "捆", BigDecimal.ZERO));
    }

    @Test
    void repositoryQueryAggregatesSteelSpansByWorkAreaWithoutDuplicatingBays() {
        String fullSql = DtsInventoryRepository.buildQuerySql(false, false, true);
        assertTrue(fullSql.contains("WITH slot_bal AS"));
        assertTrue(fullSql.contains("a.area_kind = 'STEEL_SPAN'"));
        assertTrue(fullSql.contains("a.code AS location_code"));
        assertTrue(fullSql.contains("SUM(COALESCE(l.max_weight_kg, 0))"));
        assertTrue(fullSql.contains("GROUP BY w.id, w.code, a.id, a.code, a.status, a.updated_at"));
        assertFalse(fullSql.contains("HAVING"));

        String filteredSql = DtsInventoryRepository.buildQuerySql(true, true, false);
        assertTrue(filteredSql.contains("w.code = :warehouseCode"));
        assertTrue(filteredSql.contains("a.code IN (:locationCodes)"));
        assertTrue(filteredSql.contains("NOT (COALESCE(a.area_kind, '') = 'STEEL_SPAN' AND l.code = a.code)"));
        assertTrue(filteredSql.contains("HAVING (COALESCE(SUM(sb.available_qty), 0)"));

        // Mixed steel span aggregated row maps cleanly to bay capacity and summed serial weight
        Instant now = Instant.parse("2026-12-25T06:00:00Z");
        var aggregatedBay = DtsInventoryModels.fromRow(
                new DtsInventoryModels.BalanceRow("default", "REBAR-BAY-01", "STEEL_STORAGE", "ENABLED",
                        new BigDecimal("400000"), null, "STEEL-MIX", "螺纹钢/盘条", "捆",
                        new BigDecimal("78"), new BigDecimal("1"), new BigDecimal("2"), new BigDecimal("165797"), now),
                "PROJECT_B", "SHEN_TIE", now);
        assertEquals("REBAR-BAY-01", aggregatedBay.locationCode());
        assertEquals(0, new BigDecimal("400").compareTo(aggregatedBay.capacityTon()));
        assertEquals(0, new BigDecimal("165.797").compareTo(aggregatedBay.totalTon()));
        assertNull(aggregatedBay.batchNo());
        assertNull(aggregatedBay.physicalLevelM());
    }
}
