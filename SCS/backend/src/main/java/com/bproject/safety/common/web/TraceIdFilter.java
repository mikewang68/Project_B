package com.bproject.safety.common.web;

import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * TraceId 与代码级高精度性能时间戳过滤器（对齐 IAM/SYS V2.2 性能埋点规范）：
 * <ol>
 *   <li>客户端传入 X-Trace-Id 时沿用（限制长度，防止脏值），否则生成 UUID；</li>
 *   <li>写入 SLF4J MDC（logback pattern 通过 %X{traceId} 输出）；</li>
 *   <li>响应提交前自动写入 {@code X-Trace-Id}、{@code X-Exec-Time-Ms}（两位小数毫秒）与 {@code X-Server-Timestamp}；</li>
 *   <li>输出一行访问日志：method/path/status/durationMs/execTimeMs/startMs/endMs，并在超过慢请求阈值时记 WARN。</li>
 * </ol>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Trace-Id";
    public static final String HEADER_EXEC_TIME_MS = "X-Exec-Time-Ms";
    public static final String HEADER_SERVER_TIMESTAMP = "X-Server-Timestamp";
    public static final String MDC_KEY = "traceId";
    private static final Logger accessLog = LoggerFactory.getLogger("ACCESS");
    private static final int MAX_TRACE_ID_LENGTH = 64;
    private static final ThreadLocal<Long> START_NANOS = new ThreadLocal<>();

    private SysEffectiveConfigClient sysEffectiveConfigClient;

    public TraceIdFilter() {
    }

    @Autowired(required = false)
    public void setSysEffectiveConfigClient(SysEffectiveConfigClient sysEffectiveConfigClient) {
        this.sysEffectiveConfigClient = sysEffectiveConfigClient;
    }

    public static Integer currentDurationMs() {
        Long start = START_NANOS.get();
        if (start == null) {
            return null;
        }
        long elapsedNs = Math.max(0L, System.nanoTime() - start);
        return (int) Math.min(Integer.MAX_VALUE, elapsedNs / 1_000_000L);
    }

    public static double currentDurationMsPrecise() {
        Long start = START_NANOS.get();
        if (start == null) {
            return 0.0;
        }
        long elapsedNs = Math.max(0L, System.nanoTime() - start);
        return elapsedNs / 1_000_000.0;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String incoming = request.getHeader(HEADER);
        String traceId = isValid(incoming) ? incoming : UUID.randomUUID().toString();
        MDC.put(MDC_KEY, traceId);
        response.setHeader(HEADER, traceId);
        long startMs = System.currentTimeMillis();
        long startNanos = System.nanoTime();
        START_NANOS.set(startNanos);
        TimingResponseWrapper wrapped = new TimingResponseWrapper(response, startNanos);
        try {
            chain.doFilter(request, wrapped);
        } finally {
            wrapped.stampTimingHeader();
            long endMs = System.currentTimeMillis();
            double execTimeMs = Math.max(0L, System.nanoTime() - startNanos) / 1_000_000.0;
            long durationMs = Math.max(0L, endMs - startMs);
            String formattedExecMs = String.format(Locale.ROOT, "%.2f", execTimeMs);
            accessLog.info("method={} path={} status={} durationMs={} execTimeMs={} startMs={} endMs={}",
                    request.getMethod(), request.getRequestURI(), wrapped.getStatus(),
                    durationMs, formattedExecMs, startMs, endMs);

            long slowThresholdMs = resolveSlowThresholdMs();
            if (execTimeMs >= slowThresholdMs) {
                accessLog.warn("slow_request=true method={} path={} status={} execTimeMs={} thresholdMs={}",
                        request.getMethod(), request.getRequestURI(), wrapped.getStatus(),
                        formattedExecMs, slowThresholdMs);
            }
            START_NANOS.remove();
            MDC.remove(MDC_KEY);
        }
    }

    private long resolveSlowThresholdMs() {
        if (sysEffectiveConfigClient == null) {
            return 3000L;
        }
        var ctx = ScsCentralScope.current();
        String p = ctx == null ? null : ctx.projectId();
        String r = ctx == null ? null : ctx.regionId();
        return sysEffectiveConfigClient.cachedSlowRequestThresholdMs(p, r);
    }

    private boolean isValid(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_TRACE_ID_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!safe) {
                return false;
            }
        }
        return true;
    }

    private static final class TimingResponseWrapper extends HttpServletResponseWrapper {
        private final long startNanos;
        private boolean stamped = false;

        TimingResponseWrapper(HttpServletResponse response, long startNanos) {
            super(response);
            this.startNanos = startNanos;
        }

        void stampTimingHeader() {
            if (stamped || isCommitted()) {
                return;
            }
            stamped = true;
            double ms = Math.max(0L, System.nanoTime() - startNanos) / 1_000_000.0;
            setHeader(HEADER_EXEC_TIME_MS, String.format(Locale.ROOT, "%.2f", ms));
            setHeader(HEADER_SERVER_TIMESTAMP, String.valueOf(System.currentTimeMillis()));
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            stampTimingHeader();
            return super.getOutputStream();
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            stampTimingHeader();
            return super.getWriter();
        }

        @Override
        public void flushBuffer() throws IOException {
            stampTimingHeader();
            super.flushBuffer();
        }

        @Override
        public void sendError(int sc) throws IOException {
            stampTimingHeader();
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            stampTimingHeader();
            super.sendError(sc, msg);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            stampTimingHeader();
            super.sendRedirect(location);
        }
    }
}
