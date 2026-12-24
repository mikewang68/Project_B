package com.mt.wms.dts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/** Dedicated stateless read-only security chain for DTS integration endpoints. */
@Configuration(proxyBeanMethods = false)
public class DtsSecurityConfiguration {
    public static final String AUTHORITY_READ = "dts:inventory:read";

    @Bean
    @Order(3)
    SecurityFilterChain dtsReadOnlyChain(HttpSecurity http, DtsIntegrationSettings settings, ObjectMapper mapper) throws Exception {
        http.securityMatcher("/api/v1/integrations/dts", "/api/v1/integrations/dts/**")
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .securityContext(s -> s.requireExplicitSave(true))
                .csrf(c -> c.disable())
                .requestCache(c -> c.disable())
                .httpBasic(c -> c.disable())
                .formLogin(c -> c.disable())
                .logout(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().hasAuthority(AUTHORITY_READ));

        http.addFilterBefore(new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                SecurityContextHolder.clearContext();
                res.setHeader("Cache-Control", "no-store");
                if (!settings.enabled()) {
                    reject(req, res, mapper, 503, "DTS_DISABLED", "DTS 只读联动尚未启用");
                    return;
                }
                if (!"GET".equalsIgnoreCase(req.getMethod())) {
                    res.setHeader("Allow", "GET");
                    reject(req, res, mapper, 405, "DTS_READ_ONLY", "DTS 集成接口仅允许只读 GET 访问");
                    return;
                }
                if (hasForwardedHeader(req) || !settings.isAllowedSource(req.getRemoteAddr())) {
                    reject(req, res, mapper, 403, "DTS_SOURCE_FORBIDDEN", "来源不在 DTS 服务授权网络范围内");
                    return;
                }
                if (!settings.accepts(req)) {
                    res.setHeader("WWW-Authenticate", "Bearer");
                    reject(req, res, mapper, 401, "DTS_UNAUTHENTICATED", "DTS 服务身份验证失败");
                    return;
                }
                var context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                        "DTS", null, List.of(new SimpleGrantedAuthority(AUTHORITY_READ))));
                SecurityContextHolder.setContext(context);
                try {
                    chain.doFilter(req, res);
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }
        }, AuthorizationFilter.class);

        return http.build();
    }

    private static boolean hasForwardedHeader(HttpServletRequest request) {
        var headers = request.getHeaderNames();
        while (headers.hasMoreElements()) {
            String name = headers.nextElement().toLowerCase(Locale.ROOT);
            if (name.equals("forwarded") || name.startsWith("x-forwarded-") || name.equals("x-real-ip")) {
                return true;
            }
        }
        return false;
    }

    private static void reject(HttpServletRequest req, HttpServletResponse res, ObjectMapper mapper,
                               int status, String code, String message) throws IOException {
        Object rid = req.getAttribute(RequestIdFilter.ATTRIBUTE);
        String requestId = rid == null ? UUID.randomUUID().toString() : rid.toString();
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(res.getOutputStream(), ApiResponse.error(code, message, requestId));
    }
}
