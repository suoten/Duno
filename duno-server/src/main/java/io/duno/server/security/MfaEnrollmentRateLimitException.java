package io.duno.server.security;

/** Raised when MFA enrollment confirmation is temporarily throttled. */
public class MfaEnrollmentRateLimitException extends RuntimeException {
    public MfaEnrollmentRateLimitException() {
        super("MFA enrollment confirmation is temporarily rate limited");
    }
}
