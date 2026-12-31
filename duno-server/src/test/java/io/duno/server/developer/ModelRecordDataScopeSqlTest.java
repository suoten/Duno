package io.duno.server.developer;

import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelRecordDataScopeSqlTest {

    @Test
    void selfScopeRestrictsRowsToAuthenticatedCreator() {
        var predicate = ModelRecordDataScopeSql.forAlias("record_row",
                new UserDataScopeService.UserScope(7L, 20L, false, false, false));

        assertEquals("(record_row.created_by = ?)", predicate.sql());
        assertEquals(List.of(7L), predicate.parameters());
    }

    @Test
    void departmentScopeUnionsSelfAndSameDepartmentRows() {
        var predicate = ModelRecordDataScopeSql.forAlias("record_row",
                new UserDataScopeService.UserScope(7L, 20L, false, true, false));

        assertTrue(predicate.sql().startsWith("(record_row.created_by = ? OR EXISTS"));
        assertTrue(predicate.sql().contains("scope_creator.department_id = ?"));
        assertEquals(List.of(7L, 20L), predicate.parameters());
    }

    @Test
    void departmentTreeScopeUsesCycleSafeRecursiveUnion() {
        var predicate = ModelRecordDataScopeSql.forAlias("record_row",
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));

        assertTrue(predicate.sql().contains("WITH RECURSIVE actor_department_tree"));
        assertTrue(predicate.sql().matches("(?s).*\\n\\s*UNION\\s*\\n.*"));
        assertFalse(predicate.sql().contains("UNION ALL"));
        assertEquals(List.of(7L, 20L), predicate.parameters());
    }

    @Test
    void combinedRoleScopesAreUnionedWithoutDroppingSelf() {
        var predicate = ModelRecordDataScopeSql.forAlias("record_row",
                new UserDataScopeService.UserScope(7L, 20L, false, true, true));

        assertEquals(3, predicate.sql().split(" OR ", -1).length);
        assertEquals(List.of(7L, 20L, 20L), predicate.parameters());
    }

    @Test
    void allScopeUsesUnrestrictedPredicateWithoutBindParameters() {
        var predicate = ModelRecordDataScopeSql.forAlias("record_row",
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));

        assertEquals("TRUE", predicate.sql());
        assertTrue(predicate.parameters().isEmpty());
    }

    @Test
    void nullDepartmentFailsClosedToSelfAndKeepsNullBindValuesSafe() {
        var predicate = ModelRecordDataScopeSql.forAlias("record_row",
                new UserDataScopeService.UserScope(7L, null, false, true, true));

        assertEquals(java.util.Arrays.asList(7L, null, null), predicate.parameters());
        assertTrue(predicate.sql().contains("scope_creator.department_id = ?"));
    }

    @Test
    void rejectsUntrustedSqlAliasesAndInvalidScopes() {
        assertThrows(IllegalArgumentException.class, () -> ModelRecordDataScopeSql.forAlias(
                "record_row; DELETE FROM duno_user", new UserDataScopeService.UserScope(7L, 20L, false, false, false)));
        assertThrows(IllegalArgumentException.class, () -> ModelRecordDataScopeSql.forAlias(
                "record_row", new UserDataScopeService.UserScope(0L, 20L, false, false, false)));
        assertThrows(IllegalArgumentException.class, () -> ModelRecordDataScopeSql.forAlias("record_row", null));
    }
}
