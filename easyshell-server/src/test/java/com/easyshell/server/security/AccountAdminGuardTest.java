package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AccountAdminGuardTest {

    private static final String TOKEN = "synthetic-installation-token";
    private static final String IP = "192.0.2.5";

    private final AuditLogService audit = mock(AuditLogService.class);
    private final AtomicLong clock = new AtomicLong(0);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void setupTokenVerifierComparesUtf8InConstantTimeAndRejectsMissingConfiguration() {
        var verifier = new SetupTokenVerifier("pässwörd");
        assertTrue(verifier.isConfigured());
        assertTrue(verifier.matches("pässwörd"));
        assertFalse(verifier.matches("passwörd"));
        assertFalse(verifier.matches(null));
        assertFalse(verifier.matches(""));

        var missing = new SetupTokenVerifier("");
        assertFalse(missing.isConfigured());
        assertFalse(missing.matches(""));
        assertFalse(missing.matches("anything"));
    }

    @Test
    void missingConfigurationReturns503AndDoesNotAuditAComparisonFailure() {
        var guard = guard("");
        authenticate(9L, "actor");

        var failure = assertThrows(BusinessException.class,
                () -> guard.require(request(IP, "anything")));

        assertEquals(503, failure.getCode());
        verifyNoInteractions(audit);
    }

    @Test
    void unauthenticatedCallerGets401BeforeTokenEvaluation() {
        var guard = guard(TOKEN);
        var failure = assertThrows(BusinessException.class,
                () -> guard.require(request(IP, TOKEN)));
        assertEquals(401, failure.getCode());
        verifyNoInteractions(audit);
    }

    @Test
    void missingOrWrongTokenIs403AuditedWithoutTokenMaterial() {
        var guard = guard(TOKEN);
        authenticate(9L, "actor");

        assertEquals(403, assertThrows(BusinessException.class, () -> guard.require(request(IP, null))).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> guard.require(request(IP, "wrong-value"))).getCode());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit, times(2)).logSync(eq(9L), eq("actor"), eq("ACCOUNT_ADMIN_DENIED"), eq("user"),
                isNull(), detail.capture(), eq(IP), eq("denied"));
        assertTrue(detail.getAllValues().stream().allMatch(value ->
                value.contains("actor=9") && value.contains("target=account-admin")
                        && value.contains("ip=" + IP) && value.contains("result=denied")));
        assertTrue(detail.getAllValues().stream().noneMatch(value ->
                value.contains(TOKEN) || value.contains("wrong-value")));
        BusinessException failure = assertThrows(BusinessException.class,
                () -> guard.require(request(IP, "another-wrong-value")));
        assertFalse(failure.getMessage().contains("another-wrong-value"));
    }

    @Test
    void validTokenPassesAndClearsTheFailureWindow() {
        var guard = guard(TOKEN);
        authenticate(9L, "actor");

        for (int attempt = 0; attempt < 9; attempt++) {
            assertThrows(BusinessException.class, () -> guard.require(request(IP, "wrong")));
        }
        assertDoesNotThrow(() -> guard.require(request(IP, TOKEN)));
        for (int attempt = 0; attempt < 10; attempt++) {
            assertEquals(403, assertThrows(BusinessException.class,
                    () -> guard.require(request(IP, "wrong"))).getCode());
        }
    }

    @Test
    void throttlesAfterTenFailuresPerIpAndAccountAndRecoversAfterOneMinute() {
        var guard = guard(TOKEN);
        authenticate(9L, "actor");

        for (int attempt = 0; attempt < 10; attempt++) {
            assertEquals(403, assertThrows(BusinessException.class,
                    () -> guard.require(request(IP, "wrong"))).getCode());
        }
        BusinessException throttled = assertThrows(BusinessException.class,
                () -> guard.require(request(IP, "wrong")));
        assertEquals(429, throttled.getCode());
        verify(audit).logSync(eq(9L), eq("actor"), eq("ACCOUNT_ADMIN_DENIED"), eq("user"),
                isNull(), contains("result=throttled"), eq(IP), eq("denied"));

        // Another source address or account is not blocked by this bucket.
        assertDoesNotThrow(() -> guard.require(request("198.51.100.9", TOKEN)));
        authenticate(10L, "other-actor");
        assertDoesNotThrow(() -> guard.require(request(IP, TOKEN)));

        authenticate(9L, "actor");
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1) + 1);
        assertDoesNotThrow(() -> guard.require(request(IP, TOKEN)));
    }

    private AccountAdminGuard guard(String token) {
        return new AccountAdminGuard(new SetupTokenVerifier(token), audit, clock::get);
    }

    private static void authenticate(Long id, String username) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(id, username));
    }

    private static MockHttpServletRequest request(String ip, String token) {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr(ip);
        if (token != null) {
            request.addHeader(AccountAdminGuard.HEADER, token);
        }
        return request;
    }
}
