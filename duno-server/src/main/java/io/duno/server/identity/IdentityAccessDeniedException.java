package io.duno.server.identity;

/** Raised when the authenticated actor lacks permission for an identity operation. */
public class IdentityAccessDeniedException extends RuntimeException {
    public IdentityAccessDeniedException(String message) {
        super(message);
    }
}
