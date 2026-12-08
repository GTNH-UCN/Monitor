package dev.ruikoto.gtnhmonitor.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

/** 第一阶段能够实际生效的配置。配置文件中的相对路径以 MC 服务器目录为基准。 */
public final class MonitorConfig {

    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final long CONFIG_BYTES_LIMIT = 64 * 1024;
    public final boolean webEnabled;
    public final String webBindAddress;
    public final int webPort;
    public final Path databasePath;

    private MonitorConfig(boolean webEnabled, String webBindAddress, int webPort, Path databasePath) {
        this.webEnabled = webEnabled;
        this.webBindAddress = webBindAddress;
        this.webPort = webPort;
        this.databasePath = databasePath;
    }

    /** 解析并完整验证候选配置。缺少文件时使用默认值，错误由调用方报告。 */
    public static MonitorConfig load(Path file, Path serverDirectory) throws IOException {
        Path root = serverDirectory.toAbsolutePath().normalize();
        Path defaultData = root.resolveSibling(root.getFileName() + "-monitor-data");
        JsonObject config = readObject(file);
        checkKeys(config, "配置", "web", "storage");
        JsonObject web = section(config, "web");
        JsonObject storage = section(config, "storage");
        checkKeys(web, "web", "enabled", "bindAddress", "port");
        checkKeys(storage, "storage", "dataDirectory");

        String host = string(web, "bindAddress", "127.0.0.1", "web.bindAddress");
        if (!host.equals("127.0.0.1") && !host.equals("::1")) {
            throw new IOException("web.bindAddress 仅接受 127.0.0.1 或 ::1");
        }
        String directory = string(storage, "dataDirectory", defaultData.toString(), "storage.dataDirectory");
        Path dataDirectory;
        try {
            dataDirectory = root.resolve(directory).normalize();
        } catch (IllegalArgumentException ex) {
            throw new IOException("storage.dataDirectory 不是有效的路径", ex);
        }
        Path existing = dataDirectory;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing != null) {
            dataDirectory = existing.toRealPath().resolve(existing.relativize(dataDirectory));
        }
        if (dataDirectory.startsWith(root.toRealPath())) {
            throw new IOException("storage.dataDirectory 必须位于 MC 服务器目录外");
        }
        return new MonitorConfig(
            bool(web, "enabled", true, "web.enabled"),
            host,
            port(web),
            dataDirectory.resolve("monitor.db"));
    }

    private static JsonObject readObject(Path file) throws IOException {
        try {
            if (Files.size(file) > CONFIG_BYTES_LIMIT) throw new IOException("监控配置超过 64 KiB");
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                JsonElement value = GSON.fromJson(reader, JsonElement.class);
                if (value == null || !value.isJsonObject()) throw new IOException("监控配置必须是一个 JSON 对象");
                return value.getAsJsonObject();
            }
        } catch (NoSuchFileException ex) {
            return new JsonObject();
        } catch (JsonParseException ex) {
            throw new IOException("监控配置 JSON 格式无效", ex);
        }
    }

    private static JsonObject section(JsonObject config, String key) throws IOException {
        JsonElement value = config.get(key);
        if (value == null) return new JsonObject();
        if (!value.isJsonObject()) throw invalid(key, "对象");
        return value.getAsJsonObject();
    }

    private static void checkKeys(JsonObject object, String section, String... keys) throws IOException {
        Set<String> unknown = new java.util.TreeSet<>(object.keySet());
        for (String key : keys) unknown.remove(key);
        if (!unknown.isEmpty()) throw new IOException(section + " 含有未知字段 " + unknown);
    }

    private static String string(JsonObject object, String key, String fallback, String path) throws IOException {
        JsonElement value = object.get(key);
        if (value == null) return fallback;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().trim().isEmpty()) {
            throw invalid(path, "非空字符串");
        }
        return value.getAsString();
    }

    private static boolean bool(JsonObject object, String key, boolean fallback, String path) throws IOException {
        JsonElement value = object.get(key);
        if (value == null) return fallback;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw invalid(path, "布尔值");
        return value.getAsBoolean();
    }

    private static int port(JsonObject web) throws IOException {
        JsonElement value = web.get("port");
        if (value == null) return 18080;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int port = value.getAsBigDecimal().intValueExact();
                if (port >= 1024 && port <= 65535) return port;
            } catch (ArithmeticException | NumberFormatException ex) {
                throw new IOException("web.port 必须是 1024 到 65535 之间的整数", ex);
            }
        }
        throw invalid("web.port", "1024 到 65535 之间的整数");
    }

    private static IOException invalid(String key, String type) {
        return new IOException(key + " 必须是" + type);
    }
}
