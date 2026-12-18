package dev.ruikoto.gtnhplatform.game;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import dev.ruikoto.gtnhplatform.game.WireClient.Response;
import dev.ruikoto.gtnhplatform.game.WireClient.Route;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Interruption;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Item;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Network;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Order;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Pattern;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Permit;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Player;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.Result;
import dev.ruikoto.gtnhplatform.simulator.ae.SimulatedAe.State;

/** 用独立假网格对接本机 HTTPS 测试订单。该入口不打入 Forge Mod。 */
public final class SimulatedAeReplayMain {

    private SimulatedAeReplayMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !Set.of("accept", "store", "lose-receipt", "disconnect-after-submit").contains(args[3])) {
            throw new IllegalArgumentException("需要本机 HTTPS 源、夹具 JSON、对账目录及模拟方式");
        }
        URI origin = URI.create(args[0]);
        String host = origin.getHost();
        if (!"https".equals(origin.getScheme()) || !("127.0.0.1".equals(host) || "[::1]".equals(host))) {
            throw new IllegalArgumentException("AE 回放仅接受本机 HTTPS 回环地址");
        }
        Path fixturePath = Path.of(args[1]);
        if (!fixturePath.getFileName().toString().endsWith(".json")
            || !Files.isRegularFile(fixturePath, LinkOption.NOFOLLOW_LINKS) || Files.size(fixturePath) > 8192) {
            throw new IllegalArgumentException("AE 回放夹具缺失或过大");
        }
        JsonObject fixture = GameProtocol.parse(Files.readAllBytes(fixturePath));
        Order expected = parseOrder(fixture.getAsJsonObject("order"));
        WireClient wire = WireClient.forReplay(origin, WireClient.socketFactory(
            Path.of(required("GTNH_GAME_TEST_TRUSTSTORE")), required("GTNH_GAME_TEST_TRUST_PASSWORD").toCharArray(),
            Path.of(required("GTNH_GAME_TEST_KEYSTORE")), required("GTNH_GAME_TEST_KEY_PASSWORD").toCharArray()), null);
        boolean writes = flag(fixture, "writesEnabled");
        SimulatedAe simulator = new SimulatedAe(Path.of(args[2]), Clock.systemUTC());
        simulator.register(expected.network(), Map.of(expected.item(), new Pattern(expected.patternRevision(),
            decimal(fixture, "availableInput"), decimal(fixture, "onHand"))), writes);
        simulator.refreshPlayer(expected.accountId(), new Player(expected.playerId(), expected.authVersion(), true,
            flag(fixture, "online"), flag(fixture, "read"), flag(fixture, "craft"), Set.of(expected.network().registeredId())));
        simulator.enableWrites(writes);
        run(wire, simulator, expected, args[3]);
    }

    private static void run(WireClient wire, SimulatedAe simulator, Order expected, String mode) throws IOException {
        JsonObject claim = origin(expected.network());
        Response response = wire.post(Route.LOCAL_AE_CLAIM, GameProtocol.encode(claim), false);
        if (response.status == 204) {
            summary("empty", null, simulator.submissions());
            return;
        }
        requireStatus(response, 200);
        JsonObject permit = GameProtocol.parse(response.body);
        UUID intent = uuid(permit, "executionIntentId");
        if (number(permit, "protocolVersion") != 1 || !intent.equals(uuid(permit, "requestId"))
            || !"ae.execute".equals(GameProtocol.stringProperty(permit, "capability"))
            || !expected.equals(parseOrder(permit))) {
            throw new IllegalArgumentException("收到的执行许可与独立夹具不一致");
        }
        Permit work = new Permit(intent, expected);
        simulator.preview(expected);
        Result outcome = simulator.execute(work,
            "lose-receipt".equals(mode) ? Interruption.SUBMITTED_WITHOUT_RECEIPT : Interruption.NONE);
        if ("disconnect-after-submit".equals(mode)) {
            summary("claimed", outcome, simulator.submissions());
            return;
        }
        report(wire, work, outcome);
        if ("store".equals(mode) && outcome.state() == State.ACCEPTED) {
            report(wire, work, simulator.observe(work, true, false));
            outcome = simulator.observe(work, true, true);
            report(wire, work, outcome);
        }
        summary("claimed", outcome, simulator.submissions());
    }

    private static void report(WireClient wire, Permit permit, Result value) throws IOException {
        JsonObject body = origin(permit.order().network());
        body.addProperty("orderId", permit.order().orderId().toString());
        body.addProperty("executionIntentId", permit.intentId().toString());
        body.addProperty("status", status(value));
        body.addProperty("craftingId", value.craftingId());
        requireStatus(wire.post(Route.LOCAL_AE_RESULT, GameProtocol.encode(body), false), 204);
    }

    private static JsonObject origin(Network network) {
        JsonObject object = new JsonObject();
        object.addProperty("networkId", network.registeredId().toString());
        object.addProperty("bootId", network.bootId().toString());
        return object;
    }

    private static void summary(String claim, Result result, int submissions) {
        JsonObject summary = new JsonObject();
        summary.addProperty("claim", claim);
        summary.addProperty("outcome", result == null ? null : status(result));
        summary.addProperty("submissions", submissions);
        summary.addProperty("craftingId", result == null ? null : result.craftingId());
        System.out.println(summary);
    }

    private static String status(Result result) {
        return result.state().name().toLowerCase(Locale.ROOT);
    }

    private static void requireStatus(Response response, int expected) throws IOException {
        if (response.status != expected) throw new IOException("AE 模拟接口返回 HTTP " + response.status);
    }

    private static Order parseOrder(JsonObject body) {
        Network network = new Network(uuid(body, "networkId"), uuid(body, "bootId"), decimal(body, "networkGeneration"),
            GameProtocol.stringProperty(body, "gameBuildId"));
        JsonElement nbt = body.get("nbtHash");
        if (nbt == null) throw new IllegalArgumentException("AE 订单缺少 NBT 约束");
        Item item = new Item(GameProtocol.stringProperty(body, "registryId"), Math.toIntExact(number(body, "metadata")),
            nbt.isJsonNull() ? null : GameProtocol.stringProperty(body, "nbtHash"));
        return new Order(uuid(body, "accountId"), uuid(body, "playerUuid"), uuid(body, "orderId"), decimal(body, "authVersion"),
            decimal(body, "previewVersion"), network, item, decimal(body, "quantity"), decimal(body, "patternRevision"),
            number(body, "deadline"));
    }

    private static UUID uuid(JsonObject body, String field) {
        String value = GameProtocol.stringProperty(body, field);
        UUID result = UUID.fromString(value);
        if (!result.toString().equals(value)) throw new IllegalArgumentException("UUID 格式不合法：" + field);
        return result;
    }

    private static long decimal(JsonObject body, String field) {
        String value = GameProtocol.stringProperty(body, field);
        if (!value.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("整数格式不合法：" + field);
        return Long.parseLong(value);
    }

    private static long number(JsonObject body, String field) {
        JsonElement value = body.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
            || !value.getAsString().matches("0|-?[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("整数格式不合法：" + field);
        }
        return Long.parseLong(value.getAsString());
    }

    private static boolean flag(JsonObject body, String field) {
        JsonElement value = body.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("模拟开关不合法：" + field);
        }
        return value.getAsBoolean();
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("缺少本机测试证书配置：" + key);
        return value;
    }
}
