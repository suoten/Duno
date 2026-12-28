package io.duno.server.developer;

public class DataModelVersionConflictException extends RuntimeException {
    public DataModelVersionConflictException() {
        super("模型草稿已被其他操作更新，请刷新后重新编辑");
    }
}
