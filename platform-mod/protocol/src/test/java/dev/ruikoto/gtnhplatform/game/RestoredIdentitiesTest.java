package dev.ruikoto.gtnhplatform.game;

import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.BOOT;
import static dev.ruikoto.gtnhplatform.game.GameProtocolTest.SOURCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

final class RestoredIdentitiesTest {

    @Test
    void completePaginationChecksSameLocationModelAndNbtIdentity() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        RestoredIdentities index = RestoredIdentities.fetch((route, request, gzip) -> {
            assertEquals(WireClient.Route.IDENTITIES, route);
            assertFalse(gzip);
            JsonObject input = GameProtocol.parse(request);
            assertEquals(BOOT.toString(), input.get("bootId").getAsString());
            assertEquals(100, input.get("limit").getAsInt());
            if (calls.getAndIncrement() == 0) {
                assertFalse(input.has("cursor"));
                return page(1, 100, id(100).toString());
            }
            assertEquals(id(100).toString(), input.get("cursor").getAsString());
            return page(101, 102, null);
        }, SOURCE);
        assertEquals(2, calls.get());
        assertFalse(index.conflicts(id(1), 0, 1, 20, 100, "gregtech.4"));
        assertFalse(index.conflicts(id(200), 0, 200, 20, 100, "gregtech.4"));
        assertTrue(index.conflicts(id(1), 0, 1, 20, 100, "gregtech.5"));
        assertTrue(index.conflicts(id(101), 1, 101, 20, 100, "gregtech.4"));
        assertTrue(index.conflicts(id(200), 0, 1, 20, 100, "gregtech.4"));
    }

    @Test
    void readyEmptyIsDistinctFromUnavailableAndWrongBoot() throws Exception {
        byte[] ready = Files.readAllBytes(GameProtocolTest.FIXTURES.resolve("identity-empty.json"));
        RestoredIdentities empty = RestoredIdentities.fetch((route, request, gzip) -> new WireClient.Response(200, ready), SOURCE);
        assertFalse(empty.conflicts(id(1), 0, 1, 20, 100, "gregtech.4"));
        JsonObject unavailable = GameProtocol.parse(ready);
        unavailable.addProperty("status", "unavailable");
        assertThrows(IOException.class, () -> RestoredIdentities.fetch(
            (route, request, gzip) -> new WireClient.Response(200, GameProtocol.encode(unavailable)), SOURCE));
        JsonObject wrongBoot = GameProtocol.parse(ready);
        wrongBoot.addProperty("bootId", id(9).toString());
        assertThrows(IllegalArgumentException.class, () -> RestoredIdentities.fetch(
            (route, request, gzip) -> new WireClient.Response(200, GameProtocol.encode(wrongBoot)), SOURCE));
    }

    @Test
    void repeatCursorOrConflictingPositionNeverReturnsAnIndex() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalArgumentException.class, () -> RestoredIdentities.fetch((route, request, gzip) -> {
            calls.incrementAndGet();
            return page(1, 100, id(100).toString());
        }, SOURCE));
        assertEquals(2, calls.get());
        WireClient.Response canonical = page(1, 2, null);
        JsonObject conflicting = GameProtocol.parse(canonical.body);
        conflicting.getAsJsonArray("entries").get(1).getAsJsonObject().addProperty("x", 1);
        assertThrows(IllegalArgumentException.class, () -> RestoredIdentities.fetch(
            (route, request, gzip) -> new WireClient.Response(200, GameProtocol.encode(conflicting)), SOURCE));
    }

    private static WireClient.Response page(int start, int end, String cursor) {
        JsonObject body = new JsonObject();
        body.addProperty("protocolVersion", 1);
        body.addProperty("bootId", BOOT.toString());
        body.addProperty("status", "ready");
        JsonArray entries = new JsonArray();
        for (int number = start; number <= end; number++) {
            JsonObject row = new JsonObject();
            row.addProperty("machineId", id(number).toString());
            row.addProperty("dimension", 0);
            row.addProperty("x", number);
            row.addProperty("y", 20);
            row.addProperty("z", 100);
            row.addProperty("modelId", "gregtech.4");
            row.addProperty("displayName", "工业高炉");
            row.addProperty("identity", "existing");
            entries.add(row);
        }
        body.add("entries", entries);
        if (cursor == null) {
            body.add("nextCursor", JsonNull.INSTANCE);
        } else {
            body.addProperty("nextCursor", cursor);
        }
        return new WireClient.Response(200, GameProtocol.encode(body));
    }

    private static UUID id(int number) {
        return new UUID(1, number);
    }
}
