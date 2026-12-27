/*
 * Copyright Linkworks Inc.
 * Licensed under the PolyForm Strict License 1.0.0: see the file LICENSE, or
 * <https://polyformproject.org/licenses/strict/1.0.0>.
 */
package io.fivo.engineplugin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Small text helpers: JSON text written by hand, so the bytes are the plugin's own. */
public final class Text {
    private Text() {
    }

    public static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A JSON string with its quotes, or null. */
    public static String q(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    public static String n(Number v) {
        return v == null ? "null" : String.valueOf(v.longValue());
    }

    /** A class name is the only thing an error may leave in a record: never its message. */
    public static String errorName(Throwable t) {
        String name = t == null ? "unknown" : t.getClass().getName();
        return name.replaceAll("[^A-Za-z0-9_.$]", "_");
    }

    private static final java.util.regex.Pattern UUID_TEXT = java.util.regex.Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /** A channel id as the engines make it, or null: nothing else goes into a record. */
    public static String channelId(String s) {
        return s != null && UUID_TEXT.matcher(s).matches() ? s.toLowerCase(java.util.Locale.ROOT) : null;
    }
}
