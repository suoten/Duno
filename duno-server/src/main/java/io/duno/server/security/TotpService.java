package io.duno.server.security;

import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Locale;
import java.util.OptionalLong;

/** RFC 6238 TOTP primitives using HMAC-SHA1 and 30-second time steps. */
@Service
public class TotpService {
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final int TIME_STEP_SECONDS = 30;
    private static final SecureRandom RANDOM = new SecureRandom();

    public String generateSecret() {
        byte[] secret = new byte[20];
        RANDOM.nextBytes(secret);
        return base32Encode(secret);
    }

    public String provisioningUri(String issuer, String accountName, String secret) {
        requireText(issuer, "issuer");
        requireText(accountName, "accountName");
        decodeSecret(secret);
        String label = urlEncode(issuer) + ":" + urlEncode(accountName);
        return "otpauth://totp/" + label + "?secret=" + urlEncode(secret)
                + "&issuer=" + urlEncode(issuer) + "&algorithm=SHA1&digits=6&period=30";
    }

    public boolean verify(String secret, String code, Instant now) {
        return matchingStep(secret, code, now).isPresent();
    }

    /**
     * Returns the exact accepted time step so callers can persist it atomically
     * and reject a code that has already been accepted, including concurrent requests.
     */
    public OptionalLong matchingStep(String secret, String code, Instant now) {
        if (code == null || !code.matches("[0-9]{6}") || now == null) {
            return OptionalLong.empty();
        }
        byte[] key = decodeSecret(secret);
        long currentStep = now.getEpochSecond() / TIME_STEP_SECONDS;
        byte[] supplied = code.getBytes(StandardCharsets.US_ASCII);
        for (long step = Math.max(0, currentStep - 1); step <= currentStep + 1; step++) {
            byte[] expected = codeForStep(key, step, 6).getBytes(StandardCharsets.US_ASCII);
            if (MessageDigest.isEqual(expected, supplied)) {
                return OptionalLong.of(step);
            }
        }
        return OptionalLong.empty();
    }

    /** Exposed for deterministic RFC-vector tests and controlled diagnostics. */
    String codeAt(String secret, Instant instant, int digits) {
        if (instant == null || (digits != 6 && digits != 8)) {
            throw new IllegalArgumentException("TOTP requires an instant and 6 or 8 digits");
        }
        return codeForStep(decodeSecret(secret), instant.getEpochSecond() / TIME_STEP_SECONDS, digits);
    }

    private static String codeForStep(byte[] key, long step, int digits) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
            int offset = hash[hash.length - 1] & 0x0f;
            int binary = ((hash[offset] & 0x7f) << 24)
                    | ((hash[offset + 1] & 0xff) << 16)
                    | ((hash[offset + 2] & 0xff) << 8)
                    | (hash[offset + 3] & 0xff);
            int modulus = digits == 6 ? 1_000_000 : 100_000_000;
            return String.format(Locale.ROOT, "%0" + digits + "d", binary % modulus);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA1 is unavailable", impossible);
        }
    }

    private static byte[] decodeSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("TOTP secret is required");
        }
        String normalized = secret.replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
        int buffer = 0;
        int bitsLeft = 0;
        byte[] output = new byte[normalized.length() * 5 / 8 + 1];
        int index = 0;
        for (char character : normalized.toCharArray()) {
            int value = BASE32.indexOf(character);
            if (value < 0) {
                throw new IllegalArgumentException("TOTP secret is not valid Base32");
            }
            buffer = (buffer << 5) | value;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                output[index++] = (byte) (buffer >> (bitsLeft - 8));
                bitsLeft -= 8;
            }
        }
        if (index < 10) {
            throw new IllegalArgumentException("TOTP secret is too short");
        }
        return java.util.Arrays.copyOf(output, index);
    }

    private static String base32Encode(byte[] input) {
        StringBuilder output = new StringBuilder((input.length * 8 + 4) / 5);
        int buffer = 0;
        int bitsLeft = 0;
        for (byte value : input) {
            buffer = (buffer << 8) | (value & 0xff);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                output.append(BASE32.charAt((buffer >> (bitsLeft - 5)) & 0x1f));
                bitsLeft -= 5;
            }
        }
        if (bitsLeft > 0) {
            output.append(BASE32.charAt((buffer << (5 - bitsLeft)) & 0x1f));
        }
        return output.toString();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank() || !value.equals(value.trim())) {
            throw new IllegalArgumentException(name + " is required");
        }
    }
}
