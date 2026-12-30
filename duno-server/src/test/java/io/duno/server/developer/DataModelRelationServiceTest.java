package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DataModelRelationServiceTest {

    @Test
    void comparesPublishedForeignKeysAndDetectsMissingMismatchAndUnexpectedConstraints() {
        var expected = List.of(
                new DataModelRelationService.ExpectedForeignKey("duno_fk_customer_account",
                        "duno_biz_customer_12345678", "duno_biz_account_87654321",
                        "account_id", "id", "RESTRICT", "CASCADE"));
        var actual = List.of(
                new DataModelRelationService.ActualForeignKey("duno_fk_customer_account",
                        "duno_biz_customer_12345678", "duno_biz_account_87654321",
                        "account_id", "id", "CASCADE", "CASCADE", true),
                new DataModelRelationService.ActualForeignKey("legacy_fk",
                        "duno_biz_customer_12345678", "legacy_account",
                        "legacy_id", "id", "NO ACTION", "NO ACTION", true));

        var differences = DataModelRelationService.comparePhysicalRelations(expected, actual);

        assertEquals(2, differences.size());
        assertTrue(differences.stream().anyMatch(item ->
                item.constraintName().equals("duno_fk_customer_account")
                        && item.status().equals("MISMATCH")));
        assertTrue(differences.stream().anyMatch(item ->
                item.constraintName().equals("legacy_fk")
                        && item.status().equals("UNEXPECTED")));
    }

    @Test
    void reportsMissingAndUnvalidatedForeignKeysAsDrift() {
        var expected = List.of(
                new DataModelRelationService.ExpectedForeignKey("fk_missing", "source", "target",
                        "target_id", "id", "NO ACTION", "NO ACTION"),
                new DataModelRelationService.ExpectedForeignKey("fk_unvalidated", "source", "target",
                        "other_id", "id", "NO ACTION", "NO ACTION"));
        var actual = List.of(
                new DataModelRelationService.ActualForeignKey("fk_unvalidated", "source", "target",
                        "other_id", "id", "NO ACTION", "NO ACTION", false));

        var differences = DataModelRelationService.comparePhysicalRelations(expected, actual);

        assertEquals(2, differences.size());
        assertTrue(differences.stream().anyMatch(item -> item.constraintName().equals("fk_missing")
                && item.status().equals("MISSING")));
        assertTrue(differences.stream().anyMatch(item -> item.constraintName().equals("fk_unvalidated")
                && item.status().equals("MISMATCH")));
    }
}
