package com.mt.wms.common.web;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.mt.wms.auth.sso.WmsCentralScope;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RequestIdFilterTest {

    @Test
    void setsExecTimeHeaderBeforeOutputStreamCommits() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        RequestIdFilter filter = new RequestIdFilter(clock::get);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/stockin");
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain chain = (req, res) -> {
            clock.addAndGet(42_500_000L);
            res.setContentType("application/json");
            res.getOutputStream().write("{\"code\":\"OK\"}".getBytes(StandardCharsets.UTF_8));
            res.flushBuffer();
            assertTrue(res.isCommitted());
        };

        filter.doFilter(request, response, chain);

        assertEquals("42", response.getHeader(RequestIdFilter.EXEC_TIME_HEADER));
        assertNotNull(response.getHeader(RequestIdFilter.HEADER));
        assertEquals(42L, request.getAttribute(RequestIdFilter.EXEC_TIME_MS_ATTRIBUTE));
    }

    @Test
    void setsExecTimeHeaderForEmptyNoContentResponse() throws Exception {
        AtomicLong clock = new AtomicLong(5_000_000_000L);
        RequestIdFilter filter = new RequestIdFilter(clock::get);
        MockHttpServletRequest request = new MockHttpServletRequest("DELETE", "/api/v1/master-data/warehouses/1");
        request.addHeader(RequestIdFilter.HEADER, "req-fixed-123");
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain chain = (req, res) -> {
            clock.addAndGet(15_000_000L);
            ((jakarta.servlet.http.HttpServletResponse) res).setStatus(204);
        };

        filter.doFilter(request, response, chain);

        assertEquals("req-fixed-123", response.getHeader(RequestIdFilter.HEADER));
        assertEquals("15", response.getHeader(RequestIdFilter.EXEC_TIME_HEADER));
        assertEquals(15L, request.getAttribute(RequestIdFilter.EXEC_TIME_MS_ATTRIBUTE));
    }

    @Test
    void handlesResponseResetAndReappliesHeaders() throws Exception {
        AtomicLong clock = new AtomicLong(10_000_000_000L);
        RequestIdFilter filter = new RequestIdFilter(clock::get);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/stockin");
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain chain = (req, res) -> {
            clock.addAndGet(10_000_000L);
            res.reset();
            clock.addAndGet(17_000_000L);
            res.getWriter().write("{\"code\":\"COMMON_BAD_REQUEST\"}");
        };

        filter.doFilter(request, response, chain);

        assertNotNull(response.getHeader(RequestIdFilter.HEADER));
        assertEquals("27", response.getHeader(RequestIdFilter.EXEC_TIME_HEADER));
    }

    @Test
    void handlesGlobalAndScopedCentralContextsSafely() throws Exception {
        AtomicLong clock = new AtomicLong(20_000_000_000L);
        RequestIdFilter filter = new RequestIdFilter(clock::get);

        // L1_SUPER global context with null projectId / regionId
        MockHttpServletRequest globalReq = new MockHttpServletRequest("GET", "/api/v1/inventory");
        MockHttpServletResponse globalRes = new MockHttpServletResponse();
        var globalFilters = ScopeSql.build(ScopeSql.Mode.GLOBAL, List.of());
        UserContext globalCtx = new UserContext(
                2, "u1", "admin", "ADMIN", "Admin", "L1_SUPER", false, "WMS",
                null, null, "WMS", ScopeSql.Mode.GLOBAL,
                List.of(), List.of(), Set.of("ADMIN"), Set.of(), Map.of(), Set.of(), "v1",
                globalFilters.my_info(), globalFilters.my_project_zone_info(),
                globalFilters.my_info_template(), globalFilters.my_project_zone_info_template(),
                globalFilters.scope_params());

        filter.doFilter(globalReq, globalRes, (req, res) -> {
            WmsCentralScope.bind((jakarta.servlet.http.HttpServletRequest) req, globalCtx);
            clock.addAndGet(8_000_000L);
            res.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
        });
        assertEquals("8", globalRes.getHeader(RequestIdFilter.EXEC_TIME_HEADER));

        // Scoped PROJECT_C context
        MockHttpServletRequest scopedReq = new MockHttpServletRequest("GET", "/api/v1/stockin");
        MockHttpServletResponse scopedRes = new MockHttpServletResponse();
        var triple = new ScopeTriple("PROJECT_C", "SITE_C1", "WMS");
        var scopedFilters = ScopeSql.build(ScopeSql.Mode.SCOPED, List.of(triple));
        UserContext scopedCtx = new UserContext(
                2, "u2", "op", "OP", "Op", "L4_OPERATOR", false, "WMS",
                "PROJECT_C", "SITE_C1", "WMS", ScopeSql.Mode.SCOPED,
                List.of(triple), List.of(triple), Set.of("OP"), Set.of(), Map.of(), Set.of(), "v1",
                scopedFilters.my_info(), scopedFilters.my_project_zone_info(),
                scopedFilters.my_info_template(), scopedFilters.my_project_zone_info_template(),
                scopedFilters.scope_params());

        filter.doFilter(scopedReq, scopedRes, (req, res) -> {
            WmsCentralScope.bind((jakarta.servlet.http.HttpServletRequest) req, scopedCtx);
            clock.addAndGet(11_000_000L);
            res.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
        });
        assertEquals("11", scopedRes.getHeader(RequestIdFilter.EXEC_TIME_HEADER));
    }
}
