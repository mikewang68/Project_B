package com.bproject.safety.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("V2.2 性能时间戳与 TraceId 过滤器测试")
class TraceIdFilterTest {

    @Test
    @DisplayName("正常写入响应体前自动输出 X-Exec-Time-Ms、X-Server-Timestamp 与 X-Trace-Id")
    void stampsTimingHeadersBeforeBodyCommit() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/meta/effective-config");
        req.addHeader(TraceIdFilter.HEADER, "trace-v22-check-01");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        AtomicReference<Integer> insideDuration = new AtomicReference<>();

        FilterChain chain = (request, response) -> {
            insideDuration.set(TraceIdFilter.currentDurationMs());
            response.setContentType("application/json");
            response.getOutputStream().write("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
        };

        filter.doFilter(req, resp, chain);

        assertThat(insideDuration.get()).isNotNull().isGreaterThanOrEqualTo(0);
        assertThat(TraceIdFilter.currentDurationMs()).isNull();
        assertThat(resp.getHeader(TraceIdFilter.HEADER)).isEqualTo("trace-v22-check-01");
        String execMs = resp.getHeader(TraceIdFilter.HEADER_EXEC_TIME_MS);
        assertThat(execMs).matches("^\\d+\\.\\d{2}$");
        assertThat(Double.parseDouble(execMs)).isGreaterThanOrEqualTo(0.0);
        String ts = resp.getHeader(TraceIdFilter.HEADER_SERVER_TIMESTAMP);
        assertThat(ts).matches("^\\d{13,}$");
    }

    @Test
    @DisplayName("错误响应 sendError 与非法 X-Trace-Id 均正确回传时间戳并生成安全 UUID")
    void stampsTimingHeaderOnErrorAndSanitizesDirtyTraceId() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/fences");
        req.addHeader(TraceIdFilter.HEADER, "bad\r\ntrace/id");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        filter.doFilter(req, resp, (request, response) ->
                ((jakarta.servlet.http.HttpServletResponse) response).sendError(403, "forbidden"));

        assertThat(resp.getHeader(TraceIdFilter.HEADER)).matches("^[0-9a-f-]{36}$");
        assertThat(resp.getHeader(TraceIdFilter.HEADER_EXEC_TIME_MS)).matches("^\\d+\\.\\d{2}$");
        assertThat(resp.getHeader(TraceIdFilter.HEADER_SERVER_TIMESTAMP)).isNotBlank();
    }
}
