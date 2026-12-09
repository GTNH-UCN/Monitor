package dev.ruikoto.gtnhmonitor.assets;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import org.sqlite.JDBC;

/** 独立只读资源目录。索引以完整资源身份匹配，图标按需读取。 */
public final class DisplayAssets implements AutoCloseable {

    private static final String ICON_RE = "[0-9a-f]{64}";
    private static final int MAX_PNG_BYTES = 128 * 1024;
    private static final int CACHE_KEYS = 8192;
    private static final int ICON_CACHE_BYTES = 4 * 1024 * 1024;
    private static final Gson JSON = new Gson();
    private static final Asset MISSING = new Asset(null, null, null);
    private final Path icons;
    private final Connection index;
    private final JsonObject manifest;
    private final boolean variants;
    private final Map<String, String> machineNames;
    private final Map<String, Asset> resources = new LinkedHashMap<>(128, .75f, true);
    private final Map<String, byte[]> cachedIcons = new LinkedHashMap<>(16, .75f, true);
    private int iconBytes;
    private boolean closed;

    private DisplayAssets(Path icons, Connection index, JsonObject manifest, boolean variants,
        Map<String, String> machineNames) {
        this.icons = icons;
        this.index = index;
        this.manifest = manifest;
        this.variants = variants;
        this.machineNames = machineNames;
    }

    /** 在后台校验候选目录。未配置资源目录时返回 null，无效资源包保留异常原因。 */
    public static DisplayAssets load(Path configured) throws IOException, SQLException {
        if (Files.notExists(configured)) return null;
        Path root = configured.toRealPath();
        Path manifestFile = root.resolve("manifest.json");
        Path database = root.resolve("resources.sqlite");
        Path icons = root.resolve("icons");
        if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)
            || !Files.isRegularFile(database, LinkOption.NOFOLLOW_LINKS)
            || !Files.isDirectory(icons, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("显示资源包缺少 manifest.json、resources.sqlite 或 icons");
        }
        JsonObject manifest;
        try {
            manifest = JSON.fromJson(new String(readLimited(manifestFile, 16 * 1024), StandardCharsets.UTF_8),
                JsonObject.class);
            if (manifest == null || !text(manifest, "version").matches("[12]")
                || !text(manifest, "minecraft").equals("1.7.10") || !text(manifest, "gtnh").equals("2.9.2")) {
                throw new IOException("显示资源包版本与 GTNH 2.9.2 不兼容");
            }
        } catch (JsonParseException ex) {
            throw new IOException("显示资源包清单无法解析", ex);
        }
        boolean variants = text(manifest, "version").equals("2");
        Connection connection = new JDBC().connect("jdbc:sqlite:" + database.toUri().toASCIIString()
            + "?mode=ro&immutable=1", new Properties());
        try (Statement query = connection.createStatement()) {
            try (ResultSet version = query.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) != (variants ? 2 : 1)) {
                    throw new IOException("显示资源索引版本不兼容");
                }
            }
            try (ResultSet check = query.executeQuery("PRAGMA quick_check(1)")) {
                if (!check.next() || !"ok".equals(check.getString(1))) throw new IOException("显示资源索引无法通过完整性校验");
            }
            // 验证列、固定类型和发布资料的一致性。实际图片仍按需读取。
            try (ResultSet rows = query.executeQuery("SELECT COUNT(*), COUNT(name), COUNT(icon), COUNT(nbt)"
                + (variants ? ", COUNT(modernity_icon)" : "")
                + " FROM resources WHERE kind IN ('item','fluid') AND registry IS NOT NULL AND metadata IS NOT NULL")) {
                if (!rows.next() || rows.getLong(1) != rows.getLong(4)
                    || !Long.toString(rows.getLong(1)).equals(text(manifest, "resources"))
                    || variants && !Long.toString(rows.getLong(5)).equals(text(manifest, "modernityResources"))) {
                    throw new IOException("显示资源索引与清单记录数不一致");
                }
            }
            try (ResultSet rows = query.executeQuery("SELECT COUNT(id) FROM icons")) {
                if (!rows.next() || !Long.toString(rows.getLong(1)).equals(text(manifest, "icons"))) {
                    throw new IOException("显示图标索引与清单记录数不一致");
                }
            }
            Map<String, String> names = new HashMap<>();
            if (variants) {
                try (ResultSet rows = query.executeQuery("SELECT key,name FROM machine_names")) {
                    while (rows.next()) names.put(rows.getString(1), safeName(rows.getString(2)));
                }
                if (!Integer.toString(names.size()).equals(text(manifest, "machineNames"))) {
                    throw new IOException("机器翻译索引与清单记录数不一致");
                }
            }
            return new DisplayAssets(icons, connection, manifest, variants, names);
        } catch (IOException | SQLException | RuntimeException ex) {
            try {
                connection.close();
            } catch (SQLException failure) {
                ex.addSuppressed(failure);
            }
            throw ex;
        }
    }

    public JsonObject manifest() {
        return manifest.deepCopy();
    }

    public synchronized Asset lookup(String kind, String registry, int metadata, String digest) throws IOException {
        if (closed || !("item".equals(kind) || "fluid".equals(kind)) || registry == null || registry.length() > 512
            || registry.isEmpty() || digest != null && !digest.matches(ICON_RE)) return MISSING;
        String nbt = digest == null ? "" : digest;
        String key = kind + '\0' + registry + '\0' + metadata + '\0' + nbt;
        Asset existing = resources.get(key);
        if (existing != null) return existing;
        Asset item;
        try (PreparedStatement query = index.prepareStatement("SELECT name, icon"
            + (variants ? ", modernity_icon" : "") + " FROM resources WHERE kind=? AND registry=? AND metadata=? AND nbt=?")) {
            query.setString(1, kind);
            query.setString(2, registry);
            query.setInt(3, metadata);
            query.setString(4, nbt);
            try (ResultSet row = query.executeQuery()) {
                item = row.next() ? new Asset(safeName(row.getString(1)), safeIcon(row.getString(2)),
                    variants ? safeIcon(row.getString(3)) : null) : MISSING;
            }
        } catch (SQLException ex) {
            throw new IOException("显示资源查询失败", ex);
        }
        resources.put(key, item);
        if (resources.size() > CACHE_KEYS) resources.remove(resources.keySet().iterator().next());
        return item;
    }

    public synchronized byte[] icon(String id) throws IOException {
        if (closed || safeIcon(id) == null) return null;
        byte[] cached = cachedIcons.get(id);
        if (cached != null) return cached.clone();
        try (PreparedStatement query = index.prepareStatement("SELECT id FROM icons WHERE id=?")) {
            query.setString(1, id);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return null;
            }
        } catch (SQLException ex) {
            throw new IOException("显示图标查询失败", ex);
        }
        Path file = icons.resolve(id + ".png");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        byte[] found = readLimited(file, MAX_PNG_BYTES);
        if (!id.equals(sha256(found)) || !iconShape(found)) return null;
        cachedIcons.put(id, found);
        iconBytes += found.length;
        while (iconBytes > ICON_CACHE_BYTES) {
            String oldest = cachedIcons.keySet().iterator().next();
            iconBytes -= cachedIcons.remove(oldest).length;
        }
        return found.clone();
    }

    /** 根据 GT 型号和翻译键查找机器显示信息。 */
    public Asset machine(int metaId, String localNameKey) throws IOException {
        Asset item = lookup("item", "gregtech:gt.blockmachines", metaId, null);
        String translated = machineNames.get(localNameKey);
        return translated == null ? item : new Asset(translated, item.icon, item.modernityIcon);
    }

    /** 对已复制到网页的快照增强显示信息，保留原始注册标识和数量。 */
    public void decorate(JsonObject machine) throws IOException {
        JsonElement id = machine.get("metaId");
        if (id != null && id.isJsonPrimitive() && id.getAsJsonPrimitive().isNumber()) {
            Asset item = machine(id.getAsInt(), text(machine, "localNameKey"));
            if (item.name != null || item.iconUrl() != null) {
                JsonObject display = new JsonObject();
                if (item.name != null) display.addProperty("name", item.name);
                item.writeIcons(display);
                if (item.iconUrl() != null) machine.addProperty("iconUrl", item.iconUrl());
                machine.add("display", display);
            }
        }
        JsonElement recipe = machine.get("recipe");
        if (recipe != null && recipe.isJsonObject()) {
            decorateRows(recipe.getAsJsonObject().get("inputs"));
            decorateRows(recipe.getAsJsonObject().get("outputs"));
        }
        decorateRows(machine.get("pendingOutputs"));
    }

    private void decorateRows(JsonElement materials) throws IOException {
        if (materials == null || !materials.isJsonArray()) return;
        for (JsonElement element : materials.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject material = element.getAsJsonObject();
            String kind = text(material, "kind");
            String registry = text(material, "registryId");
            JsonElement meta = material.get("metadata");
            int metadata = meta != null && meta.isJsonPrimitive() && meta.getAsJsonPrimitive().isNumber()
                ? meta.getAsInt() : 0;
            String nbt = text(material, "nbt");
            Asset item = lookup(kind, registry, metadata, nbt.isEmpty() ? null : nbt);
            if (item.name != null) material.addProperty("displayName", item.name);
            item.writeIcons(material);
        }
    }

    private static String safeName(String name) {
        return name == null || name.length() > 512 ? null : name;
    }

    private static String safeIcon(String id) {
        return id != null && id.matches(ICON_RE) ? id : null;
    }

    private static boolean iconShape(byte[] bytes) {
        if (bytes.length < 26 || (bytes[0] & 0xff) != 137 || bytes[1] != 'P' || bytes[2] != 'N' || bytes[3] != 'G') return false;
        java.nio.ByteBuffer header = java.nio.ByteBuffer.wrap(bytes, 16, 8);
        return header.getInt() == 64 && header.getInt() == 64;
    }

    private static String text(JsonObject row, String key) {
        JsonElement entry = row.get(key);
        return entry != null && entry.isJsonPrimitive() ? entry.getAsString() : "";
    }

    private static byte[] readLimited(Path file, int limit) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
            ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int received;
            while ((received = input.read(buffer)) != -1) {
                if (output.size() + received > limit) throw new IOException("显示资源超过单文件上限");
                output.write(buffer, 0, received);
            }
            return output.toByteArray();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(64);
            for (byte part : digest) {
                hex.append(Character.forDigit((part >>> 4) & 15, 16));
                hex.append(Character.forDigit(part & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Java 缺少 SHA-256", ex);
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        if (closed) return;
        closed = true;
        resources.clear();
        cachedIcons.clear();
        iconBytes = 0;
        index.close();
    }

    /** 外部显示包只增强名称与图标。 */
    public static final class Asset {
        public final String name;
        public final String icon;
        private final String modernityIcon;

        private Asset(String name, String icon, String modernityIcon) {
            this.name = name;
            this.icon = icon;
            this.modernityIcon = modernityIcon;
        }

        public String iconUrl() {
            String fallback = icon == null ? modernityIcon : icon;
            return fallback == null ? null : url(fallback);
        }

        private void writeIcons(JsonObject target) {
            String defaultUrl = iconUrl();
            if (defaultUrl == null) return;
            JsonObject icons = new JsonObject();
            if (icon != null) icons.addProperty("vanilla", url(icon));
            if (modernityIcon != null) icons.addProperty("modernity", url(modernityIcon));
            target.addProperty("iconUrl", defaultUrl);
            target.add("icons", icons);
        }

        private static String url(String id) {
            return "/api/v1/resources/" + id;
        }
    }
}
