package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BackupArchiveInspectionServiceTest {
    @TempDir Path root;

    @Test
    void countsOnlyArchiveEntriesAndIgnoresPgRestoreComments() throws Exception {
        Path listing = root.resolve("archive.list");
        Files.writeString(listing, "; Archive created at 2026-12-28\n;     dbname: duno\n; TOC Entries: 2\n12; 0 0 TABLE public users duno\n13; 0 0 TABLE DATA public users duno\n");
        assertEquals(2, BackupArchiveInspectionService.countArchiveEntries(listing));
    }

    @Test
    void rejectsEmptyOrCommentOnlyArchiveListing() throws Exception {
        Path listing = root.resolve("archive.list");
        Files.writeString(listing, "; Archive created at 2026-12-28\n; TOC Entries: 0\n");
        assertEquals(0, BackupArchiveInspectionService.countArchiveEntries(listing));
    }
}
