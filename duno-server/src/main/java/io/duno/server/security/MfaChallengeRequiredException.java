package io.duno.server.security;

/** Raised when a request does not carry a valid, server-side MFA challenge session. */
public class MfaChallengeRequiredException extends RuntimeException {
    public MfaChallengeRequiredException() {
        super("A valid MFA login challenge is required");
    }
}
