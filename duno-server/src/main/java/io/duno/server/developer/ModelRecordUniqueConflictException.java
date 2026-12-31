package io.duno.server.developer;

public class ModelRecordUniqueConflictException extends RuntimeException {
    public ModelRecordUniqueConflictException() {
        super("唯一字段值已存在，请修改后重试");
    }
}
