package io.duno.verify;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Versioned, strict text representation of an externally retained audit-chain head. */
record AuditCheckpoint(long chainPosition, String headHash, Instant createdAt) {
    static final String FORMAT = "DUNO_AUDIT_CHECKPOINT_V1";
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    AuditCheckpoint {
        if (chainPosition < 0) throw new IllegalArgumentException("CHECKPOINT_INVALID_POSITION");
        if (chainPosition == 0 && !"0".repeat(64).equals(headHash)) {
            throw new IllegalArgumentException("CHECKPOINT_INVALID_GENESIS_HASH");
        }
        if (headHash == null || !HASH.matcher(headHash).matches()) {
            throw new IllegalArgumentException("CHECKPOINT_INVALID_HASH");
        }
        if (createdAt == null) throw new IllegalArgumentException("CHECKPOINT_INVALID_TIMESTAMP");
    }

    static AuditCheckpoint parse(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("CHECKPOINT_EMPTY");
        Map<String, String> fields = new LinkedHashMap<>();
        String[] lines = text.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (line.isBlank()) {
                if (index == lines.length - 1) continue;
                throw new IllegalArgumentException("CHECKPOINT_BLANK_LINE");
            }
            int separator = line.indexOf('=');
            if (separator <= 0 || separator == line.length() - 1) {
                throw new IllegalArgumentException("CHECKPOINT_MALFORMED_FIELD");
            }
            String key = line.substring(0, separator);
            String value = line.substring(separator + 1);
            if (!key.equals("format") && !key.equals("chain_position")
                    && !key.equals("head_hash") && !key.equals("created_at")) {
                throw new IllegalArgumentException("CHECKPOINT_UNKNOWN_FIELD");
            }
            if (fields.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("CHECKPOINT_DUPLICATE_FIELD");
            }
        }
        if (fields.size() != 4 || !FORMAT.equals(fields.get("format"))) {
            throw new IllegalArgumentException("CHECKPOINT_FORMAT_OR_FIELDS_INVALID");
        }
        try {
            long position = Long.parseLong(fields.get("chain_position"));
            Instant createdAt = Instant.parse(fields.get("created_at"));
            return new AuditCheckpoint(position, fields.get("head_hash"), createdAt);
        } catch (RuntimeException invalid) {
            if (invalid instanceof IllegalArgumentException
                    && invalid.getMessage() != null && invalid.getMessage().startsWith("CHECKPOINT_")) {
                throw invalid;
            }
            throw new IllegalArgumentException("CHECKPOINT_INVALID_VALUE", invalid);
        }
    }

    String serialize() {
        return "format=" + FORMAT + "\n"
                + "chain_position=" + chainPosition + "\n"
                + "head_hash=" + headHash + "\n"
                + "created_at=" + createdAt + "\n";
    }
}
