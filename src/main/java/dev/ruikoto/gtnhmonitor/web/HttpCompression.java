package dev.ruikoto.gtnhmonitor.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/** 为网页静态资源和 JSON 接口提供统一的 Gzip 协商与弱 ETag 校验工具。 */
final class HttpCompression {

    static final int GZIP_MIN_BYTES = 1024;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private HttpCompression() {}

    static boolean acceptsGzip(List<String> headerValues) {
        if (headerValues == null || headerValues.isEmpty()) return false;
        boolean wildcardAllowed = false;
        Boolean explicitGzip = null;
        for (String line : headerValues) {
            if (line == null) continue;
            for (String item : line.split(",")) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) continue;
                String[] parts = trimmed.split(";");
                String token = parts[0].trim().toLowerCase(Locale.ROOT);
                double quality = 1.0;
                for (int i = 1; i < parts.length; i++) {
                    String param = parts[i].trim().toLowerCase(Locale.ROOT);
                    if (param.startsWith("q=")) {
                        try {
                            quality = Double.parseDouble(param.substring(2).trim());
                        } catch (NumberFormatException ex) {
                            quality = 0.0;
                        }
                    }
                }
                if ("gzip".equals(token) || "x-gzip".equals(token)) {
                    explicitGzip = quality > 0.0;
                } else if ("*".equals(token)) {
                    wildcardAllowed = quality > 0.0;
                }
            }
        }
        return explicitGzip != null ? explicitGzip : wildcardAllowed;
    }

    static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 3));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    static String weakEtag(byte[] raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw);
            char[] chars = new char[32];
            for (int i = 0; i < 16; i++) {
                int v = digest[i] & 0xFF;
                chars[i * 2] = HEX[v >>> 4];
                chars[i * 2 + 1] = HEX[v & 0x0F];
            }
            return "W/\"" + new String(chars) + "\"";
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", ex);
        }
    }

    static boolean etagMatches(List<String> ifNoneMatchValues, String currentEtag) {
        if (ifNoneMatchValues == null || ifNoneMatchValues.isEmpty() || currentEtag == null) return false;
        String target = stripWeakPrefix(currentEtag);
        for (String line : ifNoneMatchValues) {
            if (line == null) continue;
            for (String candidate : line.split(",")) {
                String trimmed = candidate.trim();
                if ("*".equals(trimmed)) return true;
                if (target.equals(stripWeakPrefix(trimmed))) return true;
            }
        }
        return false;
    }

    private static String stripWeakPrefix(String value) {
        if (value.startsWith("W/") || value.startsWith("w/")) return value.substring(2).trim();
        return value;
    }
}
