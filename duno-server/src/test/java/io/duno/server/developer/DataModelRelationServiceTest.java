package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DataModelRelationServiceTest {

    @Test
    void acceptsIntegerSourceFieldsReferencingPlatformBigintIds() {
        assertTrue(DataModelRelationService.compatibleFieldShapes("INTEGER", null, "BIGINT", null));
        assertTrue(DataModelRelationService.compatibleFieldShapes("STRING", 64, "STRING", 64));
    }

    @Test
    void rejectsIncompatibleForeignKeyFieldShapes() {
        assertFalse(DataModelRelationService.compatibleFieldShapes("INTEGER", null, "STRING", 64));
        assertFalse(DataModelRelationService.compatibleFieldShapes("STRING", 64, "STRING", 128));
        assertFalse(DataModelRelationService.compatibleFieldShapes("BIGINT", null, "INTEGER", null));
    }

    @Test
    void relationTargetMustExistAndBeUniqueInPublishedFieldSnapshot() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "customer_code", "Customer code", "STRING", true, true, 40, 0),
                new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", false, false, 120, 1));

        var shape = DataModelRelationService.publishedTargetFieldShape(fields, "customer_code");

        assertEquals("STRING", shape.type());
        assertEquals(40, shape.length());
        assertThrows(IllegalArgumentException.class,
                () -> DataModelRelationService.publishedTargetFieldShape(fields, "display_name"));
        assertThrows(IllegalArgumentException.class,
                () -> DataModelRelationService.publishedTargetFieldShape(fields, "missing_code"));
        assertThrows(IllegalArgumentException.class,
                () -> DataModelRelationService.publishedTargetFieldShape(null, "customer_code"));
    }

    @Test
    void relationSourceFieldsCannotPointToMultipleTargets() {
        var first = new DataModelRelationService.RelationDefinition(
                "primary_customer", 42L, "customer_id", "id", "RESTRICT", "NO ACTION", 0);
        var secondTarget = new DataModelRelationService.RelationDefinition(
                "legacy_customer", 43L, "customer_id", "customer_code", "RESTRICT", "NO ACTION", 1);
        var separateField = new DataModelRelationService.RelationDefinition(
                "billing_customer", 44L, "billing_customer_id", "id", "RESTRICT", "NO ACTION", 2);

        assertTrue(DataModelRelationService.hasUniqueRelationSourceFields(List.of(first, separateField)));
        assertFalse(DataModelRelationService.hasUniqueRelationSourceFields(List.of(first, secondTarget)));
        assertFalse(DataModelRelationService.hasUniqueRelationSourceFields(null));
    }

    @Test
    void setNullActionsRequireNullableRelationSourceFields() {
        assertDoesNotThrow(() -> DataModelRelationService.validateSetNullCompatibility(
                false, "SET NULL", "NO ACTION"));
        assertDoesNotThrow(() -> DataModelRelationService.validateSetNullCompatibility(
                false, "RESTRICT", "SET NULL"));
        assertDoesNotThrow(() -> DataModelRelationService.validateSetNullCompatibility(
                true, "RESTRICT", "CASCADE"));
        assertThrows(IllegalArgumentException.class, () ->
                DataModelRelationService.validateSetNullCompatibility(true, "SET NULL", "NO ACTION"));
        assertThrows(IllegalArgumentException.class, () ->
                DataModelRelationService.validateSetNullCompatibility(true, "RESTRICT", "SET NULL"));
    }

    @Test
    void relationPreviewExplainsPhysicalActionsDoNotApplyToLogicalSoftDelete() {
        var notes = DataModelRelationService.relationPreviewNotes();

        assertTrue(notes.stream().anyMatch(note -> note.contains("不执行任何 DDL")));
        assertTrue(notes.stream().anyMatch(note -> note.contains("不代表平台记录软删除或恢复")));
        assertTrue(notes.stream().anyMatch(note -> note.contains("独立审批和数据校验")));
    }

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
