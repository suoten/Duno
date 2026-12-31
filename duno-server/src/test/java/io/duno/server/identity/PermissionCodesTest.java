package io.duno.server.identity;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PermissionCodesTest {

    @Test
    void allPermissionCodesAreUniqueAndUseCanonicalFormat() throws IllegalAccessException {
        Set<String> codes = new HashSet<>();

        for (Class<?> group : new Class<?>[]{
                PermissionCodes.Identity.class,
                PermissionCodes.Security.class,
                PermissionCodes.Audit.class}) {
            for (Field field : group.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }

                String code = (String) field.get(null);
                assertTrue(code.matches("[a-z]+(?:\\.[a-z]+){1,2}"),
                        () -> "Invalid permission code: " + code);
                assertTrue(codes.add(code), () -> "Duplicate permission code: " + code);
            }
        }

        assertEquals(13, codes.size(), "Permission constants must match the permission catalog");
    }
    @Test
    void fieldPermissionCodesAreStableAndFitCatalogColumn() {
        String modelCode = "m".repeat(63);
        String fieldCode = "f".repeat(63);
        String read = PermissionCodes.DataModel.fieldReadPermissionCode(modelCode, fieldCode);
        String write = PermissionCodes.DataModel.fieldWritePermissionCode(modelCode, fieldCode);

        assertTrue(read.length() <= 128);
        assertTrue(write.length() <= 128);
        assertTrue(read.startsWith("data." + modelCode + ".field."));
        assertTrue(read.endsWith(".read"));
        assertTrue(write.endsWith(".write"));
        assertTrue(read.substring(0, read.lastIndexOf('.')).equals(
                write.substring(0, write.lastIndexOf('.'))));
        assertEquals(read, PermissionCodes.DataModel.fieldReadPermissionCode(modelCode, fieldCode));
    }

}
