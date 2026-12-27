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
import java.io.FileOutputStream;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LineageStoreTest {
    static final long DAY = 86400000L;
    static final UUID A = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    static final UUID B = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");
    static final UUID C = UUID.fromString("cccccccc-0000-4000-8000-000000000003");
    static final UUID D = UUID.fromString("dddddddd-0000-4000-8000-000000000004");
    @TempDir
    File dir;
    final AtomicLong clock = new AtomicLong(1798761600000L);

    LineageStore store(int keepDays, long cap) {
        LineageStore s = new LineageStore(dir, 1000, keepDays, cap, clock::get);
        s.start();
        return s;
    }

    @Test
    void nextAndPreviousOverDayFiles() throws Exception {
        LineageStore s = store(30, 1 << 30);
        s.offer(LineageStore.SCRIPT, A, Long.valueOf(5), B, 9);
        s.offer(LineageStore.WRITER, B, Long.valueOf(9), C, 2);
        s.offer(LineageStore.OTHER, null, null, B, 10);
        assertTrue(s.drain(5000));
        clock.addAndGet(DAY);
        s.offer(LineageStore.WRITER, A, Long.valueOf(5), D, 1);
        assertTrue(s.drain(5000));
        assertEquals(2, new File(dir, "lineage").list().length);

        LineageStore.Found next = s.find(true, A, 5, 200, 2000);
        assertTrue(next.complete);
        assertEquals(2, next.hops.size());
        assertEquals(B, next.hops.get(0).targetChannel);
        assertEquals(9, next.hops.get(0).targetMessage);
        assertEquals(D, next.hops.get(1).targetChannel);
        assertEquals("{\"source_channel_id\":\"" + A + "\",\"source_message_id\":5,\"target_channel_id\":\"" + B + "\",\"target_message_id\":9,\"at\":" + (clock.get() - DAY) + ",\"kind\":\"script\"}", next.hops.get(0).json());

        LineageStore.Found previous = s.find(false, B, 9, 200, 2000);
        assertEquals(1, previous.hops.size());
        assertEquals(A, previous.hops.get(0).sourceChannel);
        assertEquals(Long.valueOf(5), previous.hops.get(0).sourceMessage);

        LineageStore.Found unknown = s.find(false, B, 10, 200, 2000);
        assertNull(unknown.hops.get(0).sourceChannel);
        assertTrue(unknown.hops.get(0).json().startsWith("{\"source_channel_id\":null,\"source_message_id\":null,"));
        assertTrue(unknown.hops.get(0).json().endsWith("\"kind\":\"other\"}"));

        // a message 0 of an unknown source never answers a question about message 0
        assertEquals(0, s.find(true, A, 0, 200, 2000).hops.size());
        // more hops than the limit: the answer says it is not complete
        LineageStore.Found one = s.find(true, A, 5, 1, 2000);
        assertEquals(1, one.hops.size());
        assertFalse(one.complete);
        assertEquals("{\"hops\":[],\"complete\":true}", s.find(true, C, 77, 5, 2000).json());
        s.stop();
    }

    @Test
    void oldDaysGo() throws Exception {
        LineageStore s = store(1, 1 << 30);
        s.offer(LineageStore.WRITER, A, Long.valueOf(5), B, 9);
        assertTrue(s.drain(5000));
        clock.addAndGet(3 * DAY);
        s.offer(LineageStore.WRITER, A, Long.valueOf(6), B, 10);
        assertTrue(s.drain(5000));
        s.prune(); // the writer may have pruned already: it does so by itself
        assertEquals(1, new File(dir, "lineage").list().length);
        assertEquals(0, s.find(true, A, 5, 10, 2000).hops.size());
        assertEquals(1, s.find(true, A, 6, 10, 2000).hops.size());
        s.stop();
    }

    @Test
    void theCapTakesTheOldestDayFirstAndThenStopsWriting() throws Exception {
        LineageStore s = store(30, 10 * LineageStore.SIZE);
        for (int day = 0; day < 3; day++) {
            for (int i = 0; i < (day == 2 ? 5 : 20); i++) {
                s.offer(LineageStore.WRITER, A, Long.valueOf(day * 100 + i), B, day * 100 + i);
            }
            assertTrue(s.drain(5000));
            clock.addAndGet(DAY);
        }
        clock.addAndGet(-DAY);
        s.prune();
        assertEquals(1, new File(dir, "lineage").list().length);
        assertEquals(0, s.find(true, A, 0, 10, 2000).hops.size());
        assertEquals(1, s.find(true, A, 200, 10, 2000).hops.size());
        // today alone passes the cap: hops are lost and counted until the next day
        for (int i = 0; i < 20; i++) {
            s.offer(LineageStore.WRITER, C, Long.valueOf(i), D, i);
        }
        assertTrue(s.drain(5000));
        s.prune();
        long lost = s.lost();
        s.offer(LineageStore.WRITER, C, Long.valueOf(999), D, 999);
        assertTrue(s.drain(5000));
        assertEquals(lost + 1, s.lost());
        assertEquals(0, s.find(true, C, 999, 10, 2000).hops.size());
        clock.addAndGet(DAY);
        s.offer(LineageStore.WRITER, C, Long.valueOf(1000), D, 1000);
        assertTrue(s.drain(5000));
        assertEquals(1, s.find(true, C, 1000, 10, 2000).hops.size());
        s.stop();
    }

    @Test
    void aFullQueueLosesAndCountsAndAHalfEntryIsCut() throws Exception {
        LineageStore idle = new LineageStore(dir, 2, 30, 1 << 30, clock::get);
        for (int i = 0; i < 5; i++) {
            idle.offer(LineageStore.WRITER, A, Long.valueOf(i), B, i);
        }
        assertEquals(3, idle.lost());
        idle.start();
        assertTrue(idle.drain(5000));
        idle.stop();
        File day = new File(new File(dir, "lineage"), RecordStore.day(clock.get()) + ".bin");
        try (FileOutputStream out = new FileOutputStream(day, true)) {
            out.write(new byte[10]);
        }
        LineageStore s = store(30, 1 << 30);
        s.offer(LineageStore.WRITER, A, Long.valueOf(50), B, 50);
        assertTrue(s.drain(5000));
        assertEquals(3 * LineageStore.SIZE, day.length());
        assertEquals(1, s.find(true, A, 50, 10, 2000).hops.size());
        s.stop();
    }
}
