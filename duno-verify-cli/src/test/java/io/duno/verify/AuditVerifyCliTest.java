package io.duno.verify;

import org.junit.jupiter.api.Test;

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
    void acceptsSingleUrlOption() {
        assertEquals("jdbc:postgresql://localhost:5432/duno",
                AuditVerifyCli.option(new String[]{"--url", "jdbc:postgresql://localhost:5432/duno"}, "--url"));
    }

    @Test
    void rejectsMissingOrDuplicateUrlOption() {
        assertNull(AuditVerifyCli.option(new String[]{"--url"}, "--url"));
        assertNull(AuditVerifyCli.option(new String[]{"--url", "jdbc:postgresql://localhost/db", "--url",
                "jdbc:postgresql://localhost/other"}, "--url"));
    }

    @Test
    void rejectsUnknownAndExtraArgumentsBeforeConnecting() {
        assertTrue(AuditVerifyCli.hasUnknownOrDuplicateOptions(new String[]{"--url", "jdbc:postgresql://localhost/db", "--debug"}));
        assertTrue(AuditVerifyCli.hasUnknownOrDuplicateOptions(new String[]{"--url", "jdbc:postgresql://localhost/db", "unexpected"}));
        assertFalse(AuditVerifyCli.hasUnknownOrDuplicateOptions(new String[]{"--url", "jdbc:postgresql://localhost/db"}));
    }
}
