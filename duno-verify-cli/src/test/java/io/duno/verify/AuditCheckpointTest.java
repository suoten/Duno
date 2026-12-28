package io.duno.verify;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class AuditCheckpointTest {
    private static final String HASH = "a".repeat(64);
    private static final String VALID = "format=DUNO_AUDIT_CHECKPOINT_V1\n"
            + "chain_position=12\nhead_hash=" + HASH + "\ncreated_at=2026-12-28T02:00:00Z\n";

    @Test
    void parsesAndSerializesVersionedCheckpoint() {
        AuditCheckpoint checkpoint = AuditCheckpoint.parse(VALID);
        assertEquals(12, checkpoint.chainPosition());
        assertEquals(HASH, checkpoint.headHash());
        assertEquals(Instant.parse("2026-12-28T02:00:00Z"), checkpoint.createdAt());
        assertEquals(VALID, checkpoint.serialize());
    }

    @Test
    void rejectsDuplicateUnknownAndMissingFields() {
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse(VALID + "head_hash=" + HASH));
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse(VALID + "extra=x\n"));
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse("format=DUNO_AUDIT_CHECKPOINT_V1\n"));
    }

    @Test
    void rejectsInvalidPositionHashTimestampAndVersion() {
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse(VALID.replace("12", "-1")));
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse(VALID.replace(HASH, "ABC")));
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse(VALID.replace("2026-12-28T02:00:00Z", "yesterday")));
        assertThrows(IllegalArgumentException.class, () -> AuditCheckpoint.parse(VALID.replace(AuditCheckpoint.FORMAT, "OTHER")));
    }

    @Test
    void supportsEmptyChainGenesisCheckpoint() {
        AuditCheckpoint checkpoint = new AuditCheckpoint(0, "0".repeat(64), Instant.EPOCH);
        assertEquals(checkpoint, AuditCheckpoint.parse(checkpoint.serialize()));
    }
}
