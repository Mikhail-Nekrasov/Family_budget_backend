package fi.haagahelia.accounting.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import tools.jackson.databind.json.JsonMapper;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import fi.haagahelia.accounting.api.AppStoreNotificationController;
import fi.haagahelia.accounting.api.dto.ApiError;
import fi.haagahelia.accounting.api.dto.AuthResponse;
import fi.haagahelia.accounting.service.UserDetailsServiceImpl;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private final UserDetailsServiceImpl userDetailsService;
    private final JsonMapper objectMapper;

    public SecurityConfig(UserDetailsServiceImpl userDetailsService,
                          JsonMapper objectMapper) {
        this.userDetailsService = userDetailsService;
        this.objectMapper = objectMapper;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        String current = "pbkdf2@SpringSecurity_v5_8";
        var encoder = new DelegatingPasswordEncoder(current,
                Map.of(current, Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8()));
        encoder.setDefaultPasswordEncoderForMatches(new BCryptPasswordEncoder() {
            @Override
            protected boolean matchesNonNull(String rawPassword, String encodedPassword) {
                // Existing users have unprefixed BCrypt hashes.
                return rawPassword.getBytes(StandardCharsets.UTF_8).length <= 72
                    && super.matchesNonNull(rawPassword, encodedPassword);
            }
        });
        return encoder;
    }

    @Bean
    public DaoAuthenticationProvider authProvider() {
        DaoAuthenticationProvider provider =
            new DaoAuthenticationProvider(userDetailsService);

        provider.setPasswordEncoder(passwordEncoder());

        return provider;
    }

    @Bean
    @Order(1)
    public SecurityFilterChain apiFilterChain(HttpSecurity http)
            throws Exception {

        http
            .securityMatcher(
                PathPatternRequestMatcher.withDefaults().matcher("/api/**")
            )
            // These endpoints authenticate with a mobile token or an Apple-signed payload.
            .csrf(csrf -> csrf.ignoringRequestMatchers(
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/auth/mobile/restore"),
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/auth/mobile/revoke"),
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, AppStoreNotificationController.PATH)
            ))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(
                    HttpMethod.GET,
                     "/api/auth/csrf",
                    "/api/exchange-rates",
                    "/api/exchange-rates/history" 
                ).permitAll()
                .requestMatchers(
                    HttpMethod.POST,
                    "/api/auth/login",
                    "/api/auth/register",
                    "/api/auth/email/register/code",
                    "/api/auth/email/register/confirm",
                    "/api/auth/email/register/verify",
                    "/api/auth/email/register/complete",
                    "/api/auth/email/login",
                    "/api/auth/mobile/restore",
                    "/api/auth/mobile/revoke",
                    AppStoreNotificationController.PATH
                ).permitAll()
                .anyRequest().authenticated()
            )
            .requestCache(cache -> cache
                .requestCache(new NullRequestCache())
            )
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, exception) ->
                    writeJson(
                        response,
                        401,
                        new ApiError(401, "Authentication is required")
                    )
                )
                .accessDeniedHandler((request, response, exception) ->
                    writeJson(
                        response,
                        403,
                        new ApiError(403, "Access denied")
                    )
                )
            )
            .formLogin(login -> login
                .loginPage("/login")
                .loginProcessingUrl("/api/auth/login")
                .successHandler((request, response, authentication) ->
                    writeJson(
                        response,
                        200,
                        new AuthResponse(authentication.getName())
                    )
                )
                .failureHandler((request, response, exception) ->
                    writeJson(
                        response,
                        401,
                        new ApiError(401, "Invalid username or password")
                    )
                )
            )
            .logout(logout -> logout
                .logoutUrl("/api/auth/logout")
                .invalidateHttpSession(true)
                .clearAuthentication(true)
                .deleteCookies("JSESSIONID")
                .logoutSuccessHandler((request, response, authentication) ->
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT)
                )
            );

        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain webFilterChain(HttpSecurity http)
            throws Exception {

        http
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/login", "/register", "/css/**").permitAll()
                .anyRequest().authenticated()
            )
            .formLogin(login -> login
                .loginPage("/login")
                .defaultSuccessUrl("/", true)
                .permitAll()
            )
            .logout(logout -> logout.permitAll());

        return http.build();
    }

    private void writeJson(HttpServletResponse response,
                           int status,
                           Object body) throws IOException {

        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");

        objectMapper.writeValue(response.getOutputStream(), body);
    }
}