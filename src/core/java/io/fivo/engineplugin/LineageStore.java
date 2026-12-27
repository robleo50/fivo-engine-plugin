/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Which message became which, numbers only. One file a day (UTC) of fixed-size entries, written by
 * one thread behind a bounded queue: a full queue loses the hop and counts it. The file is forced
 * to the disk when its oldest unforced hop is a second old, at a day change, before a prune and at
 * stop: a power cut loses at most the hops of the last second. Days older than the
 * days kept go, and the oldest day goes first when the files pass the size cap. No table in the
 * engine's database.
 */
public final class LineageStore {
    public static final int SIZE = 64;
    public static final byte WRITER = 1;
    public static final byte SCRIPT = 2;
    public static final byte OTHER = 3;
    private static final long DAY_MS = 86400000L;

    /** One handoff. */
    public static final class Hop {
        public long at;
        public byte kind;
        public UUID sourceChannel;
        public Long sourceMessage;
        public UUID targetChannel;
        public long targetMessage;
        CountDownLatch done;

        public String json() {
            return "{\"source_channel_id\":" + Text.q(sourceChannel == null ? null : sourceChannel.toString()) + ",\"source_message_id\":" + Text.n(sourceMessage) + ",\"target_channel_id\":" + Text.q(targetChannel.toString()) + ",\"target_message_id\":" + targetMessage + ",\"at\":" + at + ",\"kind\":\"" + (kind == WRITER ? "writer" : kind == SCRIPT ? "script" : "other") + "\"}";
        }
    }

    public static final class Found {
        public final List<Hop> hops = new ArrayList<Hop>();
        public boolean complete = true;

        public String json() {
            StringBuilder sb = new StringBuilder("{\"hops\":[");
            for (int i = 0; i < hops.size(); i++) {
                sb.append(i == 0 ? "" : ",").append(hops.get(i).json());
            }
            return sb.append("],\"complete\":").append(complete).append('}').toString();
        }
    }

    private final File dir;
    private final LongSupplier clock;
    private final int keepDays;
    private final long capBytes;
    private final ArrayBlockingQueue<Hop> queue;
    private final AtomicLong lost = new AtomicLong();
    private final AtomicLong written = new AtomicLong();
    private FileChannel channel;
    private String openDay;
    private boolean dirty;
    private long dirtySince;
    private long lastPrune;
    private boolean full;
    private final AtomicLong forces = new AtomicLong();
    private Thread writer;
    private volatile boolean running;

    public LineageStore(File base, int queueCapacity, int keepDays, long capBytes, LongSupplier clock) {
        this.dir = new File(base, "lineage");
        this.clock = clock;
        this.keepDays = Math.max(1, keepDays);
        this.capBytes = Math.max(SIZE, capBytes);
        this.queue = new ArrayBlockingQueue<Hop>(Math.max(1, queueCapacity));
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        writer = new Thread(this::run, "fivo-lineage-writer");
        writer.setDaemon(true);
        writer.start();
    }

    public void stop() {
        running = false;
        Thread t = writer;
        if (t != null) {
            try {
                t.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Queues a hop. Never blocks and never throws. */
    public boolean offer(byte kind, UUID sourceChannel, Long sourceMessage, UUID targetChannel, long targetMessage) {
        Hop h = new Hop();
        h.at = clock.getAsLong();
        h.kind = kind;
        h.sourceChannel = sourceChannel;
        h.sourceMessage = sourceMessage;
        h.targetChannel = targetChannel;
        h.targetMessage = targetMessage;
        if (queue.offer(h)) {
            return true;
        }
        lost.incrementAndGet();
        return false;
    }

    public long lost() {
        return lost.get();
    }

    public long written() {
        return written.get();
    }

    public boolean drain(long millis) {
        Hop marker = new Hop();
        marker.done = new CountDownLatch(1);
        try {
            return queue.offer(marker, millis, TimeUnit.MILLISECONDS) && marker.done.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void run() {
        ByteBuffer buf = ByteBuffer.allocate(SIZE * 256);
        List<Hop> batch = new ArrayList<Hop>(256);
        while (running || !queue.isEmpty()) {
            try {
                Hop first = queue.poll(pollMillis(clock.getAsLong()), TimeUnit.MILLISECONDS);
                if (first != null) {
                    batch.clear();
                    batch.add(first);
                    queue.drainTo(batch, 255);
                    writeBatch(batch, buf);
                }
                long now = clock.getAsLong();
                forceIfDue(now);
                if (now - lastPrune >= 600000L || now < lastPrune) {
                    lastPrune = now;
                    prune();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                // the writer never dies of one batch
            }
        }
        force();
        close();
    }

    /** How long the writer may wait for a hop: never past the moment a forced write is due. */
    private synchronized long pollMillis(long now) {
        return dirty ? Math.max(1, Math.min(200, dirtySince + RecordStore.FORCE_MS - now)) : 200;
    }

    /**
     * Forces the file when its oldest unforced hop is a second old: at least once a second while
     * there is something to force, and never once a hop. Public for the tests.
     */
    public synchronized boolean forceIfDue(long now) {
        if (dirty && (now - dirtySince >= RecordStore.FORCE_MS || now < dirtySince)) {
            force();
            return true;
        }
        return false;
    }

    /** Forced writes so far. For the tests. */
    public long forces() {
        return forces.get();
    }

    /** Writes hops now, on the calling thread. The writer thread's own work; public for tests. */
    public void writeNow(List<Hop> batch) {
        writeBatch(batch, ByteBuffer.allocate(SIZE * Math.max(1, batch.size())));
    }

    public Hop hop(byte kind, UUID sourceChannel, Long sourceMessage, UUID targetChannel, long targetMessage) {
        Hop h = new Hop();
        h.at = clock.getAsLong();
        h.kind = kind;
        h.sourceChannel = sourceChannel;
        h.sourceMessage = sourceMessage;
        h.targetChannel = targetChannel;
        h.targetMessage = targetMessage;
        return h;
    }

    private synchronized void writeBatch(List<Hop> batch, ByteBuffer buf) {
        buf.clear();
        int hops = 0;
        for (Hop h : batch) {
            if (h.done != null) {
                continue;
            }
            put(buf, h);
            hops++;
        }
        if (hops > 0) {
            try {
                String day = RecordStore.day(clock.getAsLong());
                if (full && day.equals(openDay)) {
                    throw new IOException("over the cap");
                }
                ensureOpen(day);
                buf.flip();
                long start = channel.size();
                try {
                    while (buf.hasRemaining()) {
                        channel.write(buf);
                    }
                } catch (IOException e) {
                    channel.truncate(start - start % SIZE);
                    throw e;
                }
                written.addAndGet(hops);
                if (!dirty) {
                    dirty = true;
                    dirtySince = clock.getAsLong();
                }
            } catch (Throwable t) {
                lost.addAndGet(hops);
                if (!full) {
                    close();
                }
            }
        }
        for (Hop h : batch) {
            if (h.done != null) {
                force();
                h.done.countDown();
            }
        }
    }

    static void put(ByteBuffer buf, Hop h) {
        buf.putLong(h.at);
        buf.put(h.kind);
        buf.put((byte) ((h.sourceChannel != null ? 1 : 0) | (h.sourceMessage != null ? 2 : 0)));
        buf.put(new byte[6]);
        buf.putLong(h.sourceChannel == null ? 0 : h.sourceChannel.getMostSignificantBits());
        buf.putLong(h.sourceChannel == null ? 0 : h.sourceChannel.getLeastSignificantBits());
        buf.putLong(h.sourceMessage == null ? 0 : h.sourceMessage.longValue());
        buf.putLong(h.targetChannel.getMostSignificantBits());
        buf.putLong(h.targetChannel.getLeastSignificantBits());
        buf.putLong(h.targetMessage);
    }

    private void ensureOpen(String day) throws IOException {
        if (channel != null && day.equals(openDay)) {
            return;
        }
        force(); // a day change: what the old day's file holds goes to the disk before it is closed
        close();
        full = false;
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("no lineage folder");
        }
        File f = new File(dir, day + ".bin");
        if (f.isFile() && f.length() % SIZE != 0) {
            // the engine stopped in the middle of an entry: the half entry goes
            try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
                raf.setLength(f.length() - f.length() % SIZE);
            }
        }
        channel = FileChannel.open(f.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        openDay = day;
    }

    private void force() {
        try {
            if (channel != null && dirty) {
                channel.force(false);
                forces.incrementAndGet();
            }
        } catch (Throwable t) {
            // the next write shows it
        }
        dirty = false;
    }

    private void close() {
        try {
            if (channel != null) {
                channel.close();
            }
        } catch (Throwable t) {
            // nothing to do
        }
        channel = null;
        openDay = null;
    }

    private File[] dayFiles() {
        File[] files = dir.listFiles((d, name) -> name.matches("\\d{4}-\\d{2}-\\d{2}\\.bin"));
        if (files == null) {
            return new File[0];
        }
        Arrays.sort(files);
        return files;
    }

    /** Old days go; over the cap the oldest day goes first. Today's file is never deleted. */
    public synchronized int prune() {
        int deleted = 0;
        try {
            force();
            long now = clock.getAsLong();
            String cutoff = RecordStore.day(now - keepDays * DAY_MS);
            String today = RecordStore.day(now);
            File[] files = dayFiles();
            long total = 0;
            for (File f : files) {
                total += f.length();
            }
            for (File f : files) {
                String d = f.getName().substring(0, 10);
                if (d.equals(today) || d.equals(openDay)) {
                    continue;
                }
                if (d.compareTo(cutoff) < 0 || total > capBytes) {
                    long size = f.length();
                    if (f.delete()) {
                        total -= size;
                        deleted++;
                    }
                }
            }
            // today alone is over the cap: nothing more is written until tomorrow, and it is counted
            full = total > capBytes;
        } catch (Throwable t) {
            // tried again later
        }
        return deleted;
    }

    /**
     * What a message became ({@code next}) or where it came from. The kept days are read from the
     * oldest; {@code complete} is false when there are more hops than the limit or the time ran out.
     */
    public Found find(boolean next, UUID channelId, long messageId, int limit, long budgetMillis) {
        Found found = new Found();
        long deadline = System.nanoTime() + budgetMillis * 1000000L;
        long msb = channelId.getMostSignificantBits();
        long lsb = channelId.getLeastSignificantBits();
        ByteBuffer buf = ByteBuffer.allocate(SIZE * 4096);
        try {
            for (File f : dayFiles()) {
                try (FileChannel in = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
                    long size = in.size() - in.size() % SIZE;
                    long pos = 0;
                    while (pos < size) {
                        buf.clear();
                        buf.limit((int) Math.min(buf.capacity(), size - pos));
                        while (buf.hasRemaining() && in.read(buf, pos + buf.position()) > 0) {
                            // read on
                        }
                        int got = buf.position() - buf.position() % SIZE;
                        if (got == 0) {
                            break;
                        }
                        for (int o = 0; o < got; o += SIZE) {
                            boolean hit;
                            if (next) {
                                hit = (buf.get(o + 9) & 3) == 3 && buf.getLong(o + 16) == msb && buf.getLong(o + 24) == lsb && buf.getLong(o + 32) == messageId;
                            } else {
                                hit = buf.getLong(o + 40) == msb && buf.getLong(o + 48) == lsb && buf.getLong(o + 56) == messageId;
                            }
                            if (!hit) {
                                continue;
                            }
                            if (found.hops.size() >= limit) {
                                found.complete = false;
                                return found;
                            }
                            Hop h = new Hop();
                            h.at = buf.getLong(o);
                            h.kind = buf.get(o + 8);
                            int flags = buf.get(o + 9);
                            h.sourceChannel = (flags & 1) != 0 ? new UUID(buf.getLong(o + 16), buf.getLong(o + 24)) : null;
                            h.sourceMessage = (flags & 2) != 0 ? Long.valueOf(buf.getLong(o + 32)) : null;
                            h.targetChannel = new UUID(buf.getLong(o + 40), buf.getLong(o + 48));
                            h.targetMessage = buf.getLong(o + 56);
                            found.hops.add(h);
                        }
                        pos += got;
                        if (System.nanoTime() > deadline) {
                            found.complete = false;
                            return found;
                        }
                    }
                } catch (java.nio.file.NoSuchFileException e) {
                    // the day was pruned while this read was on its way: its hops are gone
                }
            }
        } catch (Throwable t) {
            found.complete = false;
        }
        return found;
    }
}
