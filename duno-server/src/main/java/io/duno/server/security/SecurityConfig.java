package io.duno.server.security;

import jakarta.servlet.http.HttpSession;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

@Configuration
public class SecurityConfig {

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SecurityFilterChain applicationSecurity(
            HttpSecurity http, SecurityContextRepository securityContextRepository,
            UserSessionRegistryService sessionRegistry) throws Exception {
        return http
                .securityContext(context -> context.securityContextRepository(securityContextRepository))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/actuator/health", "/actuator/health/**",
                                "/api/v1/identity/users/activate", "/api/v1/security/csrf").permitAll()
                        // These endpoints are public only to reach the password/MFA challenge handlers.
                        // The handlers enforce credentials and the MFA_CHALLENGE session themselves.
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/security/mfa/login/challenge",
                                "/api/v1/security/mfa/login/complete").permitAll()
                        .anyRequest().hasAuthority(DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))
                .formLogin(form -> form.permitAll())
                .logout(logout -> logout
                        .addLogoutHandler((request, response, authentication) -> {
                            HttpSession session = request.getSession(false);
                            if (authentication != null && session != null) {
                                sessionRegistry.revoke(authentication.getName(),
                                        UserSessionRegistryService.digest(session.getId()));
                            }
                        })
                        .permitAll())
                .addFilterAfter(new UserSessionRegistryFilter(sessionRegistry), SecurityContextHolderFilter.class)
                .sessionManagement(session -> session
                        .sessionFixation(fixation -> fixation.changeSessionId()))
                // Keep Spring Security's session-backed CSRF protection enabled.
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }
}