package com.bdemo.sys.config;

import com.bdemo.sys.common.R;
import com.bdemo.sys.security.JwtAuthFilter;
import com.bdemo.sys.security.JwtService;
import com.bdemo.sys.security.LoginUserLoader;
import com.bdemo.sys.security.PermInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;

@Configuration
@EnableConfigurationProperties(AppProperties.class)
public class SecurityConfig implements WebMvcConfigurer {

    private final JwtService jwtService;
    private final LoginUserLoader loginUserLoader;
    private final PermInterceptor permInterceptor;
    private final AppProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.bdemo.sys.security.ContextActionInterceptor contextActions=new com.bdemo.sys.security.ContextActionInterceptor();

    public SecurityConfig(JwtService jwtService, LoginUserLoader loginUserLoader,
                          PermInterceptor permInterceptor, AppProperties properties) {
        this.jwtService = jwtService;
        this.loginUserLoader = loginUserLoader;
        this.permInterceptor = permInterceptor;
        this.properties = properties;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,com.bdemo.sys.security.SysSsoSessions nativeSessions) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                // JWT 无状态 API：显式关闭表单登录、HTTP Basic 与默认登出，避免 Spring Security 默认认证入口残留
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .cors(cors -> {
                })
                // Native exchange creates a fresh session; subsequent requests must share
                // its cookie even though the security context is rebuilt on every request.
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                        .sessionFixation(fixation -> fixation.none()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/error", "/actuator/health").permitAll()
                        .requestMatchers("/auth/sso/exchange","/auth/sso/revoke","/auth/sso/password-login","/configs/security-policy","/configs/effective","/configs/business-params","/internal/ai-runtime").permitAll()
                        // 任务日志端点在 Security 层放行，由 TaskEventLogController 内部严格区分机器令牌或登录会话权限并执行范围过滤
                        .requestMatchers("/logs/task-events", "/logs/task-events/**").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((request, response, ex) ->
                                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "未登录或登录已过期"))
                        .accessDeniedHandler((request, response, ex) ->
                                writeError(response, HttpServletResponse.SC_FORBIDDEN, "没有访问权限")))
                .addFilterBefore(new JwtAuthFilter(jwtService, loginUserLoader).withNativeSessions(nativeSessions),
                        UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(contextActions).addPathPatterns("/**");
        registry.addInterceptor(permInterceptor).addPathPatterns("/**");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = properties.getCors().getAllowedOrigins().toArray(new String[0]);
        registry.addMapping("/**")
                .allowedOrigins(origins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    private void writeError(HttpServletResponse response, int status, String message) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(R.fail(status, message)));
    }
}
