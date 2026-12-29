package io.duno.server.security;

/** Raised when an MFA login challenge exceeds its persisted verification budget. */
public class MfaLoginRateLimitException extends RuntimeException {
    public MfaLoginRateLimitException() {
        super("MFA login verification attempts are temporarily exhausted");
    }
}
