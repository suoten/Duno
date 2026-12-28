package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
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

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsStaleDraftVersionBeforeChangingModelOrFields() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("model_admin", "n/a",
                        List.of(new SimpleGrantedAuthority("MFA_COMPLETE"))));
        when(jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, "model_admin")).thenReturn(9L);
        when(jdbc.queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                String.class, 4L)).thenReturn("DRAFT");
        when(jdbc.queryForObject("SELECT version FROM duno_data_model WHERE id = ?",
                Integer.class, 4L)).thenReturn(3);

        assertThrows(DataModelVersionConflictException.class,
                () -> service.update(4L, 2, "客户档案", "", List.of()));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
    }

    @Test
    void rejectsNullFieldEntriesAndNegativeSortOrdersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", java.util.Arrays.asList(
                        new DataModelDraftService.FieldDefinition("name", "名称", "STRING",
                                false, false, null, 0), null)));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("name", "名称", "STRING",
                                false, false, null, -1))));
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
