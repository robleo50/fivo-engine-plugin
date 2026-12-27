/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The fixed rules a saved channel is checked against. Watch only: a hit is recorded, nothing is
 * refused. The input is the channel's settings in plain maps, so the rules run without an engine.
 */
public final class Guard {
    private Guard() {
    }

    public static final String OUTSIDE_NO_TLS = "outside_no_tls";
    public static final String NEW_OUTSIDE_ADDRESS = "new_outside_address";
    public static final String TLS_CHECKS_OFF = "tls_checks_off";
    public static final String RETENTION_SHORT = "retention_short";
    public static final String BROKEN_ROUTE = "broken_route";
    public static final String ADDRESS_AT_RUN_TIME = "address_at_run_time";

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-f:.]*:[0-9a-f:.]*$");

    public static final class Connector {
        /** The connector's number in the channel: 0 is the source. */
        public int number;
        public String transport;
        public Map<String, Object> properties;
    }

    public static final class Input {
        public String channelId;
        public Integer pruneMetaDataDays;
        public Integer pruneContentDays;
        public final List<Connector> connectors = new ArrayList<Connector>();
    }

    public static final class Hit {
        public final String code;
        public final Integer connector;

        Hit(String code, Integer connector) {
            this.code = code;
            this.connector = connector;
        }
    }

    public static String json(List<Hit> hits) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < hits.size(); i++) {
            sb.append(i == 0 ? "" : ",").append("{\"code\":").append(Text.q(hits.get(i).code)).append(",\"connector\":").append(Text.n(hits.get(i).connector)).append('}');
        }
        return sb.append(']').toString();
    }

    /** The hits of one saved channel. Without a rule set nothing can be judged: no hit. */
    public static List<Hit> evaluate(Input in, RuleSet rules, Predicate<String> channelExists) {
        List<Hit> hits = new ArrayList<Hit>();
        if (rules == null || in == null) {
            return hits;
        }
        if (rules.on(RETENTION_SHORT) && rules.minPruneDays > 0 && (below(in.pruneMetaDataDays, rules.minPruneDays) || below(in.pruneContentDays, rules.minPruneDays))) {
            hits.add(new Hit(RETENTION_SHORT, null));
        }
        for (Connector c : in.connectors) {
            Map<String, Object> props = c.properties;
            if (props == null) {
                continue;
            }
            Integer number = Integer.valueOf(c.number);
            // a route to another channel
            String target = Encryption.str(props.get("channelId"));
            if (target != null && props.containsKey("channelTemplate")) {
                if (target.contains("${")) {
                    add(hits, rules, ADDRESS_AT_RUN_TIME, number);
                } else if (!"none".equals(target) && !target.trim().isEmpty() && !channelExists.test(target)) {
                    add(hits, rules, BROKEN_ROUTE, number);
                }
                continue;
            }
            Encryption.Address a = Encryption.address(props);
            if (a == null) {
                continue;
            }
            if (a.runTime) {
                add(hits, rules, ADDRESS_AT_RUN_TIME, number);
                continue;
            }
            Map<String, Object> block = Encryption.tlsBlock(props);
            if (Boolean.TRUE.equals(Encryption.bool(block.get("isTlsManagerEnabled")))) {
                boolean hostnameOff = Boolean.FALSE.equals(Encryption.bool(block.get("isHostnameVerificationEnabled")));
                boolean revocationOff = "DISABLED".equals(block.get("crlMode")) && "DISABLED".equals(block.get("ocspMode"));
                if (hostnameOff || revocationOff) {
                    add(hits, rules, TLS_CHECKS_OFF, number);
                }
            }
            if (inside(a.host, rules.inside)) {
                continue;
            }
            if (rules.carriesPatientData(in.channelId) && Boolean.FALSE.equals(Encryption.pluginTls(c.transport, props))) {
                add(hits, rules, OUTSIDE_NO_TLS, number);
            }
            if (!approved(in.channelId, a, rules)) {
                add(hits, rules, NEW_OUTSIDE_ADDRESS, number);
            }
        }
        return hits;
    }

    private static void add(List<Hit> hits, RuleSet rules, String code, Integer number) {
        if (rules.on(code)) {
            hits.add(new Hit(code, number));
        }
    }

    private static boolean below(Integer days, int min) {
        return days != null && days.intValue() < min;
    }

    static boolean approved(String channelId, Encryption.Address a, RuleSet rules) {
        for (RuleSet.Approved ok : rules.approved) {
            if (ok.channelId != null && !ok.channelId.equalsIgnoreCase(channelId)) {
                continue;
            }
            if (!ok.host.equals(a.host)) {
                continue;
            }
            if (ok.port == null || ok.port.equals(a.port)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Inside the network: this machine, or an entry of the rule set's list (a CIDR block for an
     * address, a host suffix for a name). A name is never looked up: the plugin opens no connection.
     */
    static boolean inside(String host, List<String> list) {
        if (host == null) {
            return true;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h)) {
            return true;
        }
        byte[] ip = ip(h);
        if (ip != null) {
            if (InetAddressHolder.loopback(ip)) {
                return true;
            }
            for (String entry : list) {
                int slash = entry.indexOf('/');
                byte[] net = ip(slash < 0 ? entry : entry.substring(0, slash));
                if (net == null || net.length != ip.length) {
                    continue;
                }
                int bits;
                try {
                    bits = slash < 0 ? net.length * 8 : Integer.parseInt(entry.substring(slash + 1));
                } catch (NumberFormatException e) {
                    continue;
                }
                if (bits < 0 || bits > net.length * 8) {
                    continue;
                }
                if (sameNet(ip, net, bits)) {
                    return true;
                }
            }
            return false;
        }
        for (String entry : list) {
            if (entry.indexOf('/') >= 0 || ip(entry) != null) {
                continue;
            }
            String suffix = entry.startsWith(".") ? entry.substring(1) : entry;
            if (!suffix.isEmpty() && (h.equals(suffix) || h.endsWith("." + suffix))) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameNet(byte[] a, byte[] b, int bits) {
        for (int i = 0; i < a.length && bits > 0; i++, bits -= 8) {
            int mask = bits >= 8 ? 0xff : (0xff << (8 - bits)) & 0xff;
            if ((a[i] & mask) != (b[i] & mask)) {
                return false;
            }
        }
        return true;
    }

    /** The bytes of an address written as numbers, or null for a name. Never a lookup. */
    static byte[] ip(String s) {
        try {
            if (IPV4.matcher(s).matches()) {
                String[] parts = s.split("\\.");
                byte[] b = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int v = Integer.parseInt(parts[i]);
                    if (v > 255) {
                        return null;
                    }
                    b[i] = (byte) v;
                }
                return b;
            }
            if (IPV6.matcher(s).matches()) {
                return InetAddress.getByName(s).getAddress(); // a literal: no lookup happens
            }
        } catch (Exception e) {
            // a name
        }
        return null;
    }

    private static final class InetAddressHolder {
        static boolean loopback(byte[] ip) {
            if (ip.length == 4) {
                return (ip[0] & 0xff) == 127;
            }
            for (int i = 0; i < 15; i++) {
                if (ip[i] != 0) {
                    return false;
                }
            }
            return ip[15] == 1;
        }
    }
}
