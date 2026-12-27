/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.net.URI;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Encrypted or not" for one connector, from its named settings only.
 *
 * {@link #fivoTls} is Fivo's own rule (packages/engine-connector/src/reads/channel.ts, endpoint),
 * written again in Java; the cases in vectors/ run through both and must agree. {@link #pluginTls}
 * is what the guard uses: the same rule, plus what the plugin can see and Fivo's rule cannot (see
 * the README, "Where the plugin sees more").
 */
public final class Encryption {
    private Encryption() {
    }

    public static final String TLS_BLOCK = "org.openintegrationengine.tlsmanager.shared.properties.TLSConnectorProperties";
    private static final Set<String> TLS_SCHEMES = new HashSet<String>(Arrays.asList("https", "sftp", "ftps", "ldaps", "wss", "smtps", "imaps"));
    private static final Set<String> PLAIN_SCHEMES = new HashSet<String>(Arrays.asList("http", "ftp", "ldap", "ws", "smtp", "tcp", "mllp"));
    private static final Pattern SCHEME = Pattern.compile("^([a-z][a-z0-9+.-]*)://", Pattern.CASE_INSENSITIVE);
    private static final Pattern HOST_PORT = Pattern.compile("^([A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+\\])(?::(\\d{1,5}))?$");

    /** What a connector points at. */
    public static final class Address {
        /** The setting holds {@code ${...}}: the address is made when a message passes. */
        public boolean runTime;
        /** Null: no address the guard can judge (a folder, a database URL, nothing). */
        public String host;
        public Integer port;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : java.util.Collections.<String, Object>emptyMap();
    }

    /** A string, or a number as text; anything else is nothing. As Fivo's {@code str}. */
    static String str(Object o) {
        if (o instanceof String) {
            return (String) o;
        }
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
        }
        return null;
    }

    static Boolean bool(Object o) {
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        if ("true".equals(o)) {
            return Boolean.TRUE;
        }
        if ("false".equals(o)) {
            return Boolean.FALSE;
        }
        return null;
    }

    static Integer integer(Object o) {
        try {
            if (o instanceof Number) {
                return Integer.valueOf((int) ((Number) o).doubleValue());
            }
            if (o instanceof String && !((String) o).trim().isEmpty()) {
                return Integer.valueOf((int) Double.parseDouble(((String) o).trim()));
            }
        } catch (NumberFormatException e) {
            // not a number
        }
        return null;
    }

    private static String rawHost(Map<String, Object> props) {
        Map<String, Object> listener = map(props.get("listenerConnectorProperties"));
        Object[] order = { listener.get("host"), props.get("remoteAddress"), props.get("smtpHost"), props.get("wsdlUrl"), props.get("locationURI"), props.get("host"), props.get("url") };
        for (Object o : order) {
            String s = str(o);
            if (s != null) {
                return s;
            }
        }
        return null;
    }

    /** Fivo's rule: true, false, or null when the settings do not say. */
    public static Boolean fivoTls(Map<String, Object> props) {
        Boolean tls = null;
        String rawHost = rawHost(props);
        if (rawHost != null) {
            Matcher m = SCHEME.matcher(rawHost);
            if (m.find()) {
                String scheme = m.group(1).toLowerCase(Locale.ROOT);
                if (TLS_SCHEMES.contains(scheme)) {
                    tls = Boolean.TRUE;
                } else if (PLAIN_SCHEMES.contains(scheme)) {
                    tls = Boolean.FALSE;
                }
            }
        }
        String fileScheme = str(props.get("scheme"));
        if (fileScheme != null) {
            fileScheme = fileScheme.toLowerCase(Locale.ROOT);
            if (TLS_SCHEMES.contains(fileScheme)) {
                tls = Boolean.TRUE;
            } else if ("ftp".equals(fileScheme)) {
                tls = Boolean.FALSE;
            }
        }
        String secure = str(props.get("smtpSecure"));
        if (secure != null) {
            secure = secure.toLowerCase(Locale.ROOT);
            if ("ssl".equals(secure) || "tls".equals(secure)) {
                tls = Boolean.TRUE;
            } else if ("none".equals(secure)) {
                tls = Boolean.FALSE;
            }
        }
        Boolean useSsl = bool(props.get("useSsl"));
        if (useSsl == null) {
            useSsl = bool(props.get("ssl"));
        }
        if (useSsl == null) {
            useSsl = bool(props.get("secure"));
        }
        if (useSsl != null) {
            tls = useSsl;
        }
        return tls;
    }

    /** The TLS manager's settings of a connector, or an empty map. */
    static Map<String, Object> tlsBlock(Map<String, Object> props) {
        return map(map(props.get("pluginProperties")).get(TLS_BLOCK));
    }

    static boolean isTcp(String transport, Map<String, Object> props) {
        return (transport != null && transport.startsWith("TCP ")) || props.containsKey("transmissionModeProperties");
    }

    /** Fivo's rule, plus the TCP connector and the mail sender, which that rule cannot judge. */
    public static Boolean pluginTls(String transport, Map<String, Object> props) {
        Boolean tls = fivoTls(props);
        if (isTcp(transport, props)) {
            // the engine's TCP connector speaks TLS only through the TLS manager's settings
            return Boolean.valueOf(Boolean.TRUE.equals(bool(tlsBlock(props).get("isTlsManagerEnabled"))));
        }
        if (props.containsKey("schemeProperties") || props.containsKey("fileFilter") || props.containsKey("outputPattern")) {
            // a file connector: its scheme says it. Its "secure" switch belongs to WebDAV alone,
            // and is on by default for every scheme.
            String scheme = str(props.get("scheme"));
            scheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
            if ("ftp".equals(scheme)) {
                return Boolean.FALSE;
            }
            if ("sftp".equals(scheme) || "s3".equals(scheme)) {
                return Boolean.TRUE;
            }
            if ("webdav".equals(scheme)) {
                return bool(props.get("secure"));
            }
            return null;
        }
        if (tls == null && props.containsKey("smtpHost")) {
            String encryption = str(props.get("encryption"));
            if (encryption != null) {
                encryption = encryption.toLowerCase(Locale.ROOT);
                if ("ssl".equals(encryption) || "tls".equals(encryption)) {
                    return Boolean.TRUE;
                }
                if ("none".equals(encryption)) {
                    return Boolean.FALSE;
                }
            }
        }
        return tls;
    }

    /** True for a connector that waits for others to connect: it has no address of its own. */
    static boolean listens(Map<String, Object> props) {
        Boolean serverMode = bool(props.get("serverMode"));
        if (serverMode != null) {
            return serverMode.booleanValue();
        }
        return props.get("listenerConnectorProperties") instanceof Map;
    }

    /** The address a connector connects to, or null when it listens or has none. */
    public static Address address(Map<String, Object> props) {
        if (listens(props)) {
            return null;
        }
        Object[] hosts = { props.get("remoteAddress"), props.get("smtpHost"), props.get("wsdlUrl"), props.get("locationURI"), props.get("host"), props.get("url") };
        Object[] ports = { props.get("remotePort"), props.get("smtpPort"), null, null, props.get("port"), null };
        String raw = null;
        Object rawPort = null;
        for (int i = 0; i < hosts.length; i++) {
            String s = str(hosts[i]);
            if (s != null && !s.trim().isEmpty()) {
                raw = s.trim();
                rawPort = ports[i];
                break;
            }
        }
        if (raw == null) {
            return null;
        }
        Address a = new Address();
        String portText = str(rawPort);
        if (raw.contains("${") || (portText != null && portText.contains("${"))) {
            a.runTime = true;
            return a;
        }
        String fileScheme = str(props.get("scheme"));
        if (fileScheme != null && "file".equals(fileScheme.toLowerCase(Locale.ROOT))) {
            return null;
        }
        Integer port = integer(rawPort);
        if (SCHEME.matcher(raw).find()) {
            try {
                URI uri = new URI(raw);
                if (uri.getHost() == null) {
                    return null;
                }
                a.host = uri.getHost();
                if (uri.getPort() >= 0) {
                    port = Integer.valueOf(uri.getPort());
                }
            } catch (Exception e) {
                return null;
            }
        } else {
            // "host", "host:port" or "host/folder" (a file server); a folder or a database URL is not one
            String head = raw.indexOf('/') > 0 && fileScheme != null ? raw.substring(0, raw.indexOf('/')) : raw;
            Matcher m = HOST_PORT.matcher(head);
            if (!m.matches()) {
                return null;
            }
            a.host = m.group(1);
            if (m.group(2) != null) {
                port = Integer.valueOf(m.group(2));
            }
        }
        if (a.host.startsWith("[") && a.host.endsWith("]")) {
            a.host = a.host.substring(1, a.host.length() - 1);
        }
        a.host = a.host.toLowerCase(Locale.ROOT);
        a.port = port != null && port.intValue() >= 0 && port.intValue() <= 65535 ? port : null;
        return a;
    }
}
