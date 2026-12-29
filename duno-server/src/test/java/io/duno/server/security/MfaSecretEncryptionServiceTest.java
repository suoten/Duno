package io.duno.server.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class MfaSecretEncryptionServiceTest {
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    @Test
    void encryptsAndDecryptsUsingVersionedAuthenticatedCiphertext() {
        MfaSecretEncryptionService service = new MfaSecretEncryptionService(KEY);
        String ciphertext = service.encrypt("JBSWY3DPEHPK3PXP");

        assertTrue(ciphertext.startsWith("v1."));
        assertNotEquals("JBSWY3DPEHPK3PXP", ciphertext);
        assertEquals("JBSWY3DPEHPK3PXP", service.decrypt(ciphertext));
    }

    @Test
    void usesFreshNonceForEveryEncryption() {
        MfaSecretEncryptionService service = new MfaSecretEncryptionService(KEY);
        assertNotEquals(service.encrypt("same-secret"), service.encrypt("same-secret"));
    }

    @Test
    void detectsCiphertextTamperingAndWrongKeys() {
        MfaSecretEncryptionService service = new MfaSecretEncryptionService(KEY);
        String ciphertext = service.encrypt("seed");
        int payloadStart = ciphertext.indexOf('.') + 1;
        char original = ciphertext.charAt(payloadStart);
        char replacement = original == 'A' ? 'B' : 'A';
        String tampered = ciphertext.substring(0, payloadStart) + replacement
                + ciphertext.substring(payloadStart + 1);

        assertThrows(IllegalArgumentException.class, () -> service.decrypt(tampered));
        MfaSecretEncryptionService otherKey = new MfaSecretEncryptionService(
                Base64.getEncoder().encodeToString(new byte[]{1, 0, 0, 0, 0, 0, 0, 0,
                        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}));
        assertThrows(IllegalArgumentException.class, () -> otherKey.decrypt(ciphertext));
    }

    @Test
    void refusesToOperateWithoutExternallySuppliedKey() {
        MfaSecretEncryptionService service = new MfaSecretEncryptionService("");
        assertThrows(IllegalStateException.class, () -> service.encrypt("seed"));
    }

    @Test
    void rejectsIncorrectKeyLengthAndUnsupportedCiphertextVersion() {
        MfaSecretEncryptionService shortKey = new MfaSecretEncryptionService(
                Base64.getEncoder().encodeToString(new byte[16]));
        assertThrows(IllegalStateException.class, () -> shortKey.encrypt("seed"));
        assertThrows(IllegalArgumentException.class,
                () -> new MfaSecretEncryptionService(KEY).decrypt("v2.payload"));
    }
}
