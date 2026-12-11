package com.archiver.console.config;

import com.archiver.console.ArchiveProperties;
import com.archiver.console.service.ThreadLocalOperator;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 控制台安全配置。
 *
 * <p>控制台具备触发生产数据 {@code DELETE} 的能力，<b>必须鉴权</b>。
 * 默认使用内存账号 + Basic Auth，角色分 VIEWER / OPERATOR / ADMIN。
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final ArchiveProperties props;

    public SecurityConfig(ArchiveProperties props) {
        this.props = props;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService(PasswordEncoder encoder) {
        String adminPassword = props.getSecurity().getAdminPassword();
        // 公开仓库中的默认值对所有人可见；带 DELETE 能力的控制台绝不允许用弱口令启动。
        if (adminPassword == null || adminPassword.isBlank() || "admin123".equals(adminPassword)) {
            throw new IllegalStateException(
                    "管理员口令仍是默认值，请通过 ARCHIVE_ADMIN_PASSWORD 或 "
                            + "archiving.security.admin-password 设置强口令后再启动");
        }
        UserDetails admin = User.builder()
                .username(props.getSecurity().getAdminUser())
                .password(encoder.encode(adminPassword))
                .roles("ADMIN", "OPERATOR", "VIEWER")
                .build();
        UserDetails viewer = User.builder()
                .username(props.getSecurity().getViewerUser())
                .password(encoder.encode(props.getSecurity().getViewerPassword()))
                .roles("VIEWER")
                .build();
        return new InMemoryUserDetailsManager(admin, viewer);
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, UserDetailsService uds) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .authorizeHttpRequests(reg -> reg
                        // 控制台外壳为纯静态资源，不含任何业务数据，放行后由前端登录框收集凭据
                        .requestMatchers("/", "/index.html", "/app.css", "/app.js",
                                "/favicon.ico").permitAll()
                        .requestMatchers("/actuator/health").permitAll()
                        // 登录前必须能取到验证码：这两个接口不要求任何角色
                        .requestMatchers("/api/auth/captcha", "/api/auth/captcha/**").permitAll()
                        // 审计日志与数据源信息对只读账号也敏感，必须放在通用 GET 规则之前
                        .requestMatchers(org.springframework.http.HttpMethod.GET,
                                "/api/audits", "/api/audits/**",
                                "/api/datasources", "/api/datasources/**").hasRole("OPERATOR")
                        // VIEWER 只能读取运行态信息，不能触发任何写操作
                        .requestMatchers(org.springframework.http.HttpMethod.GET,
                                "/api/overview", "/api/tasks", "/api/tasks/**",
                                "/api/logs", "/api/logs/**").hasRole("VIEWER")
                        .requestMatchers("/api/**").hasRole("OPERATOR")
                        .anyRequest().hasRole("ADMIN"))
                .httpBasic(basic -> basic.realmName("archive-console"))
                .userDetailsService(uds);

        // 必须在 Basic 认证之后读取 Principal；放在认证之前会永远拿到 anonymous，
        // 导致确认令牌不绑定操作人、审计日志也无法追溯真实操作人。
        http.addFilterAfter(new OperatorContextFilter(), BasicAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        // 控制台与 API 同源部署，默认不开放任何跨源访问。
        // 独立前端需显式配置 archiving.security.allowed-origins，禁止 "*"+凭据组合。
        config.setAllowedOriginPatterns(props.getSecurity().getAllowedOrigins());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }

    /** 把当前登录用户写入 ThreadLocal，供审计使用。 */
    static class OperatorContextFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                        FilterChain chain) throws ServletException, IOException {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())) {
                ThreadLocalOperator.set(auth.getName());
            } else {
                ThreadLocalOperator.set("anonymous");
            }
            try {
                chain.doFilter(request, response);
            } finally {
                ThreadLocalOperator.clear();
            }
        }
    }
}
