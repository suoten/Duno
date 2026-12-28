package io.duno.server.security;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;

class TotpServiceTest {
    private final TotpService service = new TotpService();
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    void matchesRfc6238Sha1EightDigitTestVector() {
        assertEquals("94287082", service.codeAt(RFC_SECRET, Instant.ofEpochSecond(59), 8));
    }

    @Test
    void verifiesCurrentAndAdjacentThirtySecondWindows() {
        Instant current = Instant.ofEpochSecond(59);
        String previous = service.codeAt(RFC_SECRET, Instant.ofEpochSecond(29), 6);
        String currentCode = service.codeAt(RFC_SECRET, current, 6);
        String next = service.codeAt(RFC_SECRET, Instant.ofEpochSecond(89), 6);

        assertTrue(service.verify(RFC_SECRET, previous, current));
        assertTrue(service.verify(RFC_SECRET, currentCode, current));
        assertTrue(service.verify(RFC_SECRET, next, current));
        assertFalse(service.verify(RFC_SECRET, "not-a-code", current));
        assertFalse(service.verify(RFC_SECRET, "12345", current));
    }

    @Test
    void returnsMatchedTimeStepForAtomicReplayProtection() {
        Instant now = Instant.ofEpochSecond(59);
        long expectedStep = 59 / 30;
        String code = service.codeAt(RFC_SECRET, now, 6);
        assertEquals(OptionalLong.of(expectedStep), service.matchingStep(RFC_SECRET, code, now));
        assertTrue(service.matchingStep(RFC_SECRET, "000000", now).isEmpty());
    }

    @Test
    void generatedSecretsAreTwentyBytesEncodedAsBase32() {
        String secret = service.generateSecret();
        assertEquals(32, secret.length());
        assertTrue(secret.matches("[A-Z2-7]+"));
    }

    @Test
    void provisioningUriEncodesIssuerAndAccount() {
        String uri = service.provisioningUri("Duno Security", "alice@example.com", RFC_SECRET);
        assertTrue(uri.startsWith("otpauth://totp/Duno%20Security:alice%40example.com?"));
        assertTrue(uri.contains("&algorithm=SHA1&digits=6&period=30"));
    }

    @Test
    void rejectsMalformedAndTooShortSecrets() {
        assertThrows(IllegalArgumentException.class, () -> service.verify("bad!", "123456", Instant.EPOCH));
        assertThrows(IllegalArgumentException.class, () -> service.verify("ABC", "123456", Instant.EPOCH));
    }
}
