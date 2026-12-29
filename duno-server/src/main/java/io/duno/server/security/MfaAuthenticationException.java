package io.duno.server.security;

/** Generic failure for the password stage of MFA login. */
public class MfaAuthenticationException extends RuntimeException {
    public MfaAuthenticationException() {
        super("账户名或密码错误，或账户暂时不可用");
    }
}
