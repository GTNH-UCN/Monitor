package dev.ruikoto.gtnhmonitor.config;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import dev.ruikoto.gtnhmonitor.model.FaultObservation;
import dev.ruikoto.gtnhmonitor.qq.QqConfig;

/** 配置文件中的相对路径以 MC 服务器目录为基准。QQ 密钥只从独立文件读取。 */
public final class MonitorConfig {

    public static final int MAX_DAILY_RETENTION_DAYS = 730;

    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final long CONFIG_BYTES_LIMIT = 64 * 1024;
    public final boolean webEnabled;
    public final String webBindAddress;
    public final int webPort;
    public final Path databasePath;
    public final URI publicOrigin;
    public final int samplingIntervalMs;
    public final int maxMachinesPerTick;
    public final int samplingBudgetMs;
    public final int historyDays;
    public final int dailyDays;
    public final int databaseMiB;
    public final int recipeBudgetMiB;
    public final int recipeRetentionDays;
    public final int backupIntervalHours;
    public final int backupsToKeep;
    public final Path assets;
    public final QqConfig qq;
    private final JsonObject editable;

    private MonitorConfig(boolean webEnabled, String webBindAddress, int webPort, Path databasePath, URI publicOrigin,
        int samplingIntervalMs, int maxMachinesPerTick, int samplingBudgetMs, int historyDays, int dailyDays,
        int databaseMiB, int recipeBudgetMiB, int recipeRetentionDays,
        int backupIntervalHours, int backupsToKeep, Path assets, QqConfig qq, JsonObject editable) {
        this.webEnabled = webEnabled;
        this.webBindAddress = webBindAddress;
        this.webPort = webPort;
        this.databasePath = databasePath;
        this.publicOrigin = publicOrigin;
        this.samplingIntervalMs = samplingIntervalMs;
        this.maxMachinesPerTick = maxMachinesPerTick;
        this.samplingBudgetMs = samplingBudgetMs;
        this.historyDays = historyDays;
        this.dailyDays = dailyDays;
        this.databaseMiB = databaseMiB;
        this.recipeBudgetMiB = recipeBudgetMiB;
        this.recipeRetentionDays = recipeRetentionDays;
        this.backupIntervalHours = backupIntervalHours;
        this.backupsToKeep = backupsToKeep;
        this.assets = assets;
        this.qq = qq;
        this.editable = editable;
    }

    /** 解析并完整验证候选配置。缺少文件时使用默认值，错误由调用方报告。 */
    public static MonitorConfig load(Path file, Path serverDirectory) throws IOException {
        return parse(file, serverDirectory, readObject(file));
    }

    /** 从常规配置视图更新单个允许热改的字段。 */
    public MonitorConfig withSetting(Path file, Path serverDirectory, String key, JsonElement value) throws IOException {
        String[] parts = key.split("\\.", -1);
        if (parts.length != 2 || parts[0].equals("storage") || value == null || value.isJsonNull()) {
            throw new IOException("该配置项不允许在线修改");
        }
        JsonObject updated = editable.deepCopy();
        JsonObject part = section(updated, parts[0]);
        part.add(parts[1], value.deepCopy());
        updated.add(parts[0], part);
        return parse(file, serverDirectory, updated);
    }

    /** 更新网页提交的配置字段，整组校验后才允许生效。 */
    public MonitorConfig withPatch(Path file, Path serverDirectory, JsonObject patch) throws IOException {
        JsonObject updated = editable.deepCopy();
        for (java.util.Map.Entry<String, JsonElement> entry : patch.entrySet()) {
            String key = entry.getKey();
            if ("storage".equals(key) || !entry.getValue().isJsonObject()) {
                throw new IOException("配置组 " + key + " 不允许在线修改或格式无效");
            }
            JsonObject original = section(updated, key);
            for (java.util.Map.Entry<String, JsonElement> value : entry.getValue().getAsJsonObject().entrySet()) {
                original.add(value.getKey(), value.getValue().deepCopy());
            }
            updated.add(key, original);
        }
        return parse(file, serverDirectory, updated);
    }

    /** 返回可用作设置视图的有效值，密钥和令牌不参与序列化。 */
    public JsonObject settingsView() {
        JsonObject copy = editable.deepCopy();
        JsonObject web = new JsonObject();
        web.addProperty("enabled", webEnabled);
        web.addProperty("bindAddress", webBindAddress);
        web.addProperty("port", webPort);
        web.addProperty("publicBaseUrl", publicOrigin == null ? "" : publicOrigin.toString());
        copy.add("web", web);
        JsonObject sampling = new JsonObject();
        sampling.addProperty("intervalMs", samplingIntervalMs);
        sampling.addProperty("maxMachinesPerTick", maxMachinesPerTick);
        sampling.addProperty("budgetMs", samplingBudgetMs);
        copy.add("sampling", sampling);
        JsonObject history = new JsonObject();
        history.addProperty("eventRetentionDays", historyDays);
        history.addProperty("dailyRetentionDays", dailyDays);
        history.addProperty("databaseBudgetMiB", databaseMiB);
        history.addProperty("recipeBudgetMiB", recipeBudgetMiB);
        history.addProperty("recipeRetentionDays", recipeRetentionDays);
        history.addProperty("backupIntervalHours", backupIntervalHours);
        history.addProperty("backupsToKeep", backupsToKeep);
        copy.add("history", history);
        JsonObject qqConfig = new JsonObject();
        qqConfig.addProperty("enabled", qq.enabled);
        qqConfig.addProperty("serverName", qq.serverName);
        qqConfig.addProperty("route", qq.route.name().toLowerCase(Locale.ROOT));
        qqConfig.addProperty("cooldownSeconds", qq.cooldownSeconds);
        qqConfig.addProperty("aggregateWindowSeconds", qq.aggregateWindowSeconds);
        qqConfig.addProperty("sendRecovery", qq.sendRecovery);
        qqConfig.addProperty("botMessagesPerMinute", qq.botMessagesPerMinute);
        qqConfig.addProperty("targetMessagesPerMinute", qq.targetMessagesPerMinute);
        qqConfig.add("allowedFaultKinds", GSON.toJsonTree(qq.allowedFaultKinds));
        qqConfig.addProperty("queueMaxAgeMinutes", qq.queueMaxAgeMinutes);
        copy.add("qq", qqConfig);
        return copy;
    }

    public void save(Path file) throws IOException {
        Path pending = Files.createTempFile(file.getParent(), ".gtnhmonitor-", ".json");
        try {
            Files.write(pending, new GsonBuilder().setPrettyPrinting().create().toJson(editable)
                .getBytes(StandardCharsets.UTF_8));
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static MonitorConfig parse(Path file, Path serverDirectory, JsonObject config) throws IOException {
        Path root = serverDirectory.toAbsolutePath().normalize();
        Path defaultData = root.resolveSibling(root.getFileName() + "-monitor-data");
        checkKeys(config, "配置", "web", "storage", "sampling", "history", "qq", "assets");
        JsonObject web = section(config, "web");
        JsonObject storage = section(config, "storage");
        JsonObject sampling = section(config, "sampling");
        JsonObject history = section(config, "history");
        JsonObject qq = section(config, "qq");
        JsonObject assets = section(config, "assets");
        checkKeys(web, "web", "enabled", "bindAddress", "port", "publicBaseUrl");
        checkKeys(storage, "storage", "dataDirectory");
        checkKeys(sampling, "sampling", "intervalMs", "maxMachinesPerTick", "budgetMs");
        checkKeys(history, "history", "eventRetentionDays", "dailyRetentionDays", "databaseBudgetMiB",
            "recipeBudgetMiB", "recipeRetentionDays", "backupIntervalHours", "backupsToKeep");
        checkKeys(qq, "qq", "enabled", "serverName", "route", "cooldownSeconds", "aggregateWindowSeconds", "sendRecovery",
            "botMessagesPerMinute", "targetMessagesPerMinute", "allowedFaultKinds", "queueMaxAgeMinutes");
        checkKeys(assets, "assets", "path");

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
        int detailedDays = integer(history, "eventRetentionDays", 30, 1, 365, "history.eventRetentionDays");
        int totalDays = integer(history, "dailyRetentionDays", 180, 1, MAX_DAILY_RETENTION_DAYS,
            "history.dailyRetentionDays");
        if (totalDays < detailedDays) throw new IOException("每日汇总保留时间不能短于详细历史");
        return new MonitorConfig(
            bool(web, "enabled", true, "web.enabled"),
            host,
            integer(web, "port", 18080, 1024, 65535, "web.port"),
            dataDirectory.resolve("monitor.db"),
            origin(web),
            integer(sampling, "intervalMs", 1000, 250, 15000, "sampling.intervalMs"),
            integer(sampling, "maxMachinesPerTick", 100, 1, 1000, "sampling.maxMachinesPerTick"),
            integer(sampling, "budgetMs", 2, 1, 10, "sampling.budgetMs"),
            detailedDays,
            totalDays,
            integer(history, "databaseBudgetMiB", 512, 128, 4096, "history.databaseBudgetMiB"),
            integer(history, "recipeBudgetMiB", 1024, 128, 8192, "history.recipeBudgetMiB"),
            integer(history, "recipeRetentionDays", 30, 1, 365, "history.recipeRetentionDays"),
            integer(history, "backupIntervalHours", 24, 1, 168, "history.backupIntervalHours"),
            integer(history, "backupsToKeep", 2, 1, 7, "history.backupsToKeep"),
            root.resolve(string(assets, "path", dataDirectory.resolve("assets").toString(), "assets.path")).normalize(),
            qqConfig(qq, file.resolveSibling("gtnhmonitor-secrets.json")),
            config);
    }

    private static URI origin(JsonObject web) throws IOException {
        JsonElement value = web.get("publicBaseUrl");
        if (value == null || (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            && value.getAsString().isEmpty())) return null;
        String text = string(web, "publicBaseUrl", "", "web.publicBaseUrl");
        try {
            URI uri = URI.create(text);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))
                || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new IllegalArgumentException("invalid origin");
            }
            // 浏览器的 Host 和 Origin 都会省略 HTTPS 默认端口。
            int port = uri.getPort();
            return URI.create("https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (port > 0 && port != 443 ? ":" + port : ""));
        } catch (IllegalArgumentException ex) {
            throw new IOException("web.publicBaseUrl 必须是无路径的 HTTPS 站点地址");
        }
    }

    private static QqConfig qqConfig(JsonObject value, Path secretsFile) throws IOException {
        boolean enabled = bool(value, "enabled", false, "qq.enabled");
        JsonObject secrets = enabled ? readSecrets(secretsFile) : new JsonObject();
        EnumSet<FaultObservation.Kind> kinds = EnumSet.of(
            FaultObservation.Kind.ELECTRIC_POWER_LOSS, FaultObservation.Kind.STEAM_SUPPLY_LOSS);
        JsonElement configured = value.get("allowedFaultKinds");
        try {
            if (configured != null) {
                if (!configured.isJsonArray()) throw new IllegalArgumentException("qq.allowedFaultKinds 必须是数组");
                kinds.clear();
                for (JsonElement kind : configured.getAsJsonArray()) {
                    if (!kind.isJsonPrimitive() || !kind.getAsJsonPrimitive().isString()) {
                        throw new IllegalArgumentException("qq.allowedFaultKinds 必须是故障类别字符串数组");
                    }
                    kinds.add(FaultObservation.Kind.valueOf(kind.getAsString().toUpperCase(Locale.ROOT)));
                }
            }
            return new QqConfig(
                enabled,
                string(secrets, "appId", null, "QQ AppID"),
                string(secrets, "clientSecret", null, "QQ 客户端密钥"),
                string(value, "serverName", "GTNH", "qq.serverName"),
                QqConfig.Route.valueOf(string(value, "route", "online_private_fallback_group", "qq.route")
                    .toUpperCase(Locale.ROOT)),
                integer(value, "cooldownSeconds", 600, 1, 86400, "qq.cooldownSeconds"),
                integer(value, "aggregateWindowSeconds", 10, 0, 120, "qq.aggregateWindowSeconds"),
                bool(value, "sendRecovery", true, "qq.sendRecovery"),
                integer(value, "botMessagesPerMinute", 20, 1, 30, "qq.botMessagesPerMinute"),
                integer(value, "targetMessagesPerMinute", 10, 1, 20, "qq.targetMessagesPerMinute"),
                kinds,
                integer(value, "queueMaxAgeMinutes", 30, 1, 120, "qq.queueMaxAgeMinutes"));
        } catch (IllegalArgumentException ex) {
            throw new IOException("QQ 通知配置无效，请检查凭据、目标模式、故障类别和频率限制");
        }
    }

    private static JsonObject readSecrets(Path file) throws IOException {
        try {
            if (Files.isSymbolicLink(file)) throw new IOException("QQ 凭据文件不能是符号链接");
            if (Files.exists(file) && file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
                if (permissions.stream().anyMatch(permission -> !permission.name().startsWith("OWNER_"))) {
                    throw new IOException("QQ 凭据文件应只允许文件所有者访问");
                }
            }
            JsonObject value = readObject(file);
            if (value.keySet().stream().anyMatch(key -> !"appId".equals(key) && !"clientSecret".equals(key))) {
                throw new IOException("QQ 凭据文件含有未知字段");
            }
            return value;
        } catch (IOException ex) {
            throw new IOException("无法加载 QQ 凭据文件，请检查 JSON 与权限");
        }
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

    private static int integer(JsonObject object, String key, int fallback, int min, int max, String path)
        throws IOException {
        JsonElement value = object.get(key);
        if (value == null) return fallback;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int number = value.getAsBigDecimal().intValueExact();
                if (number >= min && number <= max) return number;
            } catch (ArithmeticException | NumberFormatException ex) {
                throw invalid(path, min + " 到 " + max + " 之间的整数");
            }
        }
        throw invalid(path, min + " 到 " + max + " 之间的整数");
    }

    private static IOException invalid(String key, String type) {
        return new IOException(key + " 必须是" + type);
    }
}
