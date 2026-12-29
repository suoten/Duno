package io.duno.server.identity;

public class UsernameAlreadyExistsException extends RuntimeException {
    public UsernameAlreadyExistsException() {
        super("该用户名已被使用");
    }
}
