package io.duno.server.developer;

public class ModelRecordRelationTargetNotFoundException extends RuntimeException {
    public ModelRecordRelationTargetNotFoundException() {
        super("关联目标不存在或当前用户无权访问");
    }
}
