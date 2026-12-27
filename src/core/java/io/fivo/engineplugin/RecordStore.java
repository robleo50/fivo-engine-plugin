/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The numbered and chained record. One file a day (UTC), one line an entry:
 * {@code <hash> <line>}. {@code line} is the exact JSON text; {@code hash} is
 * {@code sha256_hex(previous_hash + "\n" + line)}. One thread writes, behind a bounded queue:
 * a caller never waits for the disk. What cannot be queued or written is counted, and the count
 * becomes a {@code lost} entry as soon as writing works again. A read deletes nothing.
 *
 * <p>The file is forced to the disk when its oldest unforced entry is a second old, at a day
 * change, before a prune, before an answer and at stop: a power cut loses at most the entries of
 * the last second, and never one that an answer of the plugin named.
 *
 * <p>Size. The day files together stay under a cap: whole days go, the oldest first, as days
 * older than the days kept do. The last number and hash of a day are saved before its file is
 * deleted, and a {@code pruned} entry says afterwards what went and why. Today's file is never
 * deleted: when it alone reaches the cap, {@code event} entries stop until the next day and are
 * counted; every other kind goes on within a reserve, and is counted too once that is full. The
 * sizes are kept in memory: no entry asks the disk how large a file is.
 */
public final class RecordStore {
    public static final String GENESIS = "fivo.record.v1\n";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DAY_MS = 86400000L;
    /** A written entry is forced to the disk at the latest this long after it was written. */
    public static final long FORCE_MS = 1000L;
    public static final long DEFAULT_CAP = 2048L * 1024 * 1024;
    public static final long DEFAULT_RESERVE = 64L * 1024 * 1024;
    /** While today's file is at the cap, a count of lost entries is written at most this often. */
    private static final long LOST_PAUSE_MS = 60000L;
    private static final int TAIL_WINDOW = 1 << 16;
    private static final int HINTS = 8;

    /** An entry waiting to be written. The fields are made on the writer thread. */
    public static final class Pending {
        final long t;
        final String kind;
        final String hook;
        final Supplier<String> fields;
        final CountDownLatch done;

        Pending(long t, String kind, String hook, Supplier<String> fields, CountDownLatch done) {
            this.t = t;
            this.kind = kind;
            this.hook = hook;
            this.fields = fields;
            this.done = done;
        }
    }

    /** Where the line with a number starts in a day file. Memory only, and checked at each use. */
    private static final class Hint {
        final String day;
        final long n;
        final long offset;

        Hint(String day, long n, long offset) {
            this.day = day;
            this.n = n;
            this.offset = offset;
        }
    }

    private final File dir;
    private final File stateFile;
    private final LongSupplier clock;
    private final int keepDays;
    private final long capBytes;
    private final long reserveBytes;
    private final int capacity;
    /**
     * One queue in order of arrival, with two bounds: {@code event} entries have their places and
     * every other kind has its own, so a flood of events cannot push a save out.
     */
    private final ArrayDeque<Pending> queue = new ArrayDeque<Pending>();
    private final Object queueLock = new Object();
    private int eventsQueued;
    private int othersQueued;
    private final AtomicLong lostPending = new AtomicLong();
    private final Object readLock = new Object();
    private final TreeMap<String, Long> firstOfDay = new TreeMap<String, Long>();
    private final TreeMap<String, Long> sizeOfDay = new TreeMap<String, Long>();
    private final ArrayDeque<Hint> hints = new ArrayDeque<Hint>();
    private final AtomicLong scanned = new AtomicLong();

    private volatile String chainId;
    private volatile long prunedN;
    private volatile String prunedHash;
    private String prunedReason = "days";
    private long notedN;
    private volatile long lostWritten;
    private volatile long lastN;
    private volatile String lastHash;
    /**
     * The last entry that is on the disk for certain: the newest one a forced write covered. No
     * answer names an entry above it, so a power cut never takes back what a reader was told.
     */
    private volatile long safeN;
    private volatile String safeHash;
    private String lastDay;
    private final AtomicLong forceErrors = new AtomicLong();
    /** Test only: forced writes fail, as on a disk that reports an error. */
    volatile boolean failForce;
    private volatile boolean stateSaved;

    private FileChannel channel;
    private String openDay;
    private long goodLength;
    private long total;
    private boolean dirty;
    private long dirtySince;
    private final AtomicLong forces = new AtomicLong();
    private long lastPrune;
    private long lastLostWrite;
    private Thread writer;
    private volatile boolean running;

    public RecordStore(File base, int queueCapacity, int keepDays, LongSupplier clock) {
        this(base, queueCapacity, keepDays, DEFAULT_CAP, DEFAULT_RESERVE, clock);
    }

    public RecordStore(File base, int queueCapacity, int keepDays, long capBytes, long reserveBytes, LongSupplier clock) {
        this.dir = new File(base, "records");
        this.stateFile = new File(base, "chain.json");
        this.clock = clock;
        this.keepDays = Math.max(1, keepDays);
        this.capBytes = Math.max(1, capBytes);
        this.reserveBytes = Math.max(0, reserveBytes);
        this.capacity = Math.max(1, queueCapacity);
    }

    // ---- start ---------------------------------------------------------------------------------

    /** Reads what is on disk and goes on from its last whole line. Never throws. */
    public synchronized void open() {
        try {
            loadState();
        } catch (Throwable t) {
            // an unreadable state file: a new chain id below, kept in memory until it can be saved
        }
        if (chainId == null) {
            chainId = UUID.randomUUID().toString();
            prunedN = 0;
            prunedHash = null;
            notedN = 0;
        }
        lastN = prunedN;
        lastHash = prunedHash != null ? prunedHash : Text.sha256Hex(GENESIS + chainId);
        safeN = lastN;
        safeHash = lastHash;
        try {
            recover();
        } catch (Throwable t) {
            // the folder cannot be read: the numbers go on from what the state file said
        }
        // What was read may be in the operating system's memory only (the engine was stopped and
        // started within a second): it is forced once before any answer names it.
        dirty = lastN != safeN;
        dirtySince = clock.getAsLong();
        forceNow();
        trySaveState();
    }

    private void loadState() throws IOException {
        if (!stateFile.isFile()) {
            return;
        }
        JsonNode s = JSON.readTree(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
        String id = s.path("chain_id").asText("");
        if (id.isEmpty()) {
            return;
        }
        chainId = id;
        prunedN = s.path("pruned_n").asLong(0);
        prunedHash = s.path("pruned_hash").isTextual() ? s.path("pruned_hash").asText() : null;
        lostWritten = s.path("lost").asLong(0);
        prunedReason = "cap".equals(s.path("pruned_reason").asText("")) ? "cap" : "days";
        // the last pruning a `pruned` entry was written for; below pruned_n, one is still owed
        notedN = Math.min(prunedN, s.path("noted_n").asLong(prunedN));
        stateSaved = true;
    }

    private boolean trySaveState() {
        try {
            File parent = stateFile.getParentFile();
            parent.mkdirs();
            File tmp = new File(parent, "chain.json.tmp");
            String text = "{\"chain_id\":" + Text.q(chainId) + ",\"pruned_n\":" + prunedN + ",\"pruned_hash\":" + Text.q(prunedHash) + ",\"lost\":" + lostWritten + ",\"pruned_reason\":" + Text.q(prunedReason) + ",\"noted_n\":" + notedN + "}\n";
            Files.write(tmp.toPath(), text.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            stateSaved = true;
            return true;
        } catch (Throwable t) {
            stateSaved = false;
            return false;
        }
    }

    private File[] dayFiles() {
        File[] files = dir.listFiles((d, name) -> name.matches("\\d{4}-\\d{2}-\\d{2}\\.jsonl"));
        if (files == null) {
            return new File[0];
        }
        Arrays.sort(files);
        return files;
    }

    private static String dayOf(File f) {
        return f.getName().substring(0, 10);
    }

    /**
     * Reads the first and the last line of each day file, never a whole file: the start takes the
     * same time with 2 GB of record as with none.
     */
    private void recover() throws IOException {
        File[] files = dayFiles();
        synchronized (readLock) {
            firstOfDay.clear();
            hints.clear();
        }
        sizeOfDay.clear();
        total = 0;
        String today = day(clock.getAsLong());
        boolean tailFound = false;
        for (int i = files.length - 1; i >= 0; i--) {
            File f = files[i];
            if (i == files.length - 1 && repairTail(f)) {
                // the engine stopped in the middle of a line: that entry is lost, and counted
                lostPending.incrementAndGet();
            }
            String first = head(f);
            String last = first == null ? null : tail(f);
            long lastNumber = last == null ? -1 : numberOf(lineOf(last), -1);
            if (lastNumber > 0 && lastNumber <= prunedN && !dayOf(f).equals(today) && f.delete()) {
                continue; // a pruning that saved its state and stopped before it deleted this file
            }
            sizeOfDay.put(dayOf(f), Long.valueOf(f.length()));
            total += f.length();
            if (first == null) {
                continue;
            }
            long firstNumber = numberOf(lineOf(first), -1);
            if (firstNumber > 0) {
                synchronized (readLock) {
                    firstOfDay.put(dayOf(f), Long.valueOf(firstNumber));
                }
            }
            if (!tailFound) {
                String h = hashOf(last);
                if (lastNumber > 0 && !h.isEmpty()) {
                    lastN = lastNumber;
                    lastHash = h;
                    lastDay = dayOf(f);
                    tailFound = true;
                }
            }
        }
    }

    private static String head(File f) throws IOException {
        try (BufferedReader r = reader(f)) {
            return r.readLine();
        }
    }

    /** The last whole line of a file, read from its end. */
    private static String tail(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            int size = (int) Math.min(len, TAIL_WINDOW);
            byte[] buf = new byte[size];
            raf.seek(len - size);
            raf.readFully(buf);
            int end = size;
            while (end > 0 && buf[end - 1] != '\n') {
                end--; // a last line without its line end is not a whole line
            }
            if (end == 0) {
                return len == size ? null : lastByScan(f);
            }
            int start = end - 1;
            while (start > 0 && buf[start - 1] != '\n') {
                start--;
            }
            if (start == 0 && len > size) {
                return lastByScan(f); // a line longer than the window: read the file once
            }
            return new String(buf, start, end - 1 - start, StandardCharsets.UTF_8);
        }
    }

    private static String lastByScan(File f) throws IOException {
        String last = null;
        try (BufferedReader r = reader(f)) {
            for (String l = r.readLine(); l != null; l = r.readLine()) {
                last = l;
            }
        }
        return last;
    }

    /** Cuts a last line without its line end. True when something was cut. */
    private static boolean repairTail(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            long len = raf.length();
            if (len == 0) {
                return false;
            }
            long pos = len - 1;
            raf.seek(pos);
            if (raf.read() == '\n') {
                return false;
            }
            byte[] buf = new byte[8192];
            long cut = 0;
            search: while (pos > 0) {
                long from = Math.max(0, pos - buf.length);
                int size = (int) (pos - from);
                raf.seek(from);
                raf.readFully(buf, 0, size);
                for (int i = size - 1; i >= 0; i--) {
                    if (buf[i] == '\n') {
                        cut = from + i + 1;
                        break search;
                    }
                }
                pos = from;
            }
            raf.setLength(cut);
            return true;
        }
    }

    private static BufferedReader reader(File f) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16);
    }

    private static String hashOf(String stored) {
        return stored.length() > 65 && stored.charAt(64) == ' ' ? stored.substring(0, 64) : "";
    }

    private static String lineOf(String stored) {
        return stored.length() > 65 && stored.charAt(64) == ' ' ? stored.substring(65) : stored;
    }

    /** The number at the head of a line the plugin wrote: {"n":123,... */
    private static long numberOf(String line, long fallback) {
        if (!line.startsWith("{\"n\":")) {
            return fallback;
        }
        long n = 0;
        int i = 5;
        for (; i < line.length() && i < 24; i++) {
            char c = line.charAt(i);
            if (c < '0' || c > '9') {
                break;
            }
            n = n * 10 + (c - '0');
        }
        return i == 5 ? fallback : n;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        writer = new Thread(this::run, "fivo-record-writer");
        writer.setDaemon(true);
        writer.start();
    }

    public void stop() {
        running = false;
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        Thread t = writer;
        if (t != null) {
            try {
                t.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- writing -------------------------------------------------------------------------------

    /**
     * Queues an entry. Never waits for the disk and never throws; a full queue loses it and counts
     * it. Events and the other kinds each have their own places in the queue.
     */
    public boolean offer(String kind, String hook, Supplier<String> fields) {
        Pending p = new Pending(clock.getAsLong(), kind, hook, fields, null);
        boolean event = "event".equals(kind);
        synchronized (queueLock) {
            if (event ? eventsQueued < capacity : othersQueued < capacity) {
                if (event) {
                    eventsQueued++;
                } else {
                    othersQueued++;
                }
                queue.add(p);
                queueLock.notifyAll();
                return true;
            }
        }
        lostPending.incrementAndGet();
        return false;
    }

    /** Waits until everything queued before this call was handled. For tests and for stop. */
    public boolean drain(long millis) {
        CountDownLatch latch = new CountDownLatch(1);
        synchronized (queueLock) {
            queue.add(new Pending(0, null, null, null, latch));
            queueLock.notifyAll();
        }
        try {
            return latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private Pending take(long millis) throws InterruptedException {
        synchronized (queueLock) {
            if (queue.isEmpty() && running) {
                queueLock.wait(millis);
            }
            Pending p = queue.poll();
            if (p != null && p.kind != null) {
                if ("event".equals(p.kind)) {
                    eventsQueued--;
                } else {
                    othersQueued--;
                }
            }
            return p;
        }
    }

    private boolean queueEmpty() {
        synchronized (queueLock) {
            return queue.isEmpty();
        }
    }

    private void run() {
        while (running || !queueEmpty()) {
            try {
                Pending p = take(pollMillis(clock.getAsLong()));
                if (p != null) {
                    if (p.kind == null) {
                        forceNow();
                        p.done.countDown();
                    } else {
                        write(p);
                    }
                } else {
                    idle();
                }
                long now = clock.getAsLong();
                forceIfDue(now);
                if (now - lastPrune >= 3600000L || now < lastPrune) {
                    lastPrune = now;
                    prune();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                // the writer never dies of one entry
            }
        }
        synchronized (this) {
            try {
                writeOwed();
            } catch (Throwable t) {
                // counted at the next start
            }
            forceNow();
            closeChannel();
        }
    }

    private synchronized long pollMillis(long now) {
        return dirty ? Math.max(1, Math.min(200, dirtySince + FORCE_MS - now)) : 200;
    }

    /**
     * Forces the file when its oldest unforced entry is a second old: at least once a second while
     * there is something to force, and never once an entry. Public for the tests.
     */
    public synchronized boolean forceIfDue(long now) {
        if (dirty && (now - dirtySince >= FORCE_MS || now < dirtySince)) {
            return forceNow();
        }
        return false;
    }

    /** Forced writes so far. For the tests. */
    public long forces() {
        return forces.get();
    }

    /** Nothing is queued: what is still owed (a lost count, a pruned entry) is written. */
    private synchronized void idle() {
        if (lostPending.get() <= 0 && notedN >= prunedN) {
            return;
        }
        long now = clock.getAsLong();
        // While today's file is at the cap a count goes into the reserve once a minute at most:
        // a flood that stops and starts must not fill the reserve with counts.
        if (room(day(now), 256) || notedN < prunedN || now - lastLostWrite >= LOST_PAUSE_MS || now < lastLostWrite) {
            writeOwed();
        }
    }

    /** Writes one entry now, on the calling thread. The writer thread's own work; public for tests. */
    public synchronized void write(Pending p) {
        String kind = p.kind;
        String fields;
        try {
            fields = p.fields == null ? "" : p.fields.get();
        } catch (Throwable t) {
            kind = "guard_error";
            fields = "\"hook\":" + Text.q(p.hook == null ? p.kind : p.hook) + ",\"error\":" + Text.q(Text.errorName(t));
        }
        if (fields == null) {
            return; // the maker decided there is nothing to record
        }
        boolean event = "event".equals(kind);
        if (event && !room(day(clock.getAsLong()), fields.length() + 160)) {
            lostPending.incrementAndGet(); // today's file is at the cap: events stop until tomorrow
            return;
        }
        if (!writeOwed() || !append(kind, p.t, fields)) {
            lostPending.incrementAndGet();
        }
    }

    public Pending pending(String kind, String fields) {
        return new Pending(clock.getAsLong(), kind, kind, () -> fields, null);
    }

    /**
     * What is owed before the next entry: the {@code pruned} entry of a pruning, then the count of
     * lost entries. False when one of them could not be written; it stays owed.
     */
    private boolean writeOwed() {
        if (notedN < prunedN && prunedHash != null) {
            long last = prunedN;
            if (!append("pruned", clock.getAsLong(), "\"last\":" + last + ",\"hash\":" + Text.q(prunedHash) + ",\"reason\":" + Text.q(prunedReason))) {
                return false;
            }
            notedN = last;
            trySaveState();
        }
        long count = lostPending.get();
        if (count <= 0) {
            return true;
        }
        if (!append("lost", clock.getAsLong(), "\"count\":" + count)) {
            return false;
        }
        lostPending.addAndGet(-count);
        lostWritten += count;
        lastLostWrite = clock.getAsLong();
        trySaveState();
        return true;
    }

    /**
     * True when an entry of this size still fits under the cap. Older days are deleted first when
     * they stand in the way; today's file never is. No disk read: the sizes are kept in memory.
     */
    private boolean room(String today, long size) {
        if (total + size > capBytes && total > sizeOf(today)) {
            pruneForCap(today, size);
        }
        return total + size <= capBytes;
    }

    private long sizeOf(String day) {
        Long v = sizeOfDay.get(day);
        return v == null ? 0 : v.longValue();
    }

    private boolean append(String kind, long t, String fields) {
        long n = lastN + 1;
        String line = "{\"n\":" + n + ",\"t\":" + t + ",\"k\":" + Text.q(kind) + (fields.isEmpty() ? "" : "," + fields) + "}";
        String hash = Text.sha256Hex(lastHash + "\n" + line);
        byte[] bytes = (hash + " " + line + "\n").getBytes(StandardCharsets.UTF_8);
        String day = day(clock.getAsLong());
        // Over the cap an event is not written; every other kind is, within the reserve.
        if (!room(day, bytes.length) && ("event".equals(kind) || total + bytes.length > capBytes + reserveBytes)) {
            return false;
        }
        try {
            ensureOpen(day);
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            synchronized (readLock) {
                if (!firstOfDay.containsKey(day)) {
                    firstOfDay.put(day, Long.valueOf(n));
                }
                goodLength += bytes.length;
                lastN = n;
                lastHash = hash;
            }
            lastDay = day;
            total += bytes.length;
            sizeOfDay.put(day, Long.valueOf(goodLength));
            if (!dirty) {
                dirty = true;
                dirtySince = clock.getAsLong();
            }
            if (!stateSaved) {
                trySaveState();
            }
            return true;
        } catch (Throwable e) {
            // half a line may be on disk: cut it, or close so that the next open cuts it
            try {
                if (channel != null) {
                    channel.truncate(goodLength);
                }
            } catch (Throwable ignored) {
                // closed below
            }
            closeChannel();
            return false;
        }
    }

    private void ensureOpen(String day) throws IOException {
        if (channel != null && day.equals(openDay)) {
            return;
        }
        if (!forceNow()) {
            // a day change: the old day's file goes to the disk before anything is written to a new one
            throw new IOException("the record could not be forced");
        }
        closeChannel();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("no record folder");
        }
        File f = new File(dir, day + ".jsonl");
        if (f.isFile()) {
            repairTail(f);
        }
        channel = FileChannel.open(f.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        goodLength = channel.size();
        total += goodLength - sizeOf(day);
        sizeOfDay.put(day, Long.valueOf(goodLength));
        openDay = day;
    }

    /**
     * Forces what was written to the disk. Only then does the last entry count as safe and may an
     * answer name it. A forced write that fails leaves the entries unforced: they are not answered,
     * and the force is tried again in a second.
     */
    private boolean forceNow() {
        if (!dirty) {
            return true;
        }
        try {
            if (failForce) {
                throw new IOException("test fault");
            }
            if (channel != null) {
                channel.force(false);
            } else if (lastDay != null) {
                // the file was closed after a failed write: its earlier entries are forced through a new handle
                try (FileChannel c = FileChannel.open(new File(dir, lastDay + ".jsonl").toPath(), StandardOpenOption.WRITE)) {
                    c.force(false);
                } catch (java.nio.file.NoSuchFileException gone) {
                    // somebody deleted the file: there is nothing to force, and the reader sees the gap
                }
            }
            forces.incrementAndGet();
            dirty = false;
            synchronized (readLock) {
                safeN = lastN;
                safeHash = lastHash;
            }
            return true;
        } catch (Throwable t) {
            forceErrors.incrementAndGet();
            dirtySince = clock.getAsLong();
            return false;
        }
    }

    /** Forced writes that failed so far. */
    public long forceErrors() {
        return forceErrors.get();
    }

    /** The last entry an answer may name: the newest one that is on the disk. */
    public long safeLast() {
        return safeN;
    }

    private void closeChannel() {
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

    static String day(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd");
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    // ---- pruning -------------------------------------------------------------------------------

    /**
     * Deletes day files older than the days kept, then the oldest days while the files are over the
     * cap, and writes the {@code pruned} entry of each. Today's file is never deleted.
     */
    public synchronized int prune() {
        int deleted = 0;
        try {
            long now = clock.getAsLong();
            String cutoff = day(now - keepDays * DAY_MS);
            String today = day(now);
            leaveOldDay(today);
            for (File f : dayFiles()) {
                String d = dayOf(f);
                if (d.compareTo(cutoff) >= 0 || d.equals(today) || d.equals(openDay) || !pruneOne(f, "days")) {
                    break;
                }
                deleted++;
            }
            writeOwed();
            deleted += pruneForCap(today, 0);
            writeOwed();
        } catch (Throwable t) {
            // tried again in an hour
        }
        return deleted;
    }

    /** Before a prune: what was written goes to the disk, and a file of a day that is over is closed. */
    private void leaveOldDay(String today) throws IOException {
        if (!forceNow()) {
            throw new IOException("the record could not be forced"); // nothing is deleted before that
        }
        if (openDay != null && !openDay.equals(today)) {
            closeChannel();
        }
    }

    /** Deletes the oldest days while an entry of this size does not fit under the cap. */
    private int pruneForCap(String today, long size) {
        int deleted = 0;
        try {
            if (total + size <= capBytes) {
                return 0;
            }
            leaveOldDay(today);
            for (File f : dayFiles()) {
                String d = dayOf(f);
                if (total + size <= capBytes || d.compareTo(today) >= 0 || d.equals(openDay) || !pruneOne(f, "cap")) {
                    break;
                }
                deleted++;
            }
        } catch (Throwable t) {
            // tried again with the next entry
        }
        return deleted;
    }

    /**
     * One day goes. Its last number and hash are saved first, so the chain goes on and a
     * {@code pruned} entry can say what went; the file is never deleted when that could not be
     * saved. A start that finds the state saved and the file still there deletes the file.
     */
    private boolean pruneOne(File f, String reason) throws IOException {
        String last = tail(f);
        long oldN = prunedN;
        String oldHash = prunedHash;
        String oldReason = prunedReason;
        if (last != null) {
            long n = numberOf(lineOf(last), -1);
            String h = hashOf(last);
            if (n > prunedN && !h.isEmpty()) {
                prunedN = n;
                prunedHash = h;
                prunedReason = reason;
            }
        }
        if (!trySaveState()) {
            prunedN = oldN;
            prunedHash = oldHash;
            prunedReason = oldReason;
            return false;
        }
        long size = f.length();
        if (!f.delete()) {
            return false;
        }
        String d = dayOf(f);
        total -= sizeOfDay.containsKey(d) ? sizeOf(d) : size;
        sizeOfDay.remove(d);
        synchronized (readLock) {
            firstOfDay.remove(d);
        }
        return true;
    }

    // ---- reading -------------------------------------------------------------------------------

    public String chainId() {
        return chainId;
    }

    public long last() {
        return lastN;
    }

    public String lastHash() {
        return lastHash;
    }

    public long lost() {
        return lostWritten + lostPending.get();
    }

    public long first() {
        synchronized (readLock) {
            long first = Long.MAX_VALUE;
            for (Long v : firstOfDay.values()) {
                first = Math.min(first, v.longValue());
            }
            return first == Long.MAX_VALUE ? prunedN + 1 : first;
        }
    }

    /** {@code "chain_id":..,"first":..,"last":..,"last_hash":..,"lost":..} */
    public String statusFields() {
        long last;
        String hash;
        synchronized (this) {
            forceNow(); // on the asking thread: no save, deploy or message waits for it
        }
        synchronized (readLock) {
            last = safeN;
            hash = safeHash;
        }
        return "\"chain_id\":" + Text.q(chainId) + ",\"first\":" + Math.min(first(), last + 1) + ",\"last\":" + last + ",\"last_hash\":" + Text.q(hash) + ",\"lost\":" + lost();
    }

    /** Bytes of record files read by {@code GET /records} so far. For the tests. */
    public long scanned() {
        return scanned.get();
    }

    /** The newest remembered line start of a day at or below a number. */
    private Hint hint(String day, long upTo) {
        Hint best = null;
        synchronized (readLock) {
            for (Hint h : hints) {
                if (h.day.equals(day) && h.n <= upTo && (best == null || h.n > best.n)) {
                    best = h;
                }
            }
        }
        return best;
    }

    private void remember(String day, long n, long offset) {
        synchronized (readLock) {
            for (Hint h : hints) {
                if (h.day.equals(day) && h.n == n) {
                    return;
                }
            }
            if (hints.size() >= HINTS) {
                hints.poll();
            }
            hints.add(new Hint(day, n, offset));
        }
    }

    /** The number of a stored line ({@code <hash> {"n":123,...}) read from its bytes. */
    private static long numberAt(byte[] a, int from, int to, long fallback) {
        int i = from + 65;
        if (to - from < 71 || a[from + 64] != ' ' || a[i] != '{' || a[i + 1] != '"' || a[i + 2] != 'n' || a[i + 3] != '"' || a[i + 4] != ':') {
            return fallback;
        }
        long n = 0;
        int start = i + 5;
        int j = start;
        for (; j < to && j < start + 19; j++) {
            if (a[j] < '0' || a[j] > '9') {
                break;
            }
            n = n * 10 + (a[j] - '0');
        }
        return j == start ? fallback : n;
    }

    /**
     * The answer of {@code GET /records}: the entries after a number, as they are on disk. Nothing
     * is changed or deleted. A line someone edited is served as it is: the reader checks the chain.
     *
     * <p>A collector asks every few seconds for what follows its last answer, so the place of the
     * last line answered is remembered, in memory only. It is a place to start reading and nothing
     * more: the line found there must carry the remembered number, or the day is read from its
     * start, and every entry answered is taken by the number in the file.
     */
    public String recordsJson(long after, int limit) {
        long last;
        String hash;
        List<String[]> days = new ArrayList<String[]>();
        // No entry leaves the plugin before it is on the disk: what is unforced is forced first, on
        // the asking thread, and the answer ends at the last entry a forced write covered.
        synchronized (this) {
            forceNow();
        }
        synchronized (readLock) {
            last = safeN;
            hash = safeHash;
            for (java.util.Map.Entry<String, Long> e : firstOfDay.entrySet()) {
                days.add(new String[] { e.getKey(), String.valueOf(e.getValue()) });
            }
        }
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"chain_id\":").append(Text.q(chainId)).append(",\"records\":[");
        int count = 0;
        byte[] buf = new byte[1 << 16];
        String seenDay = null;
        long seenN = -1;
        long seenAt = -1;
        String startDay = null;
        long startN = -1;
        long startAt = -1;
        try {
            outer: for (int i = 0; i < days.size(); i++) {
                if (i + 1 < days.size() && Long.parseLong(days.get(i + 1)[1]) <= after + 1) {
                    continue; // every entry of this day is at or before the cursor
                }
                String day = days.get(i)[0];
                File f = new File(dir, day + ".jsonl");
                if (!f.isFile()) {
                    continue;
                }
                long position = Long.parseLong(days.get(i)[1]) - 1;
                long offset = 0;
                Hint h = hint(day, after);
                try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                    if (h != null && h.offset > 0 && h.offset < raf.length()) {
                        // trusted only when a line starts there and carries the remembered number
                        raf.seek(h.offset - 1);
                        int got = raf.read(buf, 0, 128);
                        if (got > 71 && buf[0] == '\n' && numberAt(buf, 1, got, -1) == h.n) {
                            offset = h.offset;
                            position = h.n - 1;
                        }
                    }
                    raf.seek(offset);
                    byte[] carry = new byte[0];
                    long lineStart = offset;
                    for (int got = raf.read(buf); got > 0; got = raf.read(buf)) {
                        scanned.addAndGet(got);
                        int from = 0;
                        for (int j = 0; j < got; j++) {
                            if (buf[j] != '\n') {
                                continue;
                            }
                            byte[] a = buf;
                            int start = from;
                            int end = j;
                            if (carry.length > 0) {
                                a = Arrays.copyOf(carry, carry.length + j - from);
                                System.arraycopy(buf, from, a, carry.length, j - from);
                                start = 0;
                                end = a.length;
                                carry = new byte[0];
                            }
                            long at = lineStart;
                            lineStart += end - start + 1;
                            from = j + 1;
                            position = numberAt(a, start, end, position + 1);
                            if (position > last) {
                                break outer;
                            }
                            if (position <= after) {
                                startDay = day;
                                startN = position;
                                startAt = at;
                            } else {
                                if (count >= limit) {
                                    break outer;
                                }
                                String stored = new String(a, start, end - start, StandardCharsets.UTF_8);
                                if (count++ > 0) {
                                    sb.append(',');
                                }
                                sb.append("{\"line\":").append(Text.q(lineOf(stored))).append(",\"hash\":").append(Text.q(hashOf(stored))).append('}');
                            }
                            seenDay = day;
                            seenN = position;
                            seenAt = at;
                        }
                        if (from < got) {
                            int keep = carry.length;
                            carry = Arrays.copyOf(carry, keep + got - from);
                            System.arraycopy(buf, from, carry, keep, got - from);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            // what could be read is answered; the reader sees the gap
        }
        if (startDay != null && startN > 0) {
            remember(startDay, startN, startAt); // where this answer began: the same question again
        }
        if (seenDay != null && seenN > 0) {
            remember(seenDay, seenN, seenAt); // the last line read: the next question starts there
        }
        sb.append("],\"last\":").append(last).append(",\"last_hash\":").append(Text.q(hash)).append('}');
        return sb.toString();
    }
}
