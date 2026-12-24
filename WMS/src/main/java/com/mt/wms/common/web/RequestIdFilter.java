package com.mt.wms.common.web;

import com.mt.wms.auth.sso.WmsCentralScope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.UUID;
import java.util.function.LongSupplier;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = "requestId";
    public static final String EXEC_TIME_HEADER = "X-Exec-Time-Ms";
    public static final String EXEC_TIME_MS_ATTRIBUTE = "execTimeMs";

    private static final Logger log = LoggerFactory.getLogger(RequestIdFilter.class);
    private final LongSupplier nanoClock;

    public RequestIdFilter() {
        this(System::nanoTime);
    }

    RequestIdFilter(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader(HEADER);
        String requestId = supplied == null || supplied.isBlank() ? UUID.randomUUID().toString() : supplied;
        long startNanos = nanoClock.getAsLong();
        request.setAttribute(ATTRIBUTE, requestId);
        response.setHeader(HEADER, requestId);

        TimingResponseWrapper wrapped = new TimingResponseWrapper(request, response, requestId, startNanos, nanoClock);
        try (MDC.MDCCloseable ignored = MDC.putCloseable("request_id", requestId)) {
            try {
                chain.doFilter(request, wrapped);
            } finally {
                long headerElapsedMs = wrapped.recordElapsedHeader();
                long totalElapsedMs = Math.max(headerElapsedMs, elapsedMillis(startNanos, nanoClock.getAsLong()));
                request.setAttribute(EXEC_TIME_MS_ATTRIBUTE, totalElapsedMs);
                logApiTiming(request, wrapped.getStatus(), totalElapsedMs);
            }
        }
    }

    private static void logApiTiming(HttpServletRequest request, int status, long elapsedMs) {
        String path = request.getRequestURI();
        if (path == null || !(path.startsWith("/api/") || path.startsWith("/open/"))) {
            return;
        }
        var central = WmsCentralScope.current(request);
        String projectId = central == null || central.projectId() == null ? "" : central.projectId();
        String regionId = central == null || central.regionId() == null ? "" : central.regionId();
        try (MDC.MDCCloseable ignoredElapsed = MDC.putCloseable("exec_time_ms", Long.toString(elapsedMs));
             MDC.MDCCloseable ignoredProject = projectId.isEmpty() ? null : MDC.putCloseable("project_id", projectId);
             MDC.MDCCloseable ignoredRegion = regionId.isEmpty() ? null : MDC.putCloseable("region_id", regionId)) {
            log.info("HTTP {} {} -> {} ({} ms)", request.getMethod(), path, status, elapsedMs);
        }
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return Math.max(0L, (endNanos - startNanos) / 1_000_000L);
    }

    private static final class TimingResponseWrapper extends HttpServletResponseWrapper {
        private final HttpServletRequest request;
        private final String requestId;
        private final long startNanos;
        private final LongSupplier nanoClock;
        private long recordedMs = -1L;

        TimingResponseWrapper(HttpServletRequest request, HttpServletResponse response,
                              String requestId, long startNanos, LongSupplier nanoClock) {
            super(response);
            this.request = request;
            this.requestId = requestId;
            this.startNanos = startNanos;
            this.nanoClock = nanoClock;
        }

        long recordElapsedHeader() {
            if (recordedMs < 0L) {
                recordedMs = elapsedMillis(startNanos, nanoClock.getAsLong());
                request.setAttribute(EXEC_TIME_MS_ATTRIBUTE, recordedMs);
                if (!isCommitted()) {
                    super.setHeader(EXEC_TIME_HEADER, Long.toString(recordedMs));
                }
            }
            return recordedMs;
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            recordElapsedHeader();
            return super.getOutputStream();
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            recordElapsedHeader();
            return super.getWriter();
        }

        @Override
        public void flushBuffer() throws IOException {
            recordElapsedHeader();
            super.flushBuffer();
        }

        @Override
        public void sendError(int sc) throws IOException {
            recordElapsedHeader();
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            recordElapsedHeader();
            super.sendError(sc, msg);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            recordElapsedHeader();
            super.sendRedirect(location);
        }

        @Override
        public void reset() {
            super.reset();
            recordedMs = -1L;
            super.setHeader(HEADER, requestId);
        }
    }
}


