/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;

class FivoCoreTest {
    static final String CH = "11111111-1111-4111-8111-111111111111";
    static final String TARGET = "33333333-3333-4333-8333-333333333333";
    @TempDir
    File dir;
    boolean holds = true;

    FivoCore core() {
        return new FivoCore(dir, new File(dir, "ext"), new FivoCore.Engine() {
            public String serverId() {
                return "server-test-1";
            }

            public String version() {
                return "4.5.2";
            }

            public boolean holdsChannelController() {
                return holds;
            }

            public boolean holdsEngineController() {
                return holds;
            }

            public boolean channelExists(String id) {
                return TARGET.equals(id);
            }
        }, System::currentTimeMillis);
    }

    static Guard.Input input() {
        Guard.Input in = new Guard.Input();
        in.channelId = CH;
        Guard.Connector c = new Guard.Connector();
        c.number = 1;
        c.transport = "Channel Writer";
        c.properties = new HashMap<String, Object>();
        c.properties.put("channelId", "44444444-4444-4444-8444-444444444444");
        c.properties.put("channelTemplate", "x");
        in.connectors.add(c);
        return in;
    }

    @Test
    void theFiveAnswersAndTheRecords() throws Exception {
        FivoCore core = core();
        core.start();
        JsonNode status = Chain.JSON.readTree(core.statusJson());
        assertEquals(Arrays.asList("format", "plugin_version", "engine_version", "server_id", "guard", "lineage", "lineage_lost", "rules", "record", "started_at"), names(status));
        assertEquals(0, status.path("lineage_lost").asLong());
        assertEquals(Arrays.asList("chain_id", "first", "last", "last_hash", "lost"), names(status.path("record")));
        assertEquals(1, status.path("format").asInt());
        assertEquals("watch", status.path("guard").asText());
        assertEquals("on", status.path("lineage").asText());
        assertTrue(status.path("rules").isNull());

        // without rules a save is recorded with no hit; with rules the broken route is one
        core.saved(CH, Integer.valueOf(4), false, 2, true, FivoCoreTest::input);
        String keysDir = System.getProperty("fivo.testkeys", "/testkeys");
        new File(dir, "fivo").mkdirs();
        Files.copy(new File(keysDir, "public-key-raw.txt").toPath(), new File(dir, "fivo/fivo-public-key.txt").toPath());
        String good = null;
        for (JsonNode c : Chain.JSON.readTree(Files.readAllBytes(new File(keysDir, "cases.json").toPath()))) {
            if (c.path("accepted").asBoolean() && good == null) {
                good = c.path("body").asText();
            }
        }
        assertEquals(400, core.rules("{}").status);
        FivoCore.Answer accepted = core.rules(good);
        assertEquals(200, accepted.status);
        assertEquals("{\"accepted\":true,\"version\":1}", accepted.body);
        core.saved(CH, null, true, 3, false, FivoCoreTest::input);
        core.deployed(Arrays.asList(CH, TARGET), Integer.valueOf(4), false);
        core.deployed(Arrays.asList(CH), null, false);
        core.event("Login", false, null, null);
        core.event("Login", true, Integer.valueOf(4), null);
        core.event("Some event the plugin does not copy", true, Integer.valueOf(4), null);
        core.event("Set server settings", true, Integer.valueOf(4), "not-an-id made-up text");
        assertTrue(core.records.drain(5000));

        List<JsonNode> lines = Chain.all(core.records);
        String[] kinds = { "start", "save", "rules", "rules", "save", "deploy", "deploy", "deploy", "event", "event", "event" };
        assertEquals(kinds.length, lines.size());
        for (int i = 0; i < kinds.length; i++) {
            assertEquals(kinds[i], lines.get(i).path("k").asText(), "entry " + (i + 1));
        }
        assertEquals(Arrays.asList("n", "t", "k", "plugin", "engine", "guard", "lineage"), names(lines.get(0)));
        assertEquals(Arrays.asList("n", "t", "k", "user", "system", "channel", "revision", "new", "hits"), names(lines.get(1)));
        assertEquals("[]", lines.get(1).path("hits").toString());
        assertEquals(4, lines.get(1).path("user").asInt());
        assertTrue(lines.get(1).path("new").asBoolean());
        assertEquals(Arrays.asList("n", "t", "k", "version", "accepted", "reason"), names(lines.get(2)));
        assertEquals("[{\"code\":\"broken_route\",\"connector\":1}]", lines.get(4).path("hits").toString());
        assertTrue(lines.get(4).path("user").isNull());
        assertTrue(lines.get(4).path("system").asBoolean());
        assertEquals(3, lines.get(4).path("revision").asInt());
        assertEquals(Arrays.asList("n", "t", "k", "user", "system", "channel"), names(lines.get(5)));
        assertEquals(TARGET, lines.get(6).path("channel").asText());
        assertEquals(Arrays.asList("n", "t", "k", "user", "action", "ok", "channel"), names(lines.get(8)));
        assertEquals("login", lines.get(8).path("action").asText());
        assertFalse(lines.get(8).path("ok").asBoolean());
        assertEquals("settings_change", lines.get(10).path("action").asText());
        assertTrue(lines.get(10).path("channel").isNull());

        // paging, and what is not a page
        assertEquals(200, core.records("3", "2").status);
        assertEquals(2, Chain.JSON.readTree(core.records("3", "2").body).path("records").size());
        assertEquals(200, core.records(null, null).status);
        for (String[] bad : new String[][] { { "0", "0" }, { "0", "501" }, { "-1", "5" }, { "x", "5" }, { "0", "1.5" } }) {
            assertEquals(400, core.records(bad[0], bad[1]).status);
        }

        // lineage
        long t = System.nanoTime();
        core.handoff(LineageStore.SCRIPT, CH, Long.valueOf(5), TARGET, Long.valueOf(9), t);
        core.handoff(LineageStore.OTHER, "a made-up name", Long.valueOf(1), TARGET, Long.valueOf(10), t);
        core.handoff(LineageStore.WRITER, CH, Long.valueOf(6), TARGET, null, t);
        assertTrue(core.lineage.drain(5000));
        JsonNode next = Chain.JSON.readTree(core.lineage(true, CH, "5", null).body);
        assertEquals(1, next.path("hops").size());
        assertEquals(Arrays.asList("source_channel_id", "source_message_id", "target_channel_id", "target_message_id", "at", "kind"), names(next.path("hops").get(0)));
        assertEquals(9, next.path("hops").get(0).path("target_message_id").asLong());
        JsonNode previous = Chain.JSON.readTree(core.lineage(false, TARGET, "10", "200").body);
        assertTrue(previous.path("hops").get(0).path("source_channel_id").isNull());
        assertEquals(400, core.lineage(true, "not-an-id", "5", null).status);
        assertEquals(400, core.lineage(true, CH, null, null).status);
        assertEquals(400, core.lineage(true, CH, "5", "201").status);
        assertEquals(3, core.handoffs.get());
        assertTrue(core.countersJson().contains("\"handoffs\":3"));
        core.stop();
    }

    @Test
    void theSwitchFileAndAFailingHook() throws Exception {
        File sw = new File(dir, "fivo.properties");
        holds = false;
        FivoCore core = core();
        core.start();
        assertEquals("taken", Chain.JSON.readTree(core.statusJson()).path("guard").asText());
        assertEquals("taken", Chain.JSON.readTree(core.statusJson()).path("lineage").asText());
        holds = true;
        Files.write(sw.toPath(), "enabled=false\n".getBytes(StandardCharsets.UTF_8));
        awaitSwitch(core, false);
        assertFalse(core.enabled());
        assertEquals("off", Chain.JSON.readTree(core.statusJson()).path("guard").asText());
        assertEquals("off", Chain.JSON.readTree(core.statusJson()).path("lineage").asText());
        core.saved(CH, Integer.valueOf(4), false, 2, true, FivoCoreTest::input);
        core.deployed(Arrays.asList(CH), null, true);
        core.event("Login", true, Integer.valueOf(4), null);
        core.handoff(LineageStore.WRITER, CH, Long.valueOf(5), TARGET, Long.valueOf(9), System.nanoTime());
        Thread.sleep(1100);
        // in one step, so that no read sees half of the file
        File next = new File(dir, "fivo.properties.next");
        Files.write(next.toPath(), "enabled=true\ntest.fault.save_check=exception\ntest.fault.deploy=error\n".getBytes(StandardCharsets.UTF_8));
        Files.move(next.toPath(), sw.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        awaitSwitch(core, true);
        assertTrue(core.enabled());
        core.saved(CH, Integer.valueOf(4), false, 2, true, FivoCoreTest::input);
        try {
            core.deployed(Arrays.asList(CH), null, true);
        } catch (Throwable t) {
            core.hookError("deploy", t);
            core.hookError("deploy", t); // a second one within the minute is counted, not recorded
        }
        assertTrue(core.records.drain(5000));
        assertTrue(core.lineage.drain(5000));
        List<JsonNode> lines = Chain.all(core.records);
        String[] kinds = { "start", "switch", "switch", "guard_error", "guard_error" };
        assertEquals(kinds.length, lines.size());
        for (int i = 0; i < kinds.length; i++) {
            assertEquals(kinds[i], lines.get(i).path("k").asText(), "entry " + (i + 1));
        }
        assertEquals("taken", lines.get(0).path("guard").asText());
        assertFalse(lines.get(1).path("on").asBoolean());
        assertTrue(lines.get(2).path("on").asBoolean());
        assertEquals("save", lines.get(3).path("hook").asText());
        assertEquals("deploy", lines.get(4).path("hook").asText());
        assertEquals("java.lang.LinkageError", lines.get(4).path("error").asText());
        assertEquals(2, core.hookErrors.get());
        assertEquals(0, core.lineage.find(true, java.util.UUID.fromString(CH), 5, 10, 2000).hops.size());
        assertNull(FivoCore.action("Update channel"));
        // reading one attachment is recorded as reading a message is; names only
        assertEquals("attachment_view", FivoCore.action("Get attachment"));
        assertEquals("attachment_export", FivoCore.action("Export Attachment"));
        assertEquals("message_export", FivoCore.action("Successfully exported messages"));
        assertNull(FivoCore.action("Get search results count"));
        core.stop();
    }

    /** The file is read at most once a second, by the plugin's own thread too: wait for it. */
    static void awaitSwitch(FivoCore core, boolean on) throws InterruptedException {
        for (int i = 0; i < 40 && core.enabled() != on; i++) {
            core.checkSwitch();
            Thread.sleep(100);
        }
    }

    static List<String> names(JsonNode n) {
        List<String> out = new java.util.ArrayList<String>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }
}
