package dev.ruikoto.gtnhplatform.game;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.UUID;

import javax.net.ssl.SSLSocketFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** 对回环测试入口运行确定性合成回放。 */
public final class ReplayMain {
    private ReplayMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.println("用法：gtnh-platform-game-protocol <回环 URL> <replay.json 绝对路径>");
            return;
        }
        if (args.length != 2 || !Paths.get(args[1]).isAbsolute()) {
            throw new IllegalArgumentException("请提供回环 URL 和夹具清单绝对路径");
        }
        URI origin = URI.create(args[0]);
        SSLSocketFactory tls = "https".equals(origin.getScheme()) ? localTls() : null;
        WireClient wire = WireClient.forReplay(origin, tls, System.getenv("GTNH_GAME_TEST_BEARER"));
        Path manifest = Paths.get(args[1]).toRealPath();
        Path directory = manifest.getParent();
        JsonArray messages = GameProtocol.parse(Files.readAllBytes(manifest)).getAsJsonArray("messages");
        int index = 0;
        long rawBytes = 0;
        long wireBytes = 0;
        for (JsonElement element : messages) {
            JsonObject message = element.getAsJsonObject();
            String fixtureName = message.get("fixture").getAsString();
            if (!fixtureName.matches("[a-z0-9][a-z0-9-]*\\.json")) {
                throw new IllegalArgumentException("非法回放夹具名称");
            }
            Path fixture = directory.resolve(fixtureName).toRealPath();
            if (!fixture.getParent().equals(directory)) {
                throw new IllegalArgumentException("回放夹具越出清单目录");
            }
            WireClient.Route route = WireClient.Route.valueOf(message.get("route").getAsString().toUpperCase(Locale.ROOT));
            byte[] body = Files.readAllBytes(fixture);
            JsonObject request = GameProtocol.parse(body);
            boolean gzip = route == WireClient.Route.BATCHES;
            if (route == WireClient.Route.HELLO && "start".equals(request.get("purpose").getAsString())) {
                String proof = System.getenv("GTNH_GAME_TEST_START_PROOF");
                if (proof != null && !proof.isEmpty()) {
                    request.addProperty("startProof", proof);
                    body = GameProtocol.encode(request);
                }
            }
            long start = System.nanoTime();
            WireClient.Response response = wire.post(route, body, gzip);
            double milliseconds = (System.nanoTime() - start) / 1_000_000.0;
            int expected = message.get("expectedStatus").getAsInt();
            ++index;
            System.out.printf(Locale.ROOT, "%d %s 状态=%d 预期=%d 耗时=%.2fms%n",
                index, fixtureName, response.status, expected, milliseconds);
            if (response.status != expected) {
                throw new IllegalStateException("游戏入口回放失败，步骤 " + index);
            }
            if (gzip && response.status == 200) {
                GameProtocol.requireAck(response.body, UUID.fromString(request.get("bootId").getAsString()),
                    Long.parseLong(request.get("batchSeq").getAsString()));
            }
            if (gzip) {
                rawBytes += body.length;
                wireBytes += WireClient.gzip(body).length;
            }
        }
        System.out.printf(Locale.ROOT, "通过 %d 次 HTTP 交互。批次样本 JSON %d 字节，压缩后 %d 字节。%n",
            index, rawBytes, wireBytes);
    }

    private static SSLSocketFactory localTls() throws Exception {
        return WireClient.socketFactory(Paths.get(required("GTNH_GAME_TEST_TRUSTSTORE")),
            required("GTNH_GAME_TEST_TRUST_PASSWORD").toCharArray(),
            Paths.get(required("GTNH_GAME_TEST_KEYSTORE")), required("GTNH_GAME_TEST_KEY_PASSWORD").toCharArray());
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("缺少回放配置 " + name);
        }
        return value;
    }
}
