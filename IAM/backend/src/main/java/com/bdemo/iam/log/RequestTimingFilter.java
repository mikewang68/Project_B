package com.bdemo.iam.log;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 代码级高精度时间戳性能埋点过滤器（WP4：支撑性能测试代码时间戳量化要求）。
 *
 * <p>基于 {@link System#nanoTime()} 在请求入口记录起始纳秒时间戳：
 * 1) 响应提交前自动写入 {@code X-Exec-Time-Ms}（毫秒，保留 2 位小数）与 {@code X-Server-Timestamp}；
 * 2) 通过 {@link #currentDurationMs()} 供 {@link OperationLogger} 将真实耗时持久化到 {@code duration_ms}。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestTimingFilter extends OncePerRequestFilter {

  private static final ThreadLocal<Long> START_NANOS = new ThreadLocal<>();

  public static Integer currentDurationMs() {
    Long start = START_NANOS.get();
    if (start == null) return null;
    long elapsedNs = Math.max(0L, System.nanoTime() - start);
    return (int) Math.min(Integer.MAX_VALUE, elapsedNs / 1_000_000L);
  }

  public static double currentDurationMsPrecise() {
    Long start = START_NANOS.get();
    if (start == null) return 0.0;
    long elapsedNs = Math.max(0L, System.nanoTime() - start);
    return elapsedNs / 1_000_000.0;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    long start = System.nanoTime();
    START_NANOS.set(start);
    TimingResponseWrapper wrapped = new TimingResponseWrapper(response, start);
    try {
      filterChain.doFilter(request, wrapped);
    } finally {
      wrapped.stampTimingHeader();
      START_NANOS.remove();
    }
  }

  private static final class TimingResponseWrapper extends HttpServletResponseWrapper {
    private final long startNanos;
    private boolean stamped = false;

    TimingResponseWrapper(HttpServletResponse response, long startNanos) {
      super(response);
      this.startNanos = startNanos;
    }

    void stampTimingHeader() {
      if (stamped || isCommitted()) return;
      stamped = true;
      double ms = Math.max(0L, System.nanoTime() - startNanos) / 1_000_000.0;
      setHeader("X-Exec-Time-Ms", String.format(Locale.ROOT, "%.2f", ms));
      setHeader("X-Server-Timestamp", String.valueOf(System.currentTimeMillis()));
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
  }
}
