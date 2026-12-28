package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DataModelDraftServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final DataModelDraftService service = new DataModelDraftService(jdbc, authorization);

    @Test
    void requiresReadPermissionBeforeListingModels() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, service::list);
        verifyNoInteractions(jdbc);
    }

    @Test
    void requiresManagePermissionBeforeCreatingModel() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.create("customer", "客户", "", List.of()));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUnsafeModelAndFieldIdentifiersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create("Customer;DROP_TABLE", "客户", "", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("created_at", "创建时间",
                                "DATETIME", false, false, null, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("name", "名称", "UNKNOWN",
                                false, false, null, 0))));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsDuplicateFieldCodesAndInvalidLengthRules() {
        var duplicate = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING", true, false, 80, 0),
                new DataModelDraftService.FieldDefinition("name", "姓名", "STRING", false, false, 80, 1));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", duplicate));

        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("age", "年龄", "INTEGER",
                                false, false, 10, 0))));
        verifyNoInteractions(jdbc);
    }

    @Test
    void enforcesTheOneHundredFieldLimit() {
        var fields = java.util.stream.IntStream.range(0, 101)
                .mapToObj(i -> new DataModelDraftService.FieldDefinition(
                        "field_" + i, "字段" + i, "STRING", false, false, null, i))
                .toList();
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", fields));
        verifyNoInteractions(jdbc);
    }
}
