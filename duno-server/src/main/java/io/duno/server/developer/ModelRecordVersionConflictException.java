package io.duno.server.developer;

public class ModelRecordVersionConflictException extends RuntimeException {
    public ModelRecordVersionConflictException() {
        super("业务记录已被其他操作修改，请刷新后重试");
    }
}
