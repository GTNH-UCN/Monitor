package dev.ruikoto.gtnhmonitor.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

/** 提供 JAR 内嵌前端静态资源，并对文本资源缓存预压缩 Gzip 与 ETag。 */
final class DashboardAssets {

    private static final ConcurrentHashMap<String, CachedAsset> CACHE = new ConcurrentHashMap<>();

    private DashboardAssets() {}

    static void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            if (path.equals("/")) path = "/index.html";
            if (!isAllowedAssetPath(path)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            CachedAsset asset = load(path);
            if (asset == null) {
                exchange.sendResponseHeaders(path.equals("/index.html") ? 503 : 404, -1);
                return;
            }
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", asset.contentType);
            headers.set("Content-Security-Policy",
                "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
                    + "form-action 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Cache-Control", cacheControl(path));
            headers.set("ETag", asset.etag);
            if (asset.compressible) headers.set("Vary", "Accept-Encoding");

            if (HttpCompression.etagMatches(exchange.getRequestHeaders().get("If-None-Match"), asset.etag)) {
                exchange.sendResponseHeaders(304, -1);
                return;
            }
            boolean useGzip = asset.gzip != null
                && HttpCompression.acceptsGzip(exchange.getRequestHeaders().get("Accept-Encoding"));
            byte[] payload = useGzip ? asset.gzip : asset.raw;
            if (useGzip) headers.set("Content-Encoding", "gzip");
            if (method.equals("HEAD")) {
                headers.set("Content-Length", String.valueOf(payload.length));
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        } finally {
            exchange.close();
        }
    }

    private static CachedAsset load(String path) throws IOException {
        CachedAsset existing = CACHE.get(path);
        if (existing != null) return existing;
        try (InputStream content = DashboardAssets.class.getResourceAsStream("/dashboard" + path)) {
            if (content == null) return null;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = content.read(chunk)) >= 0) {
                if (read != 0) buffer.write(chunk, 0, read);
            }
            byte[] raw = buffer.toByteArray();
            String contentType = mime(path);
            boolean compressible = isTextAsset(path);
            byte[] gzip = null;
            if (compressible && raw.length >= HttpCompression.GZIP_MIN_BYTES) {
                byte[] compressed = HttpCompression.gzip(raw);
                if (compressed.length < raw.length) gzip = compressed;
            }
            CachedAsset created = new CachedAsset(raw, gzip, contentType, HttpCompression.weakEtag(raw), compressible);
            CachedAsset previous = CACHE.putIfAbsent(path, created);
            return previous != null ? previous : created;
        }
    }

    private static boolean isAllowedAssetPath(String path) {
        if (path.equals("/index.html")
            || path.equals("/manifest.webmanifest")
            || path.equals("/sw.js")
            || path.equals("/favicon.svg")
            || path.equals("/apple-touch-icon.png")) {
            return true;
        }
        return !path.contains("..")
            && (path.matches("/assets/[A-Za-z0-9_.-]{1,200}") || path.matches("/icons/[A-Za-z0-9_.-]{1,200}"));
    }

    private static String cacheControl(String path) {
        if (path.startsWith("/assets/")) return "public, max-age=31536000, immutable";
        if (path.startsWith("/icons/") || path.equals("/favicon.svg") || path.equals("/apple-touch-icon.png")) {
            return "public, max-age=86400";
        }
        return "no-cache";
    }

    private static boolean isTextAsset(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".svg")
            || lower.endsWith(".webmanifest") || lower.endsWith(".json");
    }

    private static String mime(String path) {
        String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        switch (extension) {
            case "html": return "text/html; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "js": return "application/javascript; charset=utf-8";
            case "webmanifest": return "application/manifest+json; charset=utf-8";
            case "json": return "application/json; charset=utf-8";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            case "ico": return "image/x-icon";
            case "woff2": return "font/woff2";
            default: return "application/octet-stream";
        }
    }

    private static final class CachedAsset {
        final byte[] raw;
        final byte[] gzip;
        final String contentType;
        final String etag;
        final boolean compressible;

        CachedAsset(byte[] raw, byte[] gzip, String contentType, String etag, boolean compressible) {
            this.raw = raw;
            this.gzip = gzip;
            this.contentType = contentType;
            this.etag = etag;
            this.compressible = compressible;
        }
    }
}
