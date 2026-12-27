/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;

class RecordStoreTest {
    static final long DAY = 86400000L;
    @TempDir
    File dir;
    final AtomicLong clock = new AtomicLong(1798761600000L);

    RecordStore store(int capacity, int keepDays) {
        RecordStore s = new RecordStore(dir, capacity, keepDays, clock::get);
        s.open();
        s.start();
        return s;
    }

    static void put(RecordStore s, int value) {
        s.offer("event", "event", () -> "\"user\":" + value + ",\"action\":\"login\",\"ok\":true,\"channel\":null");
    }

    @Test
    void numbersAndHashesChain() throws Exception {
        RecordStore s = store(100, 30);
        for (int i = 0; i < 5; i++) {
            put(s, i);
        }
        assertTrue(s.drain(5000));
        List<JsonNode> lines = Chain.all(s);
        assertEquals(5, lines.size());
        assertEquals("event", lines.get(0).path("k").asText());
        assertEquals(clock.get(), lines.get(0).path("t").asLong());
        assertEquals(5, s.last());
        assertEquals(1, s.first());
        // a page: after 2, two entries, checked against the hash of entry 2
        JsonNode all = Chain.JSON.readTree(s.recordsJson(0, 500));
        String hash2 = all.path("records").get(1).path("hash").asText();
        String page = s.recordsJson(2, 2);
        assertEquals(2, Chain.check(page, 2, hash2).size());
        assertEquals(5, Chain.JSON.readTree(page).path("last").asLong());
        assertEquals(s.lastHash(), Chain.JSON.readTree(page).path("last_hash").asText());
        // a read deletes nothing
        assertEquals(5, Chain.all(s).size());
        s.stop();
    }

    @Test
    void restartGoesOnAndATornLastLineIsCutAndCounted() throws Exception {
        RecordStore s = store(100, 30);
        for (int i = 0; i < 3; i++) {
            put(s, i);
        }
        assertTrue(s.drain(5000));
        String chain = s.chainId();
        s.stop();
        File day = new File(new File(dir, "records"), RecordStore.day(clock.get()) + ".jsonl");
        try (FileOutputStream out = new FileOutputStream(day, true)) {
            out.write("0000aaaa {\"n\":4,\"t\":1,\"k\":\"sa".getBytes(StandardCharsets.UTF_8)); // the engine stopped here
        }
        RecordStore again = store(100, 30);
        assertEquals(chain, again.chainId());
        assertEquals(3, again.last());
        assertEquals(1, again.lost());
        put(again, 9);
        assertTrue(again.drain(5000));
        List<JsonNode> lines = Chain.all(again);
        assertEquals(5, lines.size());
        assertEquals("lost", lines.get(3).path("k").asText());
        assertEquals(1, lines.get(3).path("count").asLong());
        assertEquals(9, lines.get(4).path("user").asInt());
        assertFalse(new String(Files.readAllBytes(day.toPath()), StandardCharsets.UTF_8).contains("0000aaaa"));
        again.stop();
        // a plain restart: no loss, the numbers go on
        RecordStore third = store(100, 30);
        put(third, 1);
        assertTrue(third.drain(5000));
        assertEquals(6, Chain.all(third).size());
        assertEquals(1, third.lost());
        third.stop();
    }

    @Test
    void pruneKeepsTheChainGoing() throws Exception {
        RecordStore s = store(100, 1);
        for (int i = 0; i < 3; i++) {
            put(s, i);
        }
        assertTrue(s.drain(5000));
        String hash3 = s.lastHash();
        clock.addAndGet(2 * DAY);
        put(s, 3);
        put(s, 4);
        assertTrue(s.drain(5000));
        s.prune(); // the writer may have pruned already: it does so by itself
        assertEquals(1, new File(dir, "records").list().length);
        assertEquals(4, s.first());
        assertEquals(6, s.last());
        put(s, 5);
        assertTrue(s.drain(5000));
        // two events and the entry that says the first day went, in the chain like any other
        List<JsonNode> lines = Chain.check(s.recordsJson(0, 500), 3, hash3);
        assertEquals(4, lines.size());
        int found = 0;
        for (JsonNode l : lines) {
            if ("pruned".equals(l.path("k").asText())) {
                found++;
                assertEquals(3, l.path("last").asLong());
                assertEquals(hash3, l.path("hash").asText());
                assertEquals("days", l.path("reason").asText());
            }
        }
        assertEquals(1, found);
        s.stop();
        // every day pruned, then a restart: the next number and the chain still follow
        clock.addAndGet(5 * DAY);
        RecordStore again = store(100, 1);
        String hash7 = again.lastHash();
        assertEquals(7, again.last());
        again.prune();
        put(again, 6);
        assertTrue(again.drain(5000));
        again.prune();
        assertEquals(8, again.first());
        List<JsonNode> after = Chain.check(again.recordsJson(0, 500), 7, hash7);
        assertEquals(2, after.size());
        assertEquals(7, after.get(0).path("last").asLong());
        assertEquals(hash7, after.get(0).path("hash").asText());
        again.stop();
        RecordStore third = store(100, 1);
        assertEquals(9, third.last());
        third.stop();
    }

    @Test
    void anUnwritableFolderLosesAndCountsAndNeverBlocks() throws Exception {
        // a file where the record folder should be: nothing can be written, as on a full disk
        File blocker = new File(dir, "records");
        Files.write(blocker.toPath(), new byte[] { 1 });
        RecordStore s = store(100, 30);
        long before = System.nanoTime();
        for (int i = 0; i < 3; i++) {
            put(s, i);
        }
        assertTrue(System.nanoTime() - before < 1000000000L, "offer returns at once");
        assertTrue(s.drain(5000));
        assertEquals(0, s.last());
        assertEquals(3, s.lost());
        assertTrue(blocker.delete());
        put(s, 7);
        assertTrue(s.drain(5000));
        List<JsonNode> lines = Chain.all(s);
        assertEquals(2, lines.size());
        assertEquals("lost", lines.get(0).path("k").asText());
        assertEquals(3, lines.get(0).path("count").asLong());
        assertEquals(7, lines.get(1).path("user").asInt());
        assertEquals(3, s.lost());
        s.stop();
    }

    @Test
    void aFullQueueDropsAndCounts() throws Exception {
        RecordStore s = new RecordStore(dir, 1, 30, clock::get);
        s.open();
        put(s, 0);
        put(s, 1);
        put(s, 2);
        assertEquals(2, s.lost());
        s.start();
        assertTrue(s.drain(5000));
        List<JsonNode> lines = Chain.all(s);
        assertEquals(2, lines.size());
        assertEquals("lost", lines.get(0).path("k").asText());
        assertEquals(2, lines.get(0).path("count").asLong());
        s.stop();
    }

    @Test
    void twoThreadsWrite() throws Exception {
        final RecordStore s = store(5000, 30);
        Runnable r = () -> {
            for (int i = 0; i < 1000; i++) {
                put(s, i);
            }
        };
        Thread a = new Thread(r);
        Thread b = new Thread(r);
        a.start();
        b.start();
        a.join();
        b.join();
        assertTrue(s.drain(10000));
        assertEquals(2000, s.last());
        assertEquals(0, s.lost());
        long after = 0;
        String previous = Chain.genesis(s.chainId());
        while (after < 2000) {
            String page = s.recordsJson(after, 500);
            assertEquals(500, Chain.check(page, after, previous).size());
            previous = Chain.JSON.readTree(page).path("records").get(499).path("hash").asText();
            after += 500;
        }
        s.stop();
    }

    @Test
    void aMakerThatFailsLeavesAGuardError() throws Exception {
        RecordStore s = store(100, 30);
        s.offer("save", "save_check", () -> {
            throw new IllegalStateException("made-up text that must not be recorded");
        });
        assertTrue(s.drain(5000));
        JsonNode line = Chain.all(s).get(0);
        assertEquals("guard_error", line.path("k").asText());
        assertEquals("save_check", line.path("hook").asText());
        assertEquals("java.lang.IllegalStateException", line.path("error").asText());
        assertFalse(s.recordsJson(0, 10).contains("made-up text"));
        s.stop();
    }
}
