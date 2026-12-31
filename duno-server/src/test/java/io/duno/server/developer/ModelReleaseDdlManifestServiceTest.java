package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelReleaseDdlManifestServiceTest {

    @Test
    void ddlTargetSchemaMustBeExplicitNonSystemAndNonTemporary() {
        assertTrue(ModelReleaseDdlManifestService.isSupportedDdlSchema("public"));
        assertTrue(ModelReleaseDdlManifestService.isSupportedDdlSchema("duno_business"));
        assertFalse(ModelReleaseDdlManifestService.isSupportedDdlSchema(null));
        assertFalse(ModelReleaseDdlManifestService.isSupportedDdlSchema(""));
        assertFalse(ModelReleaseDdlManifestService.isSupportedDdlSchema("pg_catalog"));
        assertFalse(ModelReleaseDdlManifestService.isSupportedDdlSchema("pg_temp_12"));
        assertFalse(ModelReleaseDdlManifestService.isSupportedDdlSchema("pg_toast"));
        assertFalse(ModelReleaseDdlManifestService.isSupportedDdlSchema("information_schema"));
    }

    @Test
    void schemaQualifiesEveryGeneratedDdlObjectWithoutChangingCanonicalSql() {
        List<String> statements = List.of(
                "CREATE TABLE \"duno_biz_customer_12345678\" (\"id\" BIGINT NOT NULL);",
                "CREATE UNIQUE INDEX \"duno_ix_123456789012345678901234\" ON \"duno_biz_customer_12345678\" (\"email\");",
                "ALTER TABLE \"duno_biz_customer_12345678\" ADD CONSTRAINT \"duno_fk_123456789012345678901234\" "
                        + "FOREIGN KEY (\"account_id\") REFERENCES \"duno_biz_account_12345678\" (\"id\") "
                        + "ON DELETE RESTRICT ON UPDATE NO ACTION;"
        );

        List<String> qualified = ModelReleaseDdlManifestService.qualifyInstallStatements("tenant_data", statements);

        assertEquals(3, qualified.size());
        assertTrue(qualified.get(0).startsWith("CREATE TABLE \"tenant_data\".\"duno_biz_customer_"));
        assertTrue(qualified.get(1).contains("INDEX \"duno_ix_"));
        assertFalse(qualified.get(1).contains("INDEX \"tenant_data\"."),
                "PostgreSQL index names inherit the table schema and cannot be schema-qualified");
        assertTrue(qualified.get(1).contains(" ON \"tenant_data\".\"duno_biz_customer_"));
        assertTrue(qualified.get(2).startsWith("ALTER TABLE \"tenant_data\".\"duno_biz_customer_"));
        assertTrue(qualified.get(2).contains("REFERENCES \"tenant_data\".\"duno_biz_account_"));
        assertFalse(qualified.stream().anyMatch(sql -> sql.contains("tenant_data\".\"tenant_data")));
        assertThrows(IllegalArgumentException.class, () ->
                ModelReleaseDdlManifestService.qualifyInstallStatements("pg_catalog", statements));
        assertThrows(IllegalArgumentException.class, () ->
                ModelReleaseDdlManifestService.qualifyInstallStatements("tenant_data",
                        List.of("DROP TABLE \"anything\";")));
        assertEquals(statements.get(0), "CREATE TABLE \"duno_biz_customer_12345678\" (\"id\" BIGINT NOT NULL);",
                "Canonical release SQL remains schema-independent and immutable");
    }

    @Test
    void installManifestDigestBindsDatabaseSchemaReleaseAndExactStatements() {
        String releaseDigest = "a".repeat(64);
        List<String> statements = List.of(
                "CREATE TABLE \"tenant_data\".\"duno_biz_customer_12345678\" (\"id\" BIGINT NOT NULL);",
                "CREATE INDEX \"duno_ix_123456789012345678901234\" ON \"tenant_data\".\"duno_biz_customer_12345678\" (\"id\");"
        );

        String digest = ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "tenant_data", releaseDigest, statements);

        assertEquals(64, digest.length());
        assertTrue(digest.matches("[0-9a-f]{64}"));
        assertEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "tenant_data", releaseDigest, List.copyOf(statements)));
        assertNotEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno_test", "tenant_data", releaseDigest, statements));
        assertNotEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno", null, releaseDigest, statements));
        assertNotEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "", releaseDigest, statements));
        assertNotEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "another_schema", releaseDigest, statements));
        assertNotEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "tenant_data", "b".repeat(64), statements));
        assertNotEquals(digest, ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "tenant_data", releaseDigest,
                List.of(statements.get(0), statements.get(1) + " ")));
        assertThrows(IllegalArgumentException.class, () ->
                ModelReleaseDdlManifestService.installManifestSha256(
                        "duno", "tenant_data", releaseDigest, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                ModelReleaseDdlManifestService.installManifestSha256(
                        "duno", "tenant_data", "invalid", statements));
    }

    @Test
    void mapsReleaseFieldTypesToPostgresCatalogFormatTypeValues() {
        assertEquals("bigint", ModelReleaseDdlManifestService.expectedPostgresType("id", null));
        assertEquals("character varying(64)", ModelReleaseDdlManifestService.expectedPostgresType(
                "code", new DataModelDraftService.FieldDefinition(
                        "code", "编码", "STRING", false, false, 64, 0)));
        assertEquals("text", ModelReleaseDdlManifestService.expectedPostgresType(
                "description", new DataModelDraftService.FieldDefinition(
                        "description", "描述", "TEXT", false, false, null, 0)));
        assertEquals("integer", ModelReleaseDdlManifestService.expectedPostgresType(
                "count", new DataModelDraftService.FieldDefinition(
                        "count", "数量", "INTEGER", false, false, null, 0)));
        assertEquals("numeric(18,4)", ModelReleaseDdlManifestService.expectedPostgresType(
                "amount", new DataModelDraftService.FieldDefinition(
                        "amount", "金额", "DECIMAL", false, false, null, 0)));
        assertEquals("boolean", ModelReleaseDdlManifestService.expectedPostgresType(
                "active", new DataModelDraftService.FieldDefinition(
                        "active", "启用", "BOOLEAN", false, false, null, 0)));
        assertEquals("date", ModelReleaseDdlManifestService.expectedPostgresType(
                "birthday", new DataModelDraftService.FieldDefinition(
                        "birthday", "日期", "DATE", false, false, null, 0)));
        assertEquals("timestamp with time zone", ModelReleaseDdlManifestService.expectedPostgresType(
                "created_on", new DataModelDraftService.FieldDefinition(
                        "created_on", "创建时间", "DATETIME", false, false, null, 0)));
    }

    @Test
    void releaseTableIdentityMustMatchBothSnapshotAndModelCode() {
        String expected = DataModelDraftService.physicalTableName("customer_profile");
        assertTrue(ModelReleaseDdlManifestService.snapshotIdentityMatches(
                "customer_profile", expected, expected));
        assertFalse(ModelReleaseDdlManifestService.snapshotIdentityMatches(
                "customer_profile", "duno_biz_other_12345678", expected));
        assertFalse(ModelReleaseDdlManifestService.snapshotIdentityMatches(
                "another_model", expected, expected));
        assertFalse(ModelReleaseDdlManifestService.snapshotIdentityMatches(
                "customer_profile", expected, "unexpected_table"));
        assertFalse(ModelReleaseDdlManifestService.snapshotIdentityMatches(
                null, expected, expected));
    }

    @Test
    void onlyCurrentUnmodifiedDraftReleaseCanBeUsedAsFirstInstallTarget() {
        assertTrue(ModelReleaseDdlManifestService.isReleaseCurrent("DRAFT", 5, 2, 2, 4));
        assertFalse(ModelReleaseDdlManifestService.isReleaseCurrent("DRAFT", 6, 2, 2, 4),
                "A draft edit after publication must invalidate the installation target");
        assertFalse(ModelReleaseDdlManifestService.isReleaseCurrent("DRAFT", 5, 3, 2, 4),
                "A newer published release must supersede the old release");
        assertFalse(ModelReleaseDdlManifestService.isReleaseCurrent("ARCHIVED", 5, 2, 2, 4));
        assertFalse(ModelReleaseDdlManifestService.isReleaseCurrent("DRAFT", 4, 2, 2, 4));
    }

    @Test
    void rendersFirstInstallTableAndIndexesAsSeparateDeterministicStatements() {
        var model = new DataModelDraftService.ModelSummary(3L, "customer_profile",
                "客户档案", "", "DRAFT", 4, 2, java.time.Instant.EPOCH);
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING",
                        true, false, 80, 0),
                new DataModelDraftService.FieldDefinition("email", "邮箱", "STRING",
                        false, false, 160, 1));
        var indexes = List.of(new DataModelDraftService.IndexDefinition(
                "by_email", List.of("email"), true, 0));

        var statements = DataModelDraftService.renderCreateTableStatements(model, fields, indexes);

        assertEquals(2, statements.size());
        assertTrue(statements.get(0).startsWith("CREATE TABLE"));
        assertTrue(statements.get(0).contains("\"name\" VARCHAR(80) NOT NULL"));
        assertTrue(statements.get(1).startsWith("CREATE UNIQUE INDEX"));
        assertTrue(statements.get(1).contains("\"email\""));
    }

    @Test
    void rendersDeterministicForeignKeyStatementsFromValidatedMetadata() {
        var relation = new DataModelDraftService.ModelRelationDefinition(
                "account_ref", 7L, "account_id", "id", "RESTRICT", "NO ACTION", 0);

        var statements = ModelReleaseDdlManifestService.renderRelationStatements(
                "customer_profile", List.of(relation), Map.of(7L, "account"));

        assertEquals(1, statements.size());
        assertTrue(statements.get(0).startsWith("ALTER TABLE \""
                + DataModelDraftService.physicalTableName("customer_profile") + "\""));
        assertTrue(statements.get(0).contains("FOREIGN KEY (\"account_id\")"));
        assertTrue(statements.get(0).contains("REFERENCES \""
                + DataModelDraftService.physicalTableName("account") + "\" (\"id\")"));
        assertTrue(statements.get(0).endsWith("ON DELETE RESTRICT ON UPDATE NO ACTION;"));
    }

    @Test
    void rejectsUnsafeForeignKeyActionsAndMissingTargetCodes() {
        var invalidAction = new DataModelDraftService.ModelRelationDefinition(
                "account_ref", 7L, "account_id", "id", "CASCADE; DROP TABLE users", "NO ACTION", 0);
        assertThrows(IllegalArgumentException.class, () ->
                ModelReleaseDdlManifestService.renderRelationStatements(
                        "customer_profile", List.of(invalidAction), Map.of(7L, "account")));

        var missingTarget = new DataModelDraftService.ModelRelationDefinition(
                "account_ref", 7L, "account_id", "id", "RESTRICT", "NO ACTION", 0);
        assertThrows(IllegalArgumentException.class, () ->
                ModelReleaseDdlManifestService.renderRelationStatements(
                        "customer_profile", List.of(missingTarget), Map.of()));
    }

    @Test
    void releaseRelationValidationChecksFieldExistenceUniquenessAndTypeCompatibility() {
        var source = List.of(
                new DataModelDraftService.FieldDefinition("account_id", "账户", "INTEGER",
                        false, false, null, 0),
                new DataModelDraftService.FieldDefinition("external_ref", "外部编号", "STRING",
                        false, false, 64, 1));
        var compatibleTarget = List.of(
                new DataModelDraftService.FieldDefinition("id", "编号", "INTEGER",
                        true, true, null, 0),
                new DataModelDraftService.FieldDefinition("external_ref", "外部编号", "STRING",
                        false, true, 64, 1),
                new DataModelDraftService.FieldDefinition("account_id", "账户编号", "INTEGER",
                        false, false, null, 2));

        var toId = new DataModelDraftService.ModelRelationDefinition(
                "account_ref", 7L, "id", "id", "NO ACTION", "NO ACTION", 0);
        assertNull(ModelReleaseDdlManifestService.validateRelation(source, toId, compatibleTarget));

        var toUniqueField = new DataModelDraftService.ModelRelationDefinition(
                "external_ref", 7L, "external_ref", "external_ref", "NO ACTION", "NO ACTION", 0);
        assertNull(ModelReleaseDdlManifestService.validateRelation(source, toUniqueField, compatibleTarget));

        var toNonUnique = new DataModelDraftService.ModelRelationDefinition(
                "external_ref", 7L, "external_ref", "account_id", "NO ACTION", "NO ACTION", 0);
        assertTrue(ModelReleaseDdlManifestService.validateRelation(source, toNonUnique, compatibleTarget)
                .contains("单列唯一性"));

        var requiredSource = List.of(new DataModelDraftService.FieldDefinition(
                "account_id", "账户", "STRING", true, false, 64, 0));
        var setNullRelation = new DataModelDraftService.ModelRelationDefinition(
                "account_ref", 7L, "account_id", "external_ref", "SET NULL", "NO ACTION", 0);
        assertTrue(ModelReleaseDdlManifestService.validateRelation(requiredSource,
                setNullRelation, compatibleTarget).contains("必填外键源字段"));

        var mismatchedType = new DataModelDraftService.ModelRelationDefinition(
                "external_ref", 7L, "external_ref", "id", "NO ACTION", "NO ACTION", 0);
        assertTrue(ModelReleaseDdlManifestService.validateRelation(source, mismatchedType, compatibleTarget)
                .contains("类型或长度不兼容"));

        var missingSource = new DataModelDraftService.ModelRelationDefinition(
                "missing_ref", 7L, "missing", "id", "NO ACTION", "NO ACTION", 0);
        assertTrue(ModelReleaseDdlManifestService.validateRelation(source, missingSource, compatibleTarget)
                .contains("不存在的字段"));
    }

    @Test
    void persistedInstallManifestSnapshotMustMatchEnvironmentAndReleaseDigest() {
        String releaseDigest = "c".repeat(64);
        List<String> statements = List.of("CREATE TABLE \\"public\\".\\"duno_biz_ci_12345678\\" (\\"id\\" BIGINT);");
        String digest = ModelReleaseDdlManifestService.installManifestSha256(
                "duno", "public", releaseDigest, statements);
        String snapshot = "{\\"formatVersion\\":1,\\"statements\\":[\\""
                + statements.get(0).replace("\\\\", "\\\\\\\\").replace("\\\"","\\\\\\\"")
                + "\\"]}";

        assertTrue(ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                "duno", "public", releaseDigest, snapshot, digest));
        assertFalse(ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                "other_db", "public", releaseDigest, snapshot, digest));
        assertFalse(ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                "duno", "other_schema", releaseDigest, snapshot, digest));
        assertFalse(ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                "duno", "public", "d".repeat(64), snapshot, digest));
        assertFalse(ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                "duno", "public", releaseDigest, snapshot.replace("formatVersion\\":1", "formatVersion\\":2"), digest));
        assertFalse(ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                "duno", "public", releaseDigest, "{invalid", digest));
    }

    @Test
    void onlyExecutionGateBlockerAllowsPreExecutionManifestBinding() {
        assertTrue(ModelReleaseDdlManifestService.hasOnlyExecutionGateBlocker(List.of(
                "当前平台尚未开放真实 DDL 执行；本接口仅生成只读清单")));
        assertFalse(ModelReleaseDdlManifestService.hasOnlyExecutionGateBlocker(List.of()));
        assertFalse(ModelReleaseDdlManifestService.hasOnlyExecutionGateBlocker(List.of(
                "目标物理表或同名数据库对象已存在")));
        assertFalse(ModelReleaseDdlManifestService.hasOnlyExecutionGateBlocker(List.of(
                "当前平台尚未开放真实 DDL 执行；本接口仅生成只读清单",
                "目标 schema 缺少 CREATE 权限")));
        assertFalse(ModelReleaseDdlManifestService.hasOnlyExecutionGateBlocker(null));
    }

    @Test
    void rejectsNullOrMalformedRelationContracts() {
        assertTrue(ModelReleaseDdlManifestService.validateRelation(List.of(), null, List.of())
                .contains("无效"));
        var malformed = new DataModelDraftService.ModelRelationDefinition(
                "bad;code", 7L, "account_id", "id", "NO ACTION", "NO ACTION", 0);
        assertTrue(ModelReleaseDdlManifestService.validateRelation(List.of(), malformed, List.of())
                .contains("无效"));
    }
}
