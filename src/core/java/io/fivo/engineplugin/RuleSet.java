/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** A rule set as Fivo signed it. Read only after its signature was checked. */
public final class RuleSet {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A refusal, with the fixed reason code of the answer and the record. */
    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        public final String reason;

        public Refused(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }
    }

    public static final class Approved {
        public final String channelId;
        public final String host;
        public final Integer port;

        Approved(String channelId, String host, Integer port) {
            this.channelId = channelId;
            this.host = host;
            this.port = port;
        }
    }

    public long version;
    public String serverId;
    public String mode;
    public int minPruneDays;
    public final Map<String, Boolean> rules = new HashMap<String, Boolean>();
    public final List<String> inside = new ArrayList<String>();
    public final List<Approved> approved = new ArrayList<Approved>();
    public final Map<String, Boolean> phi = new HashMap<String, Boolean>();

    /** Reads the signed text. Throws {@code bad_format} for anything it does not know. */
    public static RuleSet parse(String text) throws Refused {
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (Throwable t) {
            throw new Refused("bad_format");
        }
        if (root == null || !root.isObject() || !root.path("format").isIntegralNumber() || root.path("format").asLong() != 1) {
            throw new Refused("bad_format");
        }
        RuleSet rs = new RuleSet();
        if (!root.path("version").isIntegralNumber() || !root.path("server_id").isTextual() || !root.path("mode").isTextual()) {
            throw new Refused("bad_format");
        }
        rs.version = root.path("version").asLong();
        rs.serverId = root.path("server_id").asText();
        rs.mode = root.path("mode").asText();
        rs.minPruneDays = root.path("min_prune_days").asInt(0);
        for (Iterator<Map.Entry<String, JsonNode>> it = root.path("rules").fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode v = e.getValue();
            rs.rules.put(e.getKey(), Boolean.valueOf(v.isBoolean() ? v.asBoolean() : "on".equals(v.asText())));
        }
        for (JsonNode n : root.path("inside")) {
            if (n.isTextual() && !n.asText().trim().isEmpty()) {
                rs.inside.add(n.asText().trim().toLowerCase(Locale.ROOT));
            }
        }
        for (JsonNode n : root.path("approved")) {
            if (n.path("host").isTextual()) {
                rs.approved.add(new Approved(n.path("channel_id").isTextual() ? n.path("channel_id").asText().toLowerCase(Locale.ROOT) : null, n.path("host").asText().trim().toLowerCase(Locale.ROOT), n.path("port").isIntegralNumber() ? Integer.valueOf(n.path("port").asInt()) : null));
            }
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = root.path("channels").fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode v = e.getValue().isObject() ? e.getValue().path("phi") : e.getValue();
            // only a plain "false" says a channel carries no patient data
            rs.phi.put(e.getKey().toLowerCase(Locale.ROOT), Boolean.valueOf(!(v.isBoolean() && !v.asBoolean())));
        }
        return rs;
    }

    /** A rule is on unless the set switches it off. */
    public boolean on(String code) {
        Boolean v = rules.get(code);
        return v == null || v.booleanValue();
    }

    /** A channel the set does not name counts as carrying patient data. */
    public boolean carriesPatientData(String channelId) {
        Boolean v = channelId == null ? null : phi.get(channelId.toLowerCase(Locale.ROOT));
        return v == null || v.booleanValue();
    }
}
