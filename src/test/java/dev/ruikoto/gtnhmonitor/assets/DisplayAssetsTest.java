package dev.ruikoto.gtnhmonitor.assets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.JDBC;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

class DisplayAssetsTest {

    private static final String TAG = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String UNKNOWN = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @TempDir
    Path directory;

    @Test
    void resolvesExactResourcesAndReadsOnlyIndexedIcons() throws Exception {
        byte[] png = icon();
        String iconId = sha256(png);
        fixture(directory, png, iconId);
        try (DisplayAssets catalog = DisplayAssets.load(directory)) {
            assertEquals("未标记原料", catalog.lookup("item", "GregTech:test", 4, null).name);
            assertEquals("指定模式原料", catalog.lookup("item", "GregTech:test", 4, TAG).name);
            assertNull(catalog.lookup("item", "GregTech:test", 4, UNKNOWN).name);
            assertNull(catalog.lookup("item", "gregtech:test", 4, TAG).name);
            assertNull(catalog.lookup("item", "GregTech:test", 5, TAG).name);
            assertArrayEquals(png, catalog.icon(iconId));
            byte[] received = catalog.icon(iconId);
            received[3] = 0;
            assertArrayEquals(png, catalog.icon(iconId));
            assertNull(catalog.icon("../manifest.json"));
            assertNull(catalog.icon(UNKNOWN));

            JsonObject recipe = new JsonObject();
            JsonArray inputs = new JsonArray();
            JsonObject material = new JsonObject();
            material.addProperty("kind", "item");
            material.addProperty("registryId", "GregTech:test");
            material.addProperty("metadata", 4);
            material.addProperty("nbt", TAG);
            material.addProperty("amount", "9007199254740993");
            inputs.add(material);
            recipe.add("inputs", inputs);
            JsonObject machine = new JsonObject();
            machine.add("recipe", recipe);
            catalog.decorate(machine);
            assertEquals("指定模式原料", material.get("displayName").getAsString());
            assertEquals("/api/v1/resources/" + iconId, material.get("iconUrl").getAsString());
            assertEquals("9007199254740993", material.get("amount").getAsString());

            JsonObject pending = material.deepCopy();
            pending.remove("displayName");
            pending.remove("iconUrl");
            pending.addProperty("amount", "16");
            JsonArray pendingOutputs = new JsonArray();
            pendingOutputs.add(pending);
            JsonObject withoutTemplate = new JsonObject();
            withoutTemplate.add("pendingOutputs", pendingOutputs);
            catalog.decorate(withoutTemplate);
            assertEquals("指定模式原料", pending.get("displayName").getAsString());
            assertEquals("/api/v1/resources/" + iconId, pending.get("iconUrl").getAsString());
            assertEquals("16", pending.get("amount").getAsString());
        }
    }

    @Test
    void rejectsIncompatibleManifestAndDoesNotServeCorruptPng() throws Exception {
        byte[] png = icon();
        String iconId = sha256(png);
        fixture(directory, png, iconId);
        Path image = directory.resolve("icons/" + iconId + ".png");
        png[0] = 0;
        Files.write(image, png);
        try (DisplayAssets catalog = DisplayAssets.load(directory)) {
            assertNull(catalog.icon(iconId));
        }
        Files.write(directory.resolve("manifest.json"), "{\"version\":2}".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> DisplayAssets.load(directory));
        assertNull(DisplayAssets.load(directory.resolve("absent")));
    }

    private static void fixture(Path directory, byte[] png, String iconId) throws Exception {
        Path icons = Files.createDirectory(directory.resolve("icons"));
        Files.write(icons.resolve(iconId + ".png"), png);
        Files.write(directory.resolve("manifest.json"), ("{\"version\":1,\"minecraft\":\"1.7.10\",\"gtnh\":\"2.9.2\","
            + "\"resources\":2,\"icons\":1}").getBytes(StandardCharsets.UTF_8));
        try (Connection connection = new JDBC().connect(
            "jdbc:sqlite:" + directory.resolve("resources.sqlite"), new Properties());
            Statement setup = connection.createStatement()) {
            setup.executeUpdate("PRAGMA user_version=1");
            setup.executeUpdate("CREATE TABLE resources(kind TEXT,registry TEXT,metadata INTEGER,nbt TEXT,name TEXT,icon TEXT)");
            setup.executeUpdate("CREATE TABLE icons(id TEXT)");
            setup.executeUpdate("INSERT INTO resources VALUES ('item','GregTech:test',4,'','未标记原料',null),"
                + "('item','GregTech:test',4,'" + TAG + "','指定模式原料','" + iconId + "')");
            setup.executeUpdate("INSERT INTO icons VALUES ('" + iconId + "')");
        }
    }

    private static byte[] icon() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB), "PNG", output);
        return output.toByteArray();
    }

    private static String sha256(byte[] value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder text = new StringBuilder();
        for (byte part : digest) text.append(String.format("%02x", part & 255));
        return text.toString();
    }
}
