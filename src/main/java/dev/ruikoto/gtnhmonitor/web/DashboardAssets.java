package dev.ruikoto.gtnhmonitor.web;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

import com.sun.net.httpserver.HttpExchange;

final class DashboardAssets {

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
            if (!(path.equals("/index.html") || path.matches("/assets/[A-Za-z0-9_.-]{1,200}"))) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            try (InputStream content = DashboardAssets.class.getResourceAsStream("/dashboard" + path)) {
                if (content == null) {
                    exchange.sendResponseHeaders(path.equals("/index.html") ? 503 : 404, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", mime(path));
                exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
                        + "form-action 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'");
                exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
                exchange.getResponseHeaders().set("Cache-Control",
                    path.startsWith("/assets/") ? "public, max-age=31536000, immutable" : "no-cache");
                exchange.sendResponseHeaders(200, method.equals("HEAD") ? -1 : 0);
                if (method.equals("GET")) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = content.read(buffer)) >= 0) {
                        if (read != 0) exchange.getResponseBody().write(buffer, 0, read);
                    }
                }
            }
        } finally {
            exchange.close();
        }
    }

    private static String mime(String path) {
        String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        switch (extension) {
            case "html": return "text/html; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "js": return "application/javascript; charset=utf-8";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            case "woff2": return "font/woff2";
            default: return "application/octet-stream";
        }
    }
}
