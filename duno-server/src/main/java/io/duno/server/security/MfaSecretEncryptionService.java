package io.duno.server.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/** AES-256-GCM envelope encryption for MFA seeds; key material is supplied externally. */
@Service
public class MfaSecretEncryptionService {
    private static final String VERSION = "v1.";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final byte[] AAD = "duno:mfa-secret:v1".getBytes(StandardCharsets.UTF_8);
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String encodedKey;

    public MfaSecretEncryptionService(
            @Value("${duno.security.mfa.encryption-key:}") String encodedKey) {
        this.encodedKey = encodedKey;
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            throw new IllegalArgumentException("MFA secret is required");
        }
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(AAD);
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, payload, 0, nonce.length);
            System.arraycopy(encrypted, 0, payload, nonce.length, encrypted.length);
            return VERSION + Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Unable to encrypt MFA secret", failure);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null || !ciphertext.startsWith(VERSION)) {
            throw new IllegalArgumentException("Unsupported MFA ciphertext format");
        }
        final byte[] payload;
        try {
            payload = Base64.getUrlDecoder().decode(ciphertext.substring(VERSION.length()));
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Invalid MFA ciphertext", malformed);
        }
        if (payload.length <= NONCE_BYTES + TAG_BITS / 8) {
            throw new IllegalArgumentException("Invalid MFA ciphertext");
        }
        byte[] nonce = Arrays.copyOfRange(payload, 0, NONCE_BYTES);
        byte[] encrypted = Arrays.copyOfRange(payload, NONCE_BYTES, payload.length);
        try {
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(AAD);
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (AEADBadTagException tampered) {
            throw new IllegalArgumentException("MFA ciphertext authentication failed", tampered);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Unable to decrypt MFA secret", failure);
        }
    }

    private SecretKeySpec key() {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw new IllegalStateException("DUNO_MFA_ENCRYPTION_KEY must be configured before MFA can be used");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(encodedKey);
            if (bytes.length != 32) {
                throw new IllegalStateException("DUNO_MFA_ENCRYPTION_KEY must decode to exactly 32 bytes");
            }
            return new SecretKeySpec(bytes, "AES");
        } catch (IllegalArgumentException malformed) {
            throw new IllegalStateException("DUNO_MFA_ENCRYPTION_KEY must be valid Base64", malformed);
        }
    }
}
