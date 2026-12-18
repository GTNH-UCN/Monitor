package dev.ruikoto.gtnhplatform.game;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Network;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

/** 本机管理员明确配置的读许可。每次启动都需核对本次来源及观察到的拓扑。 */
public final class AeReadEnrollment {

    public static final int MAX_ENROLLMENTS = 8;
    public static final int MAX_READERS = 256;
    public static final int MAX_ITEMS = 4096;
    public static final int MAX_BODY_BYTES = 1024 * 1024;
    public static final long FRESH_MILLIS = 15_000;

    public final Network network;
    public final String policyRevision;
    public final long topologyRevision;
    public final long expiresAt;
    public final boolean discoverIdentity;
    public final int dimension;
    public final int x;
    public final int y;
    public final int z;
    public final Set<UUID> readers;

    private AeReadEnrollment(Source source, JsonObject row) {
        String access = text(row, "accessPoint");
        String[] position = access.split(":", -1);
        if (position.length != 4) throw new IllegalArgumentException("AE 接入点须为 dimension:x:y:z");
        dimension = Integer.parseInt(position[0]);
        x = Integer.parseInt(position[1]);
        y = Integer.parseInt(position[2]);
        z = Integer.parseInt(position[3]);
        if (!access.equals(dimension + ":" + x + ":" + y + ":" + z) || Math.abs((long) x) > 30_000_000
            || Math.abs((long) z) > 30_000_000 || y < 0 || y > 255) {
            throw new IllegalArgumentException("AE 接入点坐标无效");
        }
        JsonElement discovery = row.get("discoverIdentity");
        if (discovery != null && (!discovery.isJsonPrimitive() || !discovery.getAsJsonPrimitive().isBoolean())) {
            throw new IllegalArgumentException("AE 身份核对开关须为布尔值");
        }
        discoverIdentity = discovery != null && discovery.getAsBoolean();
        network = new Network(source, id(text(row, "networkId")), access, id(text(row, "gridId")),
            decimal(text(row, "generation")));
        policyRevision = text(row, "policyRevision");
        if (!policyRevision.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) throw new IllegalArgumentException("AE 读策略版本无效");
        topologyRevision = decimal(text(row, "topologyRevision"));
        JsonElement expiration = row.get("expiresAt");
        if (expiration == null || !expiration.isJsonPrimitive() || !expiration.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("AE 读许可过期时间无效");
        }
        expiresAt = decimal(expiration.getAsString());
        Set<UUID> configured = new HashSet<>();
        for (JsonElement reader : array(row, "readers", MAX_READERS)) {
            if (!reader.isJsonPrimitive() || !reader.getAsJsonPrimitive().isString() || !configured.add(id(reader.getAsString()))) {
                throw new IllegalArgumentException("AE 在线读者无效或重复");
            }
        }
        readers = Collections.unmodifiableSet(configured);
    }

    /** 仅接受完整、明确匹配当前活动启动的数据。 */
    public static List<AeReadEnrollment> parse(byte[] content, Source source) {
        JsonObject root = GameProtocol.parse(content);
        GameProtocol.requireProtocol(root, source.bootId);
        if (!source.serverId.equals(text(root, "serverId")) || !source.worldId.toString().equals(text(root, "worldId"))
            || !source.gameBuildId.equals(text(root, "gameBuildId"))) {
            throw new IllegalArgumentException("AE 读配置与当前来源不符");
        }
        List<AeReadEnrollment> result = new ArrayList<>();
        Set<UUID> ids = new HashSet<>();
        for (JsonElement item : array(root, "enrollments", MAX_ENROLLMENTS)) {
            AeReadEnrollment enrollment = new AeReadEnrollment(source, item.getAsJsonObject());
            if (!ids.add(enrollment.network.registeredId)) throw new IllegalArgumentException("AE 登记网络重复");
            result.add(enrollment);
        }
        return Collections.unmodifiableList(result);
    }

    boolean samePolicy(AeReadEnrollment other) {
        return network.registeredId.equals(other.network.registeredId) && network.accessPoint.equals(other.network.accessPoint)
            && network.generation == other.network.generation && network.gridId.equals(other.network.gridId)
            && topologyRevision == other.topologyRevision && expiresAt == other.expiresAt && discoverIdentity == other.discoverIdentity
            && policyRevision.equals(other.policyRevision) && readers.equals(other.readers);
    }

    private static UUID id(String value) {
        UUID uuid = UUID.fromString(value);
        if (!uuid.toString().equals(value) || uuid.equals(new UUID(0, 0))) throw new IllegalArgumentException("AE UUID 无效");
        return uuid;
    }

    private static long decimal(String value) {
        if (!value.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("AE 十进制整数无效");
        return Long.parseLong(value);
    }

    private static JsonArray array(JsonObject row, String key, int limit) {
        JsonElement value = row.get(key);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > limit) {
            throw new IllegalArgumentException("AE 配置数组无效或超限");
        }
        return value.getAsJsonArray();
    }

    private static String text(JsonObject row, String key) {
        JsonElement value = row.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("AE 配置字段无效");
        }
        return Objects.requireNonNull(value.getAsString());
    }
}
