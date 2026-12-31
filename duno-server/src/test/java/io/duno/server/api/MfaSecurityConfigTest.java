package io.duno.server.api;

import io.duno.server.security.DunoUserDetailsService;
import io.duno.server.security.MfaEnrollmentService;
import io.duno.server.security.MfaLoginCompletionService;
import io.duno.server.security.MfaPasswordChallengeService;
import io.duno.server.security.MfaRecoveryCodeManagementService;
import io.duno.server.security.SecurityConfig;
import io.duno.server.security.UserSessionRegistryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(MfaController.class)
@Import({SecurityConfig.class, TraceIdFilter.class, GlobalExceptionHandler.class})
class MfaSecurityConfigTest {
    @Autowired
    private MockMvc mvc;

    @MockBean
    private MfaEnrollmentService enrollment;

    @MockBean
    private MfaPasswordChallengeService passwordChallenge;

    @MockBean
    private MfaLoginCompletionService loginCompletion;

    @MockBean
    private MfaRecoveryCodeManagementService recoveryCodeManagement;

    @MockBean
    private UserSessionRegistryService sessionRegistry;

    @BeforeEach
    void allowAuthenticatedSessionRegistryTouches() {
        when(sessionRegistry.touch(anyString(), anyString(), anyInt(), any(), any())).thenReturn(true);
    }

    @Test
    void passwordChallengeIsPublicButStillRequiresCsrf() throws Exception {
        mvc.perform(post("/api/v1/security/mfa/login/challenge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"secret\"}")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        mvc.perform(post("/api/v1/security/mfa/login/challenge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"secret\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void secondFactorEndpointIsPublicButStillRequiresCsrf() throws Exception {
        when(loginCompletion.complete(any(), any(), eq("123456"))).thenReturn(false);

        mvc.perform(post("/api/v1/security/mfa/login/complete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(csrf()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("MFA_VERIFICATION_FAILED"));

        mvc.perform(post("/api/v1/security/mfa/login/complete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void sessionEndpointRequiresMfaCompleteAuthority() throws Exception {
        mvc.perform(get("/api/v1/security/mfa/session")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/security/mfa/session")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("alice"));
    }

    @Test
    void mfaStatusRequiresMfaCompleteAuthority() throws Exception {
        mvc.perform(get("/api/v1/security/mfa/status")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/security/mfa/status")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isOk());
    }

    @Test
    void activationEndpointRequiresFullMfaAuthenticationAndCsrf() throws Exception {
        mvc.perform(post("/api/v1/security/mfa/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/mfa/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/mfa/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)))
                        .with(csrf()))
                .andExpect(status().isOk());
    }

    @Test
    void recoveryCodeRotationRequiresFullMfaAuthenticationAndCsrf() throws Exception {
        mvc.perform(post("/api/v1/security/mfa/recovery-codes/rotate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/mfa/recovery-codes/rotate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/mfa/recovery-codes/rotate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"123456\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)))
                        .with(csrf()))
                .andExpect(status().isOk());
    }

    @Test
    void lostAuthenticatorResetRequiresFullMfaAuthenticationAndCsrf() throws Exception {
        mvc.perform(post("/api/v1/security/mfa/recovery/reset-authenticator")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .with(csrf()))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/mfa/recovery/reset-authenticator")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY))))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/security/mfa/recovery/reset-authenticator")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}")
                        .with(user("alice").authorities(new SimpleGrantedAuthority(
                                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)))
                        .with(csrf()))
                .andExpect(status().isOk());
    }

    @Test
    void enrollmentEndpointRequiresFullMfaAuthentication() throws Exception {
        mvc.perform(post("/api/v1/security/mfa/enrollment")
                        .with(user("alice").authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .with(csrf()))
                .andExpect(status().isForbidden());
    }
}
