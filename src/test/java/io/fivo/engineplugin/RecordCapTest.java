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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;

/** The forced writes, the size cap, the reserve, the queue's room and the {@code pruned} entry. */
class RecordCapTest {
    static final long DAY = 86400000L;
    @TempDir
    File dir;
    final AtomicLong clock = new AtomicLong(1798761600000L);

    /** Not started: the test is the writer, so every step happens when the test says. */
    RecordStore quiet(long cap, long reserve) {
        RecordStore s = new RecordStore(dir, 100, 30, cap, reserve, clock::get);
        s.open();
        return s;
    }

    static final String EVENT = "\"user\":1,\"action\":\"message_view\",\"ok\":true,\"channel\":null";

    static void event(RecordStore s) {
        s.write(s.pending("event", EVENT));
    }

    static void change(RecordStore s) {
        s.write(s.pending("switch", "\"on\":true"));
    }

    /** Every entry held, page by page, each checked against the hash before it. */
    static List<JsonNode> held(RecordStore s) throws Exception {
        List<JsonNode> all = new ArrayList<JsonNode>();
        long after = s.first() - 1;
        String previous = null;
        for (;;) {
            JsonNode page = Chain.JSON.readTree(s.recordsJson(after, 500));
            JsonNode records = page.path("records");
            if (records.size() == 0) {
                return all;
            }
            for (JsonNode r : records) {
                String line = r.path("line").asText();
                JsonNode parsed = Chain.JSON.readTree(line);
                assertEquals(++after, parsed.path("n").asLong(), "numbers without a gap");
                if (previous != null) {
                    assertEquals(Text.sha256Hex(previous + "\n" + line), r.path("hash").asText(), "hash of entry " + after);
                }
                previous = r.path("hash").asText();
                all.add(parsed);
            }
        }
    }

    static List<String> kinds(List<JsonNode> lines) {
        List<String> kinds = new ArrayList<String>();
        for (JsonNode l : lines) {
            kinds.add(l.path("k").asText());
        }
        return kinds;
    }

    File dayFile(long at) {
        return new File(new File(dir, "records"), RecordStore.day(at) + ".jsonl");
    }

    @Test
    void theRecordIsForcedOnceASecondAndNotOnceAnEntry() throws Exception {
        RecordStore s = quiet(1 << 30, 1 << 20);
        long t0 = clock.get();
        for (int i = 0; i < 50; i++) {
            event(s);
            assertFalse(s.forceIfDue(clock.addAndGet(10)));
        }
        assertEquals(0, s.forces(), "50 entries in half a second: no forced write yet");
        assertFalse(s.forceIfDue(t0 + 999));
        assertTrue(s.forceIfDue(t0 + 1000), "a second after the first unforced entry");
        assertEquals(1, s.forces());
        assertFalse(s.forceIfDue(t0 + 5000), "nothing new: nothing to force");
        // the second counts from the oldest unforced entry, not from the newest
        clock.set(t0 + 6000);
        event(s);
        clock.set(t0 + 6900);
        event(s);
        assertFalse(s.forceIfDue(t0 + 6999));
        assertTrue(s.forceIfDue(t0 + 7000));
        assertEquals(2, s.forces());
        // a day change forces the old day's file before it is closed
        event(s);
        clock.addAndGet(DAY);
        event(s);
        assertEquals(3, s.forces());
        // before a prune
        s.prune();
        assertEquals(4, s.forces());
        // a clock set back forces at once
        event(s);
        assertTrue(s.forceIfDue(clock.get() - 5000));
        // at stop
        long before = s.forces();
        s.start();
        s.offer("event", "event", () -> EVENT);
        assertTrue(s.drain(5000));
        s.offer("event", "event", () -> EVENT);
        s.stop();
        assertTrue(s.forces() > before);
        assertEquals(s.last(), held(s).size());
    }

    @Test
    void anAnswerNeverNamesAnEntryThatIsNotOnTheDisk() throws Exception {
        RecordStore s = quiet(1 << 30, 1 << 20);
        for (int i = 0; i < 3; i++) {
            event(s);
        }
        assertEquals(0, s.forces());
        assertEquals(0, s.safeLast(), "written, not forced: no answer may name it yet");
        // an answer forces first, once, and then names what it forced
        JsonNode page = Chain.JSON.readTree(s.recordsJson(0, 500));
        assertEquals(1, s.forces());
        assertEquals(3, page.path("records").size());
        assertEquals(3, page.path("last").asLong());
        String hash3 = page.path("last_hash").asText();
        assertEquals(s.lastHash(), hash3);
        s.recordsJson(0, 500);
        Chain.JSON.readTree("{" + s.statusFields() + "}");
        assertEquals(1, s.forces(), "nothing new: a read forces nothing");
        // the disk reports an error: the two new entries are written and not safe
        s.failForce = true;
        event(s);
        event(s);
        assertEquals(5, s.last());
        page = Chain.JSON.readTree(s.recordsJson(0, 500));
        assertEquals(3, page.path("records").size(), "the answer ends at the last forced entry");
        assertEquals(3, page.path("last").asLong());
        assertEquals(hash3, page.path("last_hash").asText());
        assertEquals(0, Chain.JSON.readTree(s.recordsJson(3, 500)).path("records").size());
        JsonNode status = Chain.JSON.readTree("{" + s.statusFields() + "}");
        assertEquals(3, status.path("last").asLong());
        assertEquals(hash3, status.path("last_hash").asText());
        assertFalse(s.forceIfDue(clock.addAndGet(5000)), "a failed force is not a force");
        assertEquals(3, s.safeLast());
        assertTrue(s.forceErrors() >= 3);
        // the disk works again: the same entries are answered now
        s.failForce = false;
        page = Chain.JSON.readTree(s.recordsJson(3, 500));
        assertEquals(2, page.path("records").size());
        assertEquals(5, page.path("last").asLong());
        // status forces as well
        event(s);
        assertEquals(6, Chain.JSON.readTree("{" + s.statusFields() + "}").path("last").asLong());
        assertEquals(6, s.safeLast());
    }

    @Test
    void aPowerCutAfterAnAnswerLeavesAChainTheCollectorAccepts() throws Exception {
        RecordStore s = quiet(1 << 30, 1 << 20);
        for (int i = 0; i < 3; i++) {
            event(s);
        }
        // the collector takes what the plugin answers: 3 entries, forced by the answer
        JsonNode taken = Chain.JSON.readTree(s.recordsJson(0, 500));
        long cursor = taken.path("last").asLong();
        String cursorHash = taken.path("last_hash").asText();
        assertEquals(3, Chain.check(taken.toString(), 0, Chain.genesis(s.chainId())).size());
        long forced = dayFile(clock.get()).length();
        // two more entries are written and the power goes before they are forced
        s.failForce = true;
        change(s);
        change(s);
        assertEquals(3, Chain.JSON.readTree(s.recordsJson(cursor, 500)).path("last").asLong(), "never answered");
        assertTrue(dayFile(clock.get()).length() > forced);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(dayFile(clock.get()), "rw")) {
            raf.setLength(forced); // what the disk holds after the cut: the last forced length
        }
        // the engine starts again and uses the numbers 4 and 5 for other entries
        RecordStore again = quiet(1 << 30, 1 << 20);
        assertEquals(s.chainId(), again.chainId());
        assertEquals(3, again.last());
        event(again);
        event(again);
        JsonNode status = Chain.JSON.readTree("{" + again.statusFields() + "}");
        // what the collector checks: the plugin's end is not below its cursor, and at the cursor it has the same hash
        assertTrue(status.path("last").asLong() >= cursor);
        JsonNode next = Chain.JSON.readTree(again.recordsJson(cursor, 500));
        List<JsonNode> lines = Chain.check(next.toString(), cursor, cursorHash);
        assertEquals(Arrays.asList("event", "event"), kinds(lines));
        assertEquals(5, next.path("last").asLong());
        // the entry at the cursor is the one the collector holds
        JsonNode at = Chain.JSON.readTree(again.recordsJson(cursor - 1, 1));
        assertEquals(cursorHash, at.path("records").get(0).path("hash").asText());
    }

    @Test
    void lineageIsForcedOnceASecondAndNotOnceAHop() throws Exception {
        LineageStore s = new LineageStore(dir, 100, 30, 1 << 30, clock::get);
        UUID a = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
        long t0 = clock.get();
        for (int i = 0; i < 50; i++) {
            s.writeNow(Arrays.asList(s.hop(LineageStore.WRITER, a, Long.valueOf(i), a, i + 1)));
            assertFalse(s.forceIfDue(clock.addAndGet(10)));
        }
        assertEquals(0, s.forces());
        assertFalse(s.forceIfDue(t0 + 999));
        assertTrue(s.forceIfDue(t0 + 1000));
        assertEquals(1, s.forces());
        assertFalse(s.forceIfDue(t0 + 9000));
        s.writeNow(Arrays.asList(s.hop(LineageStore.WRITER, a, Long.valueOf(100), a, 101)));
        clock.addAndGet(DAY);
        s.writeNow(Arrays.asList(s.hop(LineageStore.WRITER, a, Long.valueOf(200), a, 201)));
        assertEquals(2, s.forces(), "a day change forces the old day's file");
        s.prune();
        assertEquals(3, s.forces(), "before a prune");
        assertEquals(52, s.written());
        assertEquals(1, s.find(true, a, 200, 10, 2000).hops.size());
    }

    @Test
    void overTheCapTheOldestDayGoesAndAPrunedEntrySaysSo() throws Exception {
        RecordStore s = quiet(2000, 1000);
        for (int i = 0; i < 5; i++) {
            event(s);
        }
        String hash5 = s.lastHash();
        clock.addAndGet(DAY);
        for (int i = 0; i < 5; i++) {
            event(s);
        }
        clock.addAndGet(DAY);
        File first = dayFile(clock.get() - 2 * DAY);
        assertTrue(first.isFile());
        for (int i = 0; i < 4; i++) {
            event(s);
        }
        assertFalse(first.isFile(), "the oldest day went");
        assertTrue(dayFile(clock.get() - DAY).isFile());
        assertEquals(6, s.first());
        assertEquals(15, s.last(), "14 events and the pruned entry: no number twice, none left out");
        assertEquals(0, s.lost());
        List<JsonNode> lines = Chain.check(s.recordsJson(5, 500), 5, hash5);
        assertEquals(10, lines.size());
        JsonNode pruned = null;
        for (JsonNode l : lines) {
            if ("pruned".equals(l.path("k").asText())) {
                assertEquals(null, pruned, "one pruned entry");
                pruned = l;
            }
        }
        assertEquals(Arrays.asList("n", "t", "k", "last", "hash", "reason"), FivoCoreTest.names(pruned));
        assertEquals(5, pruned.path("last").asLong());
        assertEquals(hash5, pruned.path("hash").asText());
        assertEquals("cap", pruned.path("reason").asText());
        // a restart: the same chain, the same numbers, no second pruned entry
        s.stop();
        RecordStore again = quiet(2000, 1000);
        assertEquals(s.chainId(), again.chainId());
        assertEquals(15, again.last());
        assertEquals(6, again.first());
        event(again);
        assertEquals(16, again.last());
        assertEquals(1, kinds(held(again)).stream().filter("pruned"::equals).count());
    }

    @Test
    void oneBigDayStopsEventsAndKeepsRoomForChanges() throws Exception {
        RecordStore s = quiet(2000, 600);
        for (int i = 0; i < 40; i++) {
            event(s);
        }
        long written = s.last();
        assertTrue(written >= 8 && written < 14, written + " events fit under the cap");
        assertEquals(40 - written, s.lost(), "the others are counted");
        assertTrue(dayFile(clock.get()).length() <= 2000);
        // a change still goes in, and the count of the lost events stands before it
        change(s);
        List<JsonNode> lines = held(s);
        assertEquals("lost", lines.get(lines.size() - 2).path("k").asText());
        assertEquals(40 - written, lines.get(lines.size() - 2).path("count").asLong());
        assertEquals("switch", lines.get(lines.size() - 1).path("k").asText());
        assertEquals(written + 2, s.last());
        // events stay stopped, and their count does not fill the reserve
        long size = dayFile(clock.get()).length();
        for (int i = 0; i < 1000; i++) {
            event(s);
        }
        assertEquals(size, dayFile(clock.get()).length());
        assertEquals(40 - written + 1000, s.lost());
        // the reserve is full too: changes are counted as lost as well, and the file stops growing
        for (int i = 0; i < 20; i++) {
            change(s);
        }
        long full = dayFile(clock.get()).length();
        assertTrue(full > 2000 && full <= 2600, "within the cap and its reserve: " + full);
        long last = s.last();
        change(s);
        event(s);
        assertEquals(last, s.last());
        assertEquals(full, dayFile(clock.get()).length());
        assertTrue(dayFile(clock.get()).isFile(), "today's file is never deleted");
        long lost = s.lost();
        String lastHash = s.lastHash();
        // the next day: yesterday goes (it alone is over the cap), a pruned entry and the count follow
        clock.addAndGet(DAY);
        event(s);
        assertFalse(dayFile(clock.get() - DAY).isFile());
        assertEquals(lost, s.lost(), "nothing more was lost");
        List<JsonNode> next = Chain.check(s.recordsJson(last, 500), last, lastHash);
        assertEquals(Arrays.asList("pruned", "lost", "event"), kinds(next));
        assertEquals(last, next.get(0).path("last").asLong());
        assertEquals(lastHash, next.get(0).path("hash").asText());
        assertEquals("cap", next.get(0).path("reason").asText());
        assertEquals(last + 1, s.first());
        assertEquals(last + 3, s.last());
    }

    @Test
    void aFloodOfEventsLeavesRoomInTheQueueForChanges() throws Exception {
        RecordStore s = new RecordStore(dir, 10, 30, 1 << 30, 1 << 20, clock::get);
        s.open();
        int queued = 0;
        for (int i = 0; i < 50; i++) {
            queued += s.offer("event", "event", () -> EVENT) ? 1 : 0;
        }
        assertEquals(10, queued, "the events have their own bound");
        for (int i = 0; i < 5; i++) {
            final int revision = i;
            assertTrue(s.offer("switch", "switch", () -> "\"on\":" + (revision % 2 == 0)), "a change is not pushed out");
        }
        assertFalse(s.offer("event", "event", () -> EVENT));
        s.start();
        assertTrue(s.drain(5000));
        List<String> kinds = kinds(held(s));
        // in order of arrival: the count of what was lost before, the ten events, the five changes
        List<String> expected = new ArrayList<String>();
        expected.add("lost");
        for (int i = 0; i < 10; i++) {
            expected.add("event");
        }
        for (int i = 0; i < 5; i++) {
            expected.add("switch");
        }
        assertEquals(expected, kinds);
        assertEquals(41, s.lost());
        s.stop();
    }

    @Test
    void underAFloodEveryChangeIsRecordedInOrder() throws Exception {
        final RecordStore s = new RecordStore(dir, 50, 30, 1 << 30, 1 << 20, clock::get);
        s.open();
        s.start();
        Runnable flood = () -> {
            for (int i = 0; i < 20000; i++) {
                s.offer("event", "event", () -> EVENT);
            }
        };
        Thread a = new Thread(flood);
        Thread b = new Thread(flood);
        a.start();
        b.start();
        long longest = 0;
        for (int i = 0; i < 40; i++) {
            final int revision = i;
            long before = System.nanoTime();
            assertTrue(s.offer("rules", "rules", () -> "\"version\":" + revision + ",\"accepted\":true,\"reason\":null"));
            longest = Math.max(longest, System.nanoTime() - before);
            Thread.sleep(1);
        }
        a.join();
        b.join();
        assertTrue(s.drain(20000));
        assertTrue(longest < 2000000000L, "a change never waits for the disk");
        List<JsonNode> lines = held(s);
        assertEquals(s.last(), lines.size());
        int version = 0;
        long events = 0;
        long counted = 0;
        for (JsonNode l : lines) {
            String k = l.path("k").asText();
            if ("rules".equals(k)) {
                assertEquals(version++, l.path("version").asInt(), "changes in the order they came");
            } else if ("event".equals(k)) {
                events++;
            } else {
                counted += l.path("count").asLong();
            }
        }
        assertEquals(40, version);
        assertEquals(40000, events + counted, "every event is written or counted");
        assertEquals(counted, s.lost());
        s.stop();
    }

    /** A pruning cut short by a stop of the engine, at each of its two steps. */
    void cutShort(boolean fileDeleted) throws Exception {
        RecordStore s = quiet(1 << 30, 1 << 20);
        for (int i = 0; i < 3; i++) {
            event(s);
        }
        String hash3 = s.lastHash();
        String chain = s.chainId();
        s.stop();
        File old = dayFile(clock.get());
        // what the pruning saves before it deletes the file, and before its entry is written
        String state = "{\"chain_id\":\"" + chain + "\",\"pruned_n\":3,\"pruned_hash\":\"" + hash3 + "\",\"lost\":0,\"pruned_reason\":\"cap\",\"noted_n\":0}\n";
        Files.write(new File(dir, "chain.json").toPath(), state.getBytes(StandardCharsets.UTF_8));
        if (fileDeleted) {
            assertTrue(old.delete());
        }
        clock.addAndGet(DAY);
        RecordStore again = quiet(1 << 30, 1 << 20);
        assertFalse(old.isFile(), "the start finishes the pruning");
        assertEquals(chain, again.chainId());
        assertEquals(3, again.last());
        assertEquals(4, again.first());
        event(again);
        List<JsonNode> lines = Chain.check(again.recordsJson(3, 500), 3, hash3);
        assertEquals(Arrays.asList("pruned", "event"), kinds(lines));
        assertEquals(3, lines.get(0).path("last").asLong());
        assertEquals(hash3, lines.get(0).path("hash").asText());
        assertEquals("cap", lines.get(0).path("reason").asText());
        assertEquals(5, again.last());
        again.stop();
        // the entry was written once: another start owes nothing
        RecordStore third = quiet(1 << 30, 1 << 20);
        event(third);
        assertEquals(6, third.last());
        assertEquals(Arrays.asList("pruned", "event", "event"), kinds(Chain.check(third.recordsJson(3, 500), 3, hash3)));
    }

    @Test
    void aStopAfterTheStateWasSavedAndBeforeTheFileWasDeleted() throws Exception {
        cutShort(false);
    }

    @Test
    void aStopAfterTheFileWasDeletedAndBeforeTheEntryWasWritten() throws Exception {
        cutShort(true);
    }

    @Test
    void aQuestionGoesOnWhereTheLastAnswerEndedAndTrustsOnlyTheFile() throws Exception {
        RecordStore s = quiet(1 << 30, 1 << 20);
        for (int i = 0; i < 1200; i++) {
            event(s);
        }
        long size = dayFile(clock.get()).length();
        String previous = Chain.genesis(s.chainId());
        long after = 0;
        long[] read = new long[3];
        for (int page = 0; page < 3; page++) {
            long before = s.scanned();
            String answer = s.recordsJson(after, 500);
            read[page] = s.scanned() - before;
            List<JsonNode> lines = Chain.check(answer, after, previous);
            assertEquals(page < 2 ? 500 : 200, lines.size());
            previous = Chain.JSON.readTree(answer).path("records").get(lines.size() - 1).path("hash").asText();
            after += lines.size();
        }
        assertTrue(read[2] < size / 2, "the third page does not read the day from its start: " + read[2] + " of " + size);
        long before = s.scanned();
        assertEquals(0, Chain.JSON.readTree(s.recordsJson(1200, 500)).path("records").size());
        assertTrue(s.scanned() - before < size / 4, "a question at the end reads the end only");
        // someone cut the first ten lines out: the remembered places are wrong now, the numbers in the file decide
        List<String> all = Files.readAllLines(dayFile(clock.get()).toPath(), StandardCharsets.UTF_8);
        Files.write(dayFile(clock.get()).toPath(), (String.join("\n", all.subList(10, all.size())) + "\n").getBytes(StandardCharsets.UTF_8));
        JsonNode records = Chain.JSON.readTree(s.recordsJson(1000, 500)).path("records");
        assertEquals(200, records.size());
        assertEquals(1001, Chain.JSON.readTree(records.get(0).path("line").asText()).path("n").asLong());
        assertEquals(1200, Chain.JSON.readTree(records.get(199).path("line").asText()).path("n").asLong());
        // a restart reads the first and the last line of a day only, and goes on
        s.stop();
        RecordStore again = quiet(1 << 30, 1 << 20);
        assertEquals(1200, again.last());
        assertEquals(11, again.first());
        event(again);
        assertEquals(1201, again.last());
    }
}
