package io.duno.server.identity;

public class UserNotFoundException extends RuntimeException {
    public UserNotFoundException(long userId) {
        super("用户不存在");
    }
}
