/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * The shared cases of vectors/encryption.json. Fivo's own check runs the same file
 * (packages/domain/test/engine-plugin-vectors.test.ts) and must give {@code fivo_tls}.
 */
class VectorsTest {
    static Boolean value(JsonNode n) {
        return n.isNull() ? null : Boolean.valueOf(n.asBoolean());
    }

    @Test
    void encryptionVectors() throws Exception {
        JsonNode cases = Chain.JSON.readTree(new File(System.getProperty("fivo.vectors", "vectors"), "encryption.json"));
        assertTrue(cases.size() >= 20);
        for (JsonNode c : cases) {
            String name = c.path("name").asText();
            Map<String, Object> props = Chain.JSON.convertValue(c.path("properties"), new TypeReference<HashMap<String, Object>>() {
            });
            assertEquals(value(c.path("fivo_tls")), Encryption.fivoTls(props), "Fivo's rule: " + name);
            assertEquals(value(c.path("plugin_tls")), Encryption.pluginTls(c.path("transport").asText(), props), "the plugin's rule: " + name);
            boolean differs = !String.valueOf(value(c.path("fivo_tls"))).equals(String.valueOf(value(c.path("plugin_tls"))));
            assertEquals(differs, c.hasNonNull("difference"), "a difference is written down: " + name);
        }
    }
}
