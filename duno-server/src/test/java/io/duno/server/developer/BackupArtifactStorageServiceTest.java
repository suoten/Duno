package io.duno.server.developer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupArtifactStorageServiceTest {
    @TempDir Path root;
    private final BackupArtifactService artifacts = mock(BackupArtifactService.class);

    @AfterEach void clear() {
        org.mockito.Mockito.clearInvocations(artifacts);
    }

    @Test void storesFileAndRegistersComputedManifest() throws Exception {
        BackupArtifactService.BackupArtifact expected = mock(BackupArtifactService.BackupArtifact.class);
        when(artifacts.register(anyString(), anyString(), anyLong(), anyString())).thenReturn(expected);
        BackupArtifactStorageService service = new BackupArtifactStorageService(artifacts, root.toString(), 1024);
        MockMultipartFile upload = new MockMultipartFile("file", "backup.dump",
                "application/octet-stream", "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertSame(expected, service.upload(upload, "FULL"));
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(artifacts).register(captor.capture(), eq("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), eq(3L), eq("FULL"));
        assertTrue(captor.getValue().startsWith("local://"));
        assertEquals(1, Files.list(root).count());
        try (var files = Files.list(root)) { assertEquals("abc", Files.readString(files.findFirst().orElseThrow())); }
    }

    @Test void rejectsUploadLargerThanConfiguredLimitAndLeavesNoFiles() throws Exception {
        BackupArtifactStorageService service = new BackupArtifactStorageService(artifacts, root.toString(), 2);
        MockMultipartFile upload = new MockMultipartFile("file", "backup.dump",
                "application/octet-stream", new byte[]{1, 2, 3});
        assertThrows(IllegalArgumentException.class, () -> service.upload(upload, "FULL"));
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
        verifyNoInteractions(artifacts);
    }

    @Test void removesStoredFileWhenManifestRegistrationFails() throws Exception {
        when(artifacts.register(anyString(), anyString(), anyLong(), anyString()))
                .thenThrow(new IllegalArgumentException("invalid backup kind"));
        BackupArtifactStorageService service = new BackupArtifactStorageService(artifacts, root.toString(), 1024);
        MockMultipartFile upload = new MockMultipartFile("file", "backup.dump",
                "application/octet-stream", new byte[]{1, 2, 3});
        assertThrows(IllegalArgumentException.class, () -> service.upload(upload, "UNKNOWN"));
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
    }
}