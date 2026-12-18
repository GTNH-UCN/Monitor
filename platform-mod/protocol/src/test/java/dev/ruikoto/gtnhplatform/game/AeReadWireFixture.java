package dev.ruikoto.gtnhplatform.game;

import java.net.URI;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import javax.net.ssl.SSLSocketFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Entry;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternDetailsStatus;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternOption;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.PatternSlot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Snapshot;
import dev.ruikoto.gtnhplatform.game.AeInventoryRead.Unit;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Source;

/** 将分离的合成库存通过实际编码器和回环 mTLS 发给 Portal。 */
public final class AeReadWireFixture {

    private AeReadWireFixture() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 9 || !("ready".equals(args[8]) || "unavailable".equals(args[8]))) {
            throw new IllegalArgumentException("用法：<回环 HTTPS> <server> <world> <boot> <network> <grid> <player> <accessPoint> <ready|unavailable>");
        }
        URI origin = URI.create(args[0]);
        if (!"https".equals(origin.getScheme())) throw new IllegalArgumentException("合成库存上报只使用回环 HTTPS");
        Source source = new Source(args[1], UUID.fromString(args[2]), UUID.fromString(args[3]), "fixture-orders");
        UUID player = UUID.fromString(args[6]);
        long now = System.currentTimeMillis();
        AeReadEnrollment enrollment = enrollment(source, args[4], args[5], player, args[7], now + 60_000);
        boolean ready = "ready".equals(args[8]);
        byte[] body = AeReadSender.encodeBounded(enrollment, ready ? 1 : 2, now, Collections.singletonList(player),
            ready ? sample(enrollment, now) : null);
        SSLSocketFactory tls = WireClient.socketFactory(Paths.get(required("GTNH_GAME_TEST_TRUSTSTORE")),
            required("GTNH_GAME_TEST_TRUST_PASSWORD").toCharArray(), Paths.get(required("GTNH_GAME_TEST_KEYSTORE")),
            required("GTNH_GAME_TEST_KEY_PASSWORD").toCharArray());
        WireClient wire = WireClient.forReplay(origin, tls, null);
        System.out.println(wire.post(WireClient.Route.AE_READ_SNAPSHOT, body, false).status);
    }

    private static Snapshot sample(AeReadEnrollment enrollment, long now) {
        String digest = String.join("", Collections.nCopies(64, "b"));
        Entry fuel = new Entry("fixture:fluid", Unit.MILLIBUCKET, null, null, 9007199254740993L);
        Entry product = new Entry("fixture:product", Unit.ITEM, 17, digest, 32);
        Entry side = new Entry("fixture:side_product", Unit.ITEM, 3, null, 1);
        PatternOption pattern = new PatternOption(false, true, Collections.singletonList(new PatternSlot(7, fuel)),
            Arrays.asList(new PatternSlot(0, product), new PatternSlot(15, side)));
        Entry stock = new Entry(product.registryId, product.unit, product.metadata, product.nbtSha256, Long.MAX_VALUE, true)
            .withPatterns(PatternDetailsStatus.COMPLETE, Collections.singletonList(pattern));
        return new Snapshot(enrollment.network, now, true, Arrays.asList(stock, fuel));
    }

    private static AeReadEnrollment enrollment(Source source, String network, String grid, UUID player, String point, long expiresAt) {
        JsonObject config = new JsonObject();
        config.addProperty("protocolVersion", 1);
        config.addProperty("serverId", source.serverId);
        config.addProperty("worldId", source.worldId.toString());
        config.addProperty("bootId", source.bootId.toString());
        config.addProperty("gameBuildId", source.gameBuildId);
        JsonObject row = new JsonObject();
        row.addProperty("networkId", network);
        row.addProperty("generation", "1");
        row.addProperty("gridId", grid);
        row.addProperty("accessPoint", point);
        row.addProperty("policyRevision", "1");
        row.addProperty("topologyRevision", "0");
        row.addProperty("expiresAt", expiresAt);
        JsonArray readers = new JsonArray();
        readers.add(new JsonPrimitive(player.toString()));
        row.add("readers", readers);
        JsonArray enrollments = new JsonArray();
        enrollments.add(row);
        config.add("enrollments", enrollments);
        return AeReadEnrollment.parse(GameProtocol.encode(config), source).get(0);
    }

    private static String required(String variable) {
        String value = System.getenv(variable);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("缺少回环测试配置 " + variable);
        return value;
    }
}
