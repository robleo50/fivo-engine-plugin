/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Takes a rule set only when Fivo signed it: Ed25519 over {@code "fivo.rules.v1\n" + text}, checked
 * with the public key file put beside the plugin at installation. Keeps the last good set on disk
 * with its signature and checks it again at start. Every answer leaves a record.
 */
public final class RulesKeeper {
    public static final String CONTEXT = "fivo.rules.v1\n";
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] SPKI_HEAD = { 0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00 };

    public static final class Answer {
        public final boolean accepted;
        public final Long version;
        public final String reason;

        Answer(boolean accepted, Long version, String reason) {
            this.accepted = accepted;
            this.version = version;
            this.reason = reason;
        }

        public String json() {
            return accepted ? "{\"accepted\":true,\"version\":" + version + "}" : "{\"accepted\":false,\"reason\":" + Text.q(reason) + "}";
        }
    }

    private final File storeFile;
    private final File[] keyFiles;
    private final Supplier<String> serverId;
    private final RecordStore records;
    private final LongSupplier clock;
    private volatile RuleSet current;
    private volatile long receivedAt;

    public RulesKeeper(File base, File[] keyFiles, Supplier<String> serverId, RecordStore records, LongSupplier clock) {
        this.storeFile = new File(base, "rules.json");
        this.keyFiles = keyFiles;
        this.serverId = serverId;
        this.records = records;
        this.clock = clock;
    }

    public RuleSet current() {
        return current;
    }

    /** {@code {"version":..,"received_at":..}} or {@code null}. */
    public String statusJson() {
        RuleSet rs = current;
        return rs == null ? "null" : "{\"version\":" + rs.version + ",\"received_at\":" + receivedAt + "}";
    }

    /** The public key, or null: no file, or not an Ed25519 public key. */
    Ed25519PublicKeyParameters key() {
        for (File f : keyFiles) {
            try {
                if (f == null || !f.isFile() || f.length() > 4096) {
                    continue;
                }
                String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                String body = text.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
                byte[] raw = Base64.getDecoder().decode(body.replace('-', '+').replace('_', '/').replaceAll("=+$", ""));
                if (raw.length == 44) {
                    for (int i = 0; i < SPKI_HEAD.length; i++) {
                        if (raw[i] != SPKI_HEAD[i]) {
                            throw new IllegalArgumentException();
                        }
                    }
                    return new Ed25519PublicKeyParameters(raw, 12);
                }
                if (raw.length == 32) {
                    return new Ed25519PublicKeyParameters(raw, 0);
                }
            } catch (Throwable t) {
                // not a key: the next place
            }
        }
        return null;
    }

    private static boolean verify(Ed25519PublicKeyParameters key, String text, String sig) {
        try {
            byte[] signature = Base64.getUrlDecoder().decode(sig.replaceAll("=+$", ""));
            if (signature.length != 64) {
                return false;
            }
            byte[] message = (CONTEXT + text).getBytes(StandardCharsets.UTF_8);
            Ed25519Signer verifier = new Ed25519Signer();
            verifier.init(false, key);
            verifier.update(message, 0, message.length);
            return verifier.verifySignature(signature);
        } catch (Throwable t) {
            return false;
        }
    }

    private RuleSet check(String text, String sig, long floor) throws RuleSet.Refused {
        Ed25519PublicKeyParameters key = key();
        if (key == null) {
            throw new RuleSet.Refused("no_key");
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new RuleSet.Refused("too_large");
        }
        if (!verify(key, text, sig)) {
            throw new RuleSet.Refused("bad_signature");
        }
        RuleSet rs = RuleSet.parse(text);
        if (!rs.serverId.equals(serverId.get())) {
            throw new RuleSet.Refused("wrong_server");
        }
        if (!"watch".equals(rs.mode)) {
            throw new RuleSet.Refused("bad_mode");
        }
        if (rs.version <= floor) {
            throw new RuleSet.Refused("old_version");
        }
        return rs;
    }

    /** At start: the set on disk counts only if its signature still holds. */
    public synchronized void load() {
        if (!storeFile.isFile()) {
            return;
        }
        String reason;
        try {
            JsonNode stored = JSON.readTree(new String(Files.readAllBytes(storeFile.toPath()), StandardCharsets.UTF_8));
            RuleSet rs = check(stored.path("text").asText(""), stored.path("sig").asText(""), Long.MIN_VALUE);
            current = rs;
            receivedAt = stored.path("received_at").asLong(0);
            return;
        } catch (RuleSet.Refused e) {
            reason = "stored_" + e.reason;
        } catch (Throwable t) {
            reason = "stored_unreadable";
        }
        final String why = reason;
        records.offer("rules", "rules", () -> "\"version\":null,\"accepted\":false,\"reason\":" + Text.q(why));
    }

    /** {@code POST /rules}: the body is {@code {"text": "...", "sig": "..."}}. */
    public synchronized Answer submit(String body) {
        Answer answer;
        try {
            if (body == null || body.length() > MAX_BYTES + MAX_BYTES / 2) {
                throw new RuleSet.Refused(body == null ? "bad_request" : "too_large");
            }
            String text;
            String sig;
            try {
                JsonNode root = JSON.readTree(body);
                if (root == null || !root.path("text").isTextual() || !root.path("sig").isTextual()) {
                    throw new RuleSet.Refused("bad_request");
                }
                text = root.path("text").asText();
                sig = root.path("sig").asText();
            } catch (RuleSet.Refused e) {
                throw e;
            } catch (Throwable t) {
                throw new RuleSet.Refused("bad_request");
            }
            RuleSet now = current;
            RuleSet rs = check(text, sig, now == null ? Long.MIN_VALUE : now.version);
            long at = clock.getAsLong();
            try {
                File tmp = new File(storeFile.getParentFile(), "rules.json.tmp");
                storeFile.getParentFile().mkdirs();
                Files.write(tmp.toPath(), ("{\"text\":" + Text.q(text) + ",\"sig\":" + Text.q(sig) + ",\"received_at\":" + at + "}\n").getBytes(StandardCharsets.UTF_8));
                Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable t) {
                throw new RuleSet.Refused("not_stored");
            }
            current = rs;
            receivedAt = at;
            answer = new Answer(true, Long.valueOf(rs.version), null);
        } catch (RuleSet.Refused e) {
            answer = new Answer(false, null, e.reason);
        } catch (Throwable t) {
            answer = new Answer(false, null, "error");
        }
        final Answer a = answer;
        records.offer("rules", "rules", () -> "\"version\":" + Text.n(a.version) + ",\"accepted\":" + a.accepted + ",\"reason\":" + Text.q(a.reason));
        return answer;
    }
}
