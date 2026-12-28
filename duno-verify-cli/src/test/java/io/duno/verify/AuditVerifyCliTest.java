package io.duno.verify;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class AuditVerifyCliTest {
    @Test
    void sha256MatchesPublishedKnownAnswerVector() throws Exception {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                AuditVerifyCli.sha256("abc"));
    }

    @Test
    void sha256UsesUtf8Bytes() throws Exception {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                AuditVerifyCli.sha256(""));
    }

    @Test
    void parsesUrlAndCheckpointOptions() {
        var options = AuditVerifyCli.parseOptions(new String[]{"--url", "jdbc:postgresql://localhost/duno",
                "--checkpoint-out", "/tmp/audit.chk"});
        assertEquals("jdbc:postgresql://localhost/duno", options.url());
        assertEquals("/tmp/audit.chk", options.checkpointOut());
        assertNull(options.checkpoint());
    }

    @Test
    void rejectsUnknownDuplicateMissingAndConflictingOptions() {
        assertThrows(IllegalArgumentException.class, () -> AuditVerifyCli.parseOptions(new String[]{"--url", "jdbc:postgresql://localhost/db", "--debug", "true"}));
        assertThrows(IllegalArgumentException.class, () -> AuditVerifyCli.parseOptions(new String[]{"--url", "jdbc:postgresql://localhost/db", "--url", "jdbc:postgresql://localhost/other"}));
        assertThrows(IllegalArgumentException.class, () -> AuditVerifyCli.parseOptions(new String[]{"--url"}));
        assertThrows(IllegalArgumentException.class, () -> AuditVerifyCli.parseOptions(new String[]{"--url", "jdbc:postgresql://localhost/db", "--checkpoint-out", "a", "--checkpoint", "b"}));
    }

    @Test
    void rejectsNonPostgresUrl() {
        assertThrows(IllegalArgumentException.class, () -> AuditVerifyCli.parseOptions(new String[]{"--url", "jdbc:mysql://localhost/db"}));
    }
}
