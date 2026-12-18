package dev.ruikoto.gtnhplatform.game;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

/** 完整分页校验后才发布的只读身份索引。 */
public final class RestoredIdentities {

    private static final int PAGE_SIZE = 100;
    private static final int ENTRY_LIMIT = 12000;
    private final Map<UUID, Identity> byId;
    private final Map<Position, UUID> byPosition;

    private RestoredIdentities(Map<UUID, Identity> byId, Map<Position, UUID> byPosition) {
        this.byId = Collections.unmodifiableMap(byId);
        this.byPosition = Collections.unmodifiableMap(byPosition);
    }

    static RestoredIdentities fetch(CaptureSender.Transport transport, Source source)
        throws IOException, InterruptedException {
        Map<UUID, Identity> byId = new HashMap<>();
        Map<Position, UUID> byPosition = new HashMap<>();
        String cursor = null;
        do {
            if (Thread.interrupted()) {
                throw new InterruptedException("身份恢复已取消");
            }
            WireClient.Response response = transport.post(WireClient.Route.IDENTITIES,
                GameProtocol.identityRequest(source, System.currentTimeMillis(), PAGE_SIZE, cursor), false);
            CaptureSender.checkStatus(response.status);
            JsonObject document = GameProtocol.parse(response.body);
            GameProtocol.requireProtocol(document, source.bootId);
            String status = GameProtocol.stringProperty(document, "status");
            if ("unavailable".equals(status)) {
                throw new IOException("机器身份索引暂不可用");
            }
            JsonElement entries = document.get("entries");
            if (!"ready".equals(status) || entries == null || !entries.isJsonArray()
                || entries.getAsJsonArray().size() > PAGE_SIZE) {
                throw new IllegalArgumentException("机器身份分页无效");
            }

            String last = cursor;
            for (JsonElement value : entries.getAsJsonArray()) {
                JsonObject entry = value.getAsJsonObject();
                String rawId = GameProtocol.stringProperty(entry, "machineId");
                UUID id = UUID.fromString(rawId);
                if (!rawId.equals(id.toString()) || id.equals(new UUID(0, 0)) || last != null && rawId.compareTo(last) <= 0
                    || byId.size() == ENTRY_LIMIT || !"existing".equals(GameProtocol.stringProperty(entry, "identity"))) {
                    throw new IllegalArgumentException("机器身份排序、来源或数量无效");
                }
                Position position = new Position(number(entry, "dimension", Integer.MIN_VALUE, Integer.MAX_VALUE),
                    number(entry, "x", -30000000, 30000000), number(entry, "y", -4096, 4096),
                    number(entry, "z", -30000000, 30000000));
                String model = GameProtocol.stringProperty(entry, "modelId");
                if (!model.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}") || byPosition.putIfAbsent(position, id) != null) {
                    throw new IllegalArgumentException("机器型号无效或同位置有多个身份");
                }
                byId.put(id, new Identity(position, model));
                last = rawId;
            }

            JsonElement next = document.get("nextCursor");
            if (next == null) {
                throw new IllegalArgumentException("机器身份分页缺少结束状态");
            }
            if (next.isJsonNull()) {
                cursor = null;
            } else {
                String marker = GameProtocol.stringProperty(document, "nextCursor");
                if (entries.getAsJsonArray().size() != PAGE_SIZE || !marker.equals(last)) {
                    throw new IllegalArgumentException("机器身份游标未推进到当前页尾");
                }
                cursor = marker;
            }
        } while (cursor != null);
        return new RestoredIdentities(byId, byPosition);
    }

    /** 仅核对 NBT 中已有的身份，坐标和型号都不能用于猜测或继承 ID。 */
    public boolean conflicts(UUID localId, int dimension, int x, int y, int z, String model) {
        Identity known = byId.get(localId);
        Position position = new Position(dimension, x, y, z);
        UUID occupied = byPosition.get(position);
        return known != null && (!known.position.equals(position) || !known.model.equals(model))
            || occupied != null && !occupied.equals(localId);
    }

    private static int number(JsonObject document, String field, int minimum, int maximum) {
        JsonElement value = document.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("机器坐标不是整数");
        }
        int number = Integer.parseInt(value.getAsString());
        if (number < minimum || number > maximum) {
            throw new IllegalArgumentException("机器坐标越界");
        }
        return number;
    }

    private static final class Identity {
        final Position position;
        final String model;

        Identity(Position position, String model) {
            this.position = position;
            this.model = model;
        }
    }

    private static final class Position {
        final int dimension;
        final int x;
        final int y;
        final int z;

        Position(int dimension, int x, int y, int z) {
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Position)) {
                return false;
            }
            Position that = (Position) other;
            return dimension == that.dimension && x == that.x && y == that.y && z == that.z;
        }

        @Override
        public int hashCode() {
            return 31 * (31 * (31 * dimension + x) + y) + z;
        }
    }
}
