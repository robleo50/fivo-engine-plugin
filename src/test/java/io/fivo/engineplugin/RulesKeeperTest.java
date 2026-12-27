/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;

/** The rule sets are signed by Node (tools/sign-test-rules.mjs) with a key made for this run. */
class RulesKeeperTest {
    @TempDir
    File dir;
    final AtomicLong clock = new AtomicLong(1798761600000L);
    final File keys = new File(System.getProperty("fivo.testkeys", "/testkeys"));

    @Test
    void everyRefusalReasonAndTheSetsFivoSigned() throws Exception {
        RecordStore records = new RecordStore(dir, 1000, 30, clock::get);
        records.open();
        records.start();
        File key = new File(dir, "fivo-public-key.txt");
        RulesKeeper keeper = new RulesKeeper(dir, new File[] { key }, () -> "server-test-1", records, clock::get);
        JsonNode cases = Chain.JSON.readTree(Files.readAllBytes(new File(keys, "cases.json").toPath()));
        String good = null;
        for (JsonNode c : cases) {
            if (c.path("accepted").asBoolean() && good == null) {
                good = c.path("body").asText();
            }
        }
        // without the public key file nothing is accepted, and the answer says so
        RulesKeeper.Answer none = keeper.submit(good);
        assertEquals("no_key", none.reason);
        assertEquals("{\"accepted\":false,\"reason\":\"no_key\"}", none.json());
        assertNull(keeper.current());
        assertEquals("null", keeper.statusJson());

        Files.copy(new File(keys, "public-key-raw.txt").toPath(), key.toPath());
        Set<String> reasons = new HashSet<String>();
        int sent = 1;
        for (JsonNode c : cases) {
            RulesKeeper.Answer a = keeper.submit(c.path("body").asText());
            sent++;
            assertEquals(c.path("accepted").asBoolean(), a.accepted, c.path("name").asText());
            if (a.accepted) {
                assertEquals(c.path("version").asLong(), a.version.longValue(), c.path("name").asText());
                assertEquals("{\"accepted\":true,\"version\":" + a.version + "}", a.json());
            } else {
                assertEquals(c.path("reason").asText(), a.reason, c.path("name").asText());
                reasons.add(a.reason);
            }
        }
        for (String r : new String[] { "bad_request", "bad_signature", "wrong_server", "bad_mode", "bad_format", "too_large", "old_version" }) {
            assertTrue(reasons.contains(r), r);
        }
        assertEquals(3, keeper.current().version);
        assertEquals("{\"version\":3,\"received_at\":" + clock.get() + "}", keeper.statusJson());
        assertTrue(keeper.current().on("outside_no_tls"));
        assertTrue(!keeper.current().on("retention_short"));

        // every answer left a record, and no record holds a part of a rule set
        assertTrue(records.drain(5000));
        List<JsonNode> lines = Chain.all(records);
        assertEquals(sent, lines.size());
        for (JsonNode l : lines) {
            assertEquals("rules", l.path("k").asText());
        }
        assertEquals("no_key", lines.get(0).path("reason").asText());
        assertTrue(lines.get(sent - 2).path("accepted").asBoolean());
        assertEquals(3, lines.get(sent - 2).path("version").asLong());
        assertTrue(!records.recordsJson(0, 500).contains("partner.example"));

        // a restart: the stored set is checked again, here with the key as a PEM file
        assertTrue(key.delete());
        Files.copy(new File(keys, "public-key.pem").toPath(), key.toPath());
        RulesKeeper again = new RulesKeeper(dir, new File[] { key }, () -> "server-test-1", records, clock::get);
        again.load();
        assertNotNull(again.current());
        assertEquals(3, again.current().version);
        assertEquals("old_version", again.submit(good).reason);

        // a stored set someone changed on the engine's server does not count after a restart
        File stored = new File(dir, "rules.json");
        String text = new String(Files.readAllBytes(stored.toPath()), StandardCharsets.UTF_8);
        Files.write(stored.toPath(), text.replace("partner.example", "other.example").getBytes(StandardCharsets.UTF_8));
        RulesKeeper third = new RulesKeeper(dir, new File[] { key }, () -> "server-test-1", records, clock::get);
        third.load();
        assertNull(third.current());
        assertTrue(records.drain(5000));
        List<JsonNode> after = Chain.all(records);
        assertEquals("stored_bad_signature", after.get(after.size() - 1).path("reason").asText());
        records.stop();
    }
}
