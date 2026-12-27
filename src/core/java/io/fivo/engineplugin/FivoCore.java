/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The plugin without the engine: the record, the rules, the lineage store, the switch file and the
 * five answers. The engine classes call in here; nothing in here calls an engine class, so all of
 * it runs in the unit tests.
 */
public final class FivoCore {
    public static final String VERSION = "0.1.0";

    /** What the plugin asks the engine. */
    public interface Engine {
        String serverId();

        String version();

        /** True when the running channel controller is the plugin's. */
        boolean holdsChannelController();

        /** True when the running engine controller is the plugin's. */
        boolean holdsEngineController();

        boolean channelExists(String channelId);
    }

    public static final class Answer {
        public final int status;
        public final String body;

        Answer(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    /** Engine event names the plugin records, each with its fixed code. Nothing else is copied. */
    private static final Map<String, String> ACTIONS = new HashMap<String, String>();
    static {
        String[] table = { "Login", "login", "Logout", "logout", "Logged out due to inactivity", "logout_inactive",
                "Get message content", "message_view", "Accessed PHI", "message_view", "Get attachment", "attachment_view", "Export Attachment", "attachment_export",
                "Successfully exported messages", "message_export", "Get messages by page limit", "message_search", "Queried PHI", "message_search",
                "Export message", "message_export", "Export all messages", "message_export", "Remove message", "message_remove", "Remove messages", "message_remove",
                "Remove all messages", "message_remove", "Reprocess messages", "message_reprocess", "Process messages", "message_send", "Import message", "message_import",
                "Import messages on the server", "message_import", "Set server settings", "settings_change", "Set server configuration", "configuration_restore",
                "Set global scripts", "global_scripts_change", "Set configuration map", "configuration_map_change", "Create new user", "user_create", "Update user", "user_change",
                "Update a user's password", "user_password_change", "Remove user", "user_remove", "Install extension", "extension_install", "Uninstall extension", "extension_remove",
                "Enable or disable an extension", "extension_switch", "Update code template", "code_template_change", "Update code template libraries", "code_template_change",
                "Update code templates and libraries", "code_template_change", "Remove code template", "code_template_remove", "Remove channel", "channel_remove",
                "Remove channels", "channel_remove", "Set channel enabled flag", "channel_enable_change", "Undeploy channels", "channel_undeploy", "Create alert", "alert_change",
                "Update alert", "alert_change", "Remove alert", "alert_change", "Enable alert", "alert_change", "Disable alert", "alert_change", "Export all events", "events_export",
                "Remove all events", "events_remove" };
        for (int i = 0; i < table.length; i += 2) {
            ACTIONS.put(table[i], table[i + 1]);
        }
    }

    public static String action(String eventName) {
        return eventName == null ? null : ACTIONS.get(eventName);
    }

    private final File base;
    private final File switchFile;
    private final Engine engine;
    private final LongSupplier clock;
    public final RecordStore records;
    public final RulesKeeper rules;
    public final LineageStore lineage;
    private final long startedAt;
    private final Map<String, Long> lastError = new ConcurrentHashMap<String, Long>();
    private final Map<String, String> faults = new ConcurrentHashMap<String, String>();
    public final AtomicLong handoffs = new AtomicLong();
    public final AtomicLong handoffNanos = new AtomicLong();
    public final AtomicLong handoffMaxNanos = new AtomicLong();
    public final AtomicLong saves = new AtomicLong();
    public final AtomicLong saveNanos = new AtomicLong();
    public final AtomicLong hookErrors = new AtomicLong();
    private volatile boolean enabled = true;
    private volatile long switchRead;
    private Thread keeper;
    private volatile boolean running;

    public FivoCore(File appData, File extensionDir, Engine engine, LongSupplier clock) {
        this.base = new File(appData, "fivo");
        this.switchFile = new File(appData, "fivo.properties");
        this.engine = engine;
        this.clock = clock;
        Properties p = readSwitch();
        this.enabled = !"false".equalsIgnoreCase(p.getProperty("enabled", "true").trim());
        int capacity = number(p, "queue.capacity", 10000);
        // test.record.*: test only, so that a harness reaches the cap with a few entries
        int capKb = number(p, "test.record.cap_kb", 0);
        int reserveKb = number(p, "test.record.reserve_kb", 0);
        long cap = capKb > 0 ? capKb * 1024L : number(p, "record.cap_mb", 2048) * 1024L * 1024L;
        long reserve = reserveKb > 0 ? reserveKb * 1024L : RecordStore.DEFAULT_RESERVE;
        this.records = new RecordStore(base, capacity, number(p, "record.keep_days", 30), cap, reserve, clock);
        this.lineage = new LineageStore(base, capacity, number(p, "lineage.keep_days", 30), number(p, "lineage.cap_mb", 2048) * 1024L * 1024L, clock);
        this.rules = new RulesKeeper(base, new File[] { extensionDir == null ? null : new File(extensionDir, "fivo-public-key.txt"), new File(base, "fivo-public-key.txt") }, engine::serverId, records, clock);
        this.startedAt = clock.getAsLong();
    }

    private static int number(Properties p, String key, int fallback) {
        try {
            int v = Integer.parseInt(p.getProperty(key, "").trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private Properties readSwitch() {
        Properties p = new Properties();
        try {
            if (switchFile.isFile()) {
                try (FileInputStream in = new FileInputStream(switchFile)) {
                    p.load(in);
                }
            }
        } catch (Throwable t) {
            // an unreadable switch file changes nothing
        }
        return p;
    }

    /** Reads the switch file, at most once a second, and records a change of the switch. */
    public void checkSwitch() {
        long now = System.nanoTime();
        if (switchRead != 0 && now - switchRead < 1000000000L) {
            return;
        }
        switchRead = now;
        Properties p = readSwitch();
        boolean on = !"false".equalsIgnoreCase(p.getProperty("enabled", "true").trim());
        faults.clear();
        for (String name : p.stringPropertyNames()) {
            if (name.startsWith("test.fault.")) {
                faults.put(name.substring(11), p.getProperty(name).trim());
            }
        }
        if (on != enabled) {
            enabled = on;
            records.offer("switch", "switch", () -> "\"on\":" + on);
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** Test only (key {@code test.fault.<hook>} of the switch file): the hook's own work fails. */
    public void fault(String hook) {
        String f = faults.get(hook);
        if (f == null) {
            return;
        }
        if ("error".equals(f)) {
            throw new LinkageError("test fault");
        }
        throw new IllegalStateException("test fault");
    }

    public String guardState() {
        return !enabled ? "off" : engine.holdsChannelController() ? "watch" : "taken";
    }

    public String lineageState() {
        return !enabled ? "off" : engine.holdsEngineController() ? "on" : "taken";
    }

    public void start() {
        records.open();
        records.start();
        rules.load();
        lineage.start();
        final String guard = guardState();
        final String lin = lineageState();
        records.offer("start", "start", () -> "\"plugin\":" + Text.q(VERSION) + ",\"engine\":" + Text.q(engine.version()) + ",\"guard\":" + Text.q(guard) + ",\"lineage\":" + Text.q(lin));
        running = true;
        keeper = new Thread(() -> {
            long lastCounters = 0;
            while (running) {
                try {
                    Thread.sleep(1000);
                    checkSwitch();
                    if (System.nanoTime() - lastCounters > 5000000000L) {
                        lastCounters = System.nanoTime();
                        writeCounters();
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable t) {
                    // tried again in a second
                }
            }
        }, "fivo-keeper");
        keeper.setDaemon(true);
        keeper.start();
    }

    public void stop() {
        running = false;
        if (keeper != null) {
            keeper.interrupt();
        }
        writeCounters();
        records.stop();
        lineage.stop();
    }

    /** Numbers only, for the person at the engine's server: {@code appdata/fivo/counters.json}. */
    public String countersJson() {
        return "{\"handoffs\":" + handoffs.get() + ",\"handoff_nanos\":" + handoffNanos.get() + ",\"handoff_max_nanos\":" + handoffMaxNanos.get() + ",\"saves\":" + saves.get() + ",\"save_nanos\":" + saveNanos.get() + ",\"lineage_written\":" + lineage.written() + ",\"lineage_lost\":" + lineage.lost() + ",\"records_lost\":" + records.lost() + ",\"force_errors\":" + records.forceErrors() + ",\"hook_errors\":" + hookErrors.get() + "}";
    }

    private void writeCounters() {
        try {
            Files.write(new File(base, "counters.json").toPath(), (countersJson() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            // only numbers for a person; never worth an error
        }
    }

    // ---- hooks ---------------------------------------------------------------------------------

    /** A hook of the plugin failed. The engine's own work was done before; this leaves a record. */
    public void hookError(String hook, Throwable t) {
        try {
            hookErrors.incrementAndGet();
            long now = System.nanoTime();
            Long last = lastError.get(hook);
            if (last != null && now - last.longValue() < 60000000000L) {
                return; // one record a minute for each hook; the counter has them all
            }
            lastError.put(hook, Long.valueOf(now));
            final String error = Text.errorName(t);
            records.offer("guard_error", hook, () -> "\"hook\":" + Text.q(hook) + ",\"error\":" + Text.q(error));
        } catch (Throwable ignored) {
            // nothing may leave a hook
        }
    }

    /**
     * After the engine stored a channel. {@code input} is read on the writer thread, never on the
     * thread that saves.
     */
    public void saved(String channelId, Integer user, boolean system, int revision, boolean isNew, Supplier<Guard.Input> input) {
        if (!enabled) {
            return;
        }
        fault("save");
        final String channel = Text.channelId(channelId);
        records.offer("save", "save", () -> {
            fault("save_check");
            List<Guard.Hit> hits = Guard.evaluate(input.get(), rules.current(), engine::channelExists);
            return "\"user\":" + Text.n(user) + ",\"system\":" + system + ",\"channel\":" + Text.q(channel) + ",\"revision\":" + revision + ",\"new\":" + isNew + ",\"hits\":" + Guard.json(hits);
        });
    }

    public void deployed(Collection<String> channelIds, Integer user, boolean system) {
        if (!enabled || channelIds == null) {
            return;
        }
        fault("deploy");
        for (String id : channelIds) {
            final String channel = Text.channelId(id);
            records.offer("deploy", "deploy", () -> "\"user\":" + Text.n(user) + ",\"system\":" + system + ",\"channel\":" + Text.q(channel));
        }
    }

    /** An engine event: its name as a fixed code, its result, the user's number, the channel's id. */
    public void event(String name, boolean ok, Integer user, String channelId) {
        if (!enabled) {
            return;
        }
        fault("event");
        final String action = action(name);
        if (action == null) {
            return;
        }
        final String channel = Text.channelId(channelId);
        records.offer("event", "event", () -> "\"user\":" + Text.n(user) + ",\"action\":" + Text.q(action) + ",\"ok\":" + ok + ",\"channel\":" + Text.q(channel));
    }

    public void handoff(byte kind, String sourceChannel, Long sourceMessage, String targetChannel, Long targetMessage, long startNanos) {
        if (!enabled) {
            return;
        }
        fault("handoff");
        String target = Text.channelId(targetChannel);
        if (target != null && targetMessage != null) {
            String source = Text.channelId(sourceChannel);
            lineage.offer(kind, source == null ? null : UUID.fromString(source), source == null ? null : sourceMessage, UUID.fromString(target), targetMessage.longValue());
        }
        long spent = System.nanoTime() - startNanos;
        handoffs.incrementAndGet();
        handoffNanos.addAndGet(spent);
        if (spent > handoffMaxNanos.get()) {
            handoffMaxNanos.set(spent);
        }
    }

    // ---- the five calls ------------------------------------------------------------------------

    public String statusJson() {
        return "{\"format\":1,\"plugin_version\":" + Text.q(VERSION) + ",\"engine_version\":" + Text.q(engine.version()) + ",\"server_id\":" + Text.q(engine.serverId()) + ",\"guard\":" + Text.q(guardState()) + ",\"lineage\":" + Text.q(lineageState()) + ",\"lineage_lost\":" + lineage.lost() + ",\"rules\":" + rules.statusJson() + ",\"record\":{" + records.statusFields() + "},\"started_at\":" + startedAt + "}";
    }

    private static final Answer BAD = new Answer(400, "{\"error\":\"bad_request\"}");

    private static Long whole(String s, Long fallback) {
        if (s == null || s.isEmpty()) {
            return fallback;
        }
        try {
            return s.matches("\\d{1,18}") ? Long.valueOf(s) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public Answer records(String after, String limit) {
        Long a = whole(after, Long.valueOf(0));
        Long l = whole(limit, Long.valueOf(100));
        if (a == null || l == null || l.longValue() < 1 || l.longValue() > 500) {
            return BAD;
        }
        return new Answer(200, records.recordsJson(a.longValue(), l.intValue()));
    }

    public Answer rules(String body) {
        RulesKeeper.Answer a = rules.submit(body);
        return new Answer(a.accepted ? 200 : 400, a.json());
    }

    public Answer lineage(boolean next, String channelId, String messageId, String limit) {
        String id = Text.channelId(channelId);
        Long m = whole(messageId, null);
        Long l = whole(limit, Long.valueOf(50));
        if (id == null || m == null || l == null || l.longValue() < 1 || l.longValue() > 200) {
            return BAD;
        }
        return new Answer(200, lineage.find(next, UUID.fromString(id), m.longValue(), l.intValue(), 2000).json());
    }
}
