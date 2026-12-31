package io.duno.server.developer;

import io.duno.server.identity.UserDataScopeService;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds a parameterized row-visibility predicate for model-record SELECT and UPDATE statements.
 *
 * <p>Runtime record LIST, READ and UPDATE operations use this predicate. Callers must
 * combine the predicate with their SQL statement and bind every
 * parameter in order. The physical table's created_by column is server-managed.</p>
 */
public final class ModelRecordDataScopeSql {
    private ModelRecordDataScopeSql() {
    }

    public static SqlPredicate forAlias(String tableAlias, UserDataScopeService.UserScope scope) {
        if (tableAlias == null || !tableAlias.matches("[a-z][a-z0-9_]{0,30}")) {
            throw new IllegalArgumentException("业务记录表别名无效");
        }
        if (scope == null || scope.actorId() < 1) {
            throw new IllegalArgumentException("当前用户数据范围无效");
        }
        if (scope.all()) return new SqlPredicate("TRUE", List.of());

        List<String> terms = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();
        terms.add(tableAlias + ".created_by = ?");
        parameters.add(scope.actorId());

        if (scope.department()) {
            terms.add("""
                    EXISTS (
                        SELECT 1
                          FROM duno_user scope_creator
                         WHERE scope_creator.id = %s.created_by
                           AND scope_creator.department_id = ?
                    )
                    """.formatted(tableAlias).strip());
            parameters.add(scope.departmentId());
        }

        if (scope.departmentTree()) {
            terms.add("""
                    EXISTS (
                        WITH RECURSIVE actor_department_tree(id) AS (
                            SELECT id FROM duno_department WHERE id = ?
                            UNION
                            SELECT child.id
                              FROM duno_department child
                              JOIN actor_department_tree parent ON child.parent_id = parent.id
                             WHERE child.status = 'ACTIVE'
                        )
                        SELECT 1
                          FROM duno_user scope_creator
                         WHERE scope_creator.id = %s.created_by
                           AND scope_creator.department_id IN (
                               SELECT id FROM actor_department_tree
                           )
                    )
                    """.formatted(tableAlias).strip());
            parameters.add(scope.departmentId());
        }

        return new SqlPredicate("(" + String.join(" OR ", terms) + ")", parameters);
    }

    public record SqlPredicate(String sql, List<Object> parameters) {
        public SqlPredicate {
            if (sql == null || sql.isBlank() || parameters == null) {
                throw new IllegalArgumentException("数据范围 SQL 谓词无效");
            }
            parameters = java.util.Collections.unmodifiableList(new ArrayList<>(parameters));
        }
    }
}
