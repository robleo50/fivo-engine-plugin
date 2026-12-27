/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Test helper: reads an answer of GET /records and checks numbers and hashes by the contract. */
final class Chain {
    static final ObjectMapper JSON = new ObjectMapper();

    static String genesis(String chainId) {
        return Text.sha256Hex("fivo.record.v1\n" + chainId);
    }

    /** Checks the entries against the hash before them; returns the parsed lines. */
    static List<JsonNode> check(String answer, long after, String previousHash) throws Exception {
        JsonNode root = JSON.readTree(answer);
        List<JsonNode> lines = new ArrayList<JsonNode>();
        long n = after;
        String previous = previousHash;
        for (JsonNode r : root.path("records")) {
            String line = r.path("line").asText();
            JsonNode parsed = JSON.readTree(line);
            assertEquals(++n, parsed.path("n").asLong(), "numbers without a gap");
            assertEquals(Text.sha256Hex(previous + "\n" + line), r.path("hash").asText(), "hash of entry " + n);
            previous = r.path("hash").asText();
            lines.add(parsed);
        }
        return lines;
    }

    static List<JsonNode> all(RecordStore s) throws Exception {
        return check(s.recordsJson(0, 500), 0, genesis(s.chainId()));
    }
}
