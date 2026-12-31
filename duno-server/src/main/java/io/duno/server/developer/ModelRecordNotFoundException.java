package io.duno.server.developer;

public class ModelRecordNotFoundException extends RuntimeException {
    public ModelRecordNotFoundException() {
        super("业务记录不存在");
    }
}
